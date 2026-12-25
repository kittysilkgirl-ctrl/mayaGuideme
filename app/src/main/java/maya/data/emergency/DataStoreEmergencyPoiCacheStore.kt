package maya.data.emergency

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import maya.core.storage.ValueCipher
import maya.domain.emergency.CachedEmergencyCell
import maya.domain.emergency.EmergencyPoiCacheStore
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.SpatialCellKey
import maya.domain.spatial.GeodesicBoundingBoxCalculator

private const val EMERGENCY_CACHE_DATASTORE_NAME = "maya_emergency_poi_cache"

private val Context.mayaEmergencyPoiDataStore by preferencesDataStore(
    name = EMERGENCY_CACHE_DATASTORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }
)

/**
 * Isolated Tink AES-256-GCM [ValueCipher] backed by `maya_emergency_tink_keyset_prefs`
 * (excluded from Android Auto Backup) so emergency POI cache recovery never affects user consent
 * or BYOK preferences.
 */
internal class TinkEmergencyValueCipher(
    context: Context
) : ValueCipher {

    private val delegate = TinkEmergencyPoiAeadCipher(context.applicationContext)

    override fun encrypt(plaintext: String, associatedData: String): String {
        val ciphertext = delegate.encrypt(
            plaintext.toByteArray(Charsets.UTF_8),
            associatedData.toByteArray(Charsets.UTF_8)
        )
        return Base64.encodeToString(ciphertext, Base64.NO_WRAP)
    }

    override fun decrypt(encodedCiphertext: String, associatedData: String): String {
        val ciphertext = Base64.decode(encodedCiphertext, Base64.NO_WRAP)
        val plaintext = delegate.decrypt(ciphertext, associatedData.toByteArray(Charsets.UTF_8))
        return String(plaintext, Charsets.UTF_8)
    }
}

/**
 * Jetpack Preferences DataStore + Google Tink AES-256-GCM [EmergencyPoiCacheStore] (`DEC-015`):
 * - Persists up to [MAX_CELLS] (`20`) spatial cells encrypted at rest in DataStore (never
 *   `EncryptedSharedPreferences` and excluded from Android Auto Backup).
 * - Enforces `1,500 m` Haversine drift invalidation and `24 h` fresh TTL.
 * - Falls back to stale cells (`24 h..7 d` within `15 km`) when offline or mirrors fail.
 * - Self-heals corrupted ciphertext surgically by clearing only the cache preference entry.
 */
class DataStoreEmergencyPoiCacheStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    private val cipher: ValueCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxCells: Int = MAX_CELLS
) : EmergencyPoiCacheStore {

    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        dataStore = context.applicationContext.mayaEmergencyPoiDataStore,
        cipher = TinkEmergencyValueCipher(context.applicationContext),
        ioDispatcher = ioDispatcher
    )

    private val mutex = Mutex()

    override suspend fun readFresh(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        freshTtlMs: Long,
        maxDriftMeters: Double
    ): CachedEmergencyCell? = withContext(ioDispatcher) {
        mutex.withLock {
            val cells = readCellsLocked()
            val match = findNearestWithinDrift(
                cells = cells,
                query = DriftQueryParams(
                    latitude = latitude,
                    longitude = longitude,
                    nowEpochMs = nowEpochMs,
                    maxAgeMs = freshTtlMs,
                    maxDistanceMeters = maxDriftMeters,
                    strictLess = true
                )
            )
            if (match != null) {
                val touched = match.copy(lastAccessedEpochMs = nowEpochMs)
                writeCellsLocked(cells.map { if (it.cellKey == match.cellKey) touched else it })
                touched.withRecalculatedDistances(latitude, longitude)
            } else {
                null
            }
        }
    }

    override suspend fun readStaleWithinRadius(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        maxStaleAgeMs: Long,
        maxDistanceMeters: Double
    ): CachedEmergencyCell? = withContext(ioDispatcher) {
        mutex.withLock {
            val cells = readCellsLocked()
            findNearestWithinDrift(
                cells = cells,
                query = DriftQueryParams(
                    latitude = latitude,
                    longitude = longitude,
                    nowEpochMs = nowEpochMs,
                    maxAgeMs = maxStaleAgeMs,
                    maxDistanceMeters = maxDistanceMeters,
                    strictLess = false
                )
            )?.withRecalculatedDistances(latitude, longitude)
        }
    }

    override suspend fun write(
        latitude: Double,
        longitude: Double,
        services: NearbyEmergencyServices,
        nowEpochMs: Long
    ) = withContext(ioDispatcher) {
        mutex.withLock {
            val key = SpatialCellKey.fromCoordinates(latitude, longitude).encoded
            val existing = readCellsLocked().filterNot { it.cellKey == key }
            val updated = CachedEmergencyCell(
                cellKey = key,
                anchorLatitude = latitude,
                anchorLongitude = longitude,
                savedAtEpochMs = nowEpochMs,
                lastAccessedEpochMs = nowEpochMs,
                services = services.copy(cachedAtEpochMs = nowEpochMs)
            )
            val lruTrimmed = (existing + updated)
                .sortedByDescending { it.lastAccessedEpochMs }
                .take(maxCells.coerceAtLeast(1))
            writeCellsLocked(lruTrimmed)
        }
    }

    private suspend fun readCellsLocked(): List<CachedEmergencyCell> {
        val prefs = dataStore.data
            .catch { error -> if (error is IOException) emit(emptyPreferences()) else throw error }
            .first()
        val encoded = prefs[KEY_CELLS_CIPHERTEXT] ?: return emptyList()
        return try {
            val plaintext = cipher.decrypt(encoded, ASSOCIATED_DATA)
            EmergencyPoiCacheCodec.decode(plaintext)
        } catch (_: GeneralSecurityException) {
            clearCorruptedEntryLocked()
            emptyList()
        } catch (_: IllegalArgumentException) {
            clearCorruptedEntryLocked()
            emptyList()
        }
    }

    private suspend fun writeCellsLocked(cells: List<CachedEmergencyCell>) {
        val plaintext = EmergencyPoiCacheCodec.encode(cells)
        val ciphertext = cipher.encrypt(plaintext, ASSOCIATED_DATA)
        dataStore.edit { prefs -> prefs[KEY_CELLS_CIPHERTEXT] = ciphertext }
    }

    private suspend fun clearCorruptedEntryLocked() {
        dataStore.edit { prefs -> prefs.remove(KEY_CELLS_CIPHERTEXT) }
    }

    private data class DriftQueryParams(
        val latitude: Double,
        val longitude: Double,
        val nowEpochMs: Long,
        val maxAgeMs: Long,
        val maxDistanceMeters: Double,
        val strictLess: Boolean
    )

    private fun findNearestWithinDrift(
        cells: List<CachedEmergencyCell>,
        query: DriftQueryParams
    ): CachedEmergencyCell? = cells
        .asSequence()
        .filter { cell ->
            cell.services.hasAnyPlace() &&
                isWithinAge(query.nowEpochMs, cell.savedAtEpochMs, query.maxAgeMs, query.strictLess)
        }
        .map { cell ->
            val drift = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                lat1 = query.latitude,
                lon1 = query.longitude,
                lat2 = cell.anchorLatitude,
                lon2 = cell.anchorLongitude
            )
            cell to drift
        }
        .filter { (_, drift) -> drift <= query.maxDistanceMeters }
        .minByOrNull { (_, drift) -> drift }
        ?.first

    private fun CachedEmergencyCell.withRecalculatedDistances(
        originLat: Double,
        originLon: Double
    ): CachedEmergencyCell = copy(
        services = services.copy(
            policeStation = services.policeStation?.withDistanceFrom(originLat, originLon),
            accidentAndEmergency = services.accidentAndEmergency?.withDistanceFrom(originLat, originLon)
        )
    )

    private fun EmergencyServicePlace.withDistanceFrom(
        originLat: Double,
        originLon: Double
    ): EmergencyServicePlace = copy(
        distanceMeters = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
            lat1 = originLat,
            lon1 = originLon,
            lat2 = latitude,
            lon2 = longitude
        )
    )

    private fun isWithinAge(
        nowEpochMs: Long,
        savedAtEpochMs: Long,
        limitMs: Long,
        strictLess: Boolean
    ): Boolean {
        val ageMs = nowEpochMs - savedAtEpochMs
        return when {
            ageMs < 0L -> false
            strictLess -> ageMs < limitMs
            else -> ageMs <= limitMs
        }
    }

    internal companion object {
        const val MAX_CELLS = 20
        val KEY_CELLS_CIPHERTEXT = stringPreferencesKey("emergency_poi_cells_enc")
        private const val ASSOCIATED_DATA = "maya_emergency_poi_datastore_v1"
    }
}
