package maya.data.emergency

import android.content.Context
import androidx.core.content.edit
import com.google.crypto.tink.Aead
import com.google.crypto.tink.KeyTemplates
import com.google.crypto.tink.RegistryConfiguration
import com.google.crypto.tink.aead.AeadConfig
import com.google.crypto.tink.integration.android.AndroidKeysetManager
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import maya.domain.emergency.CachedEmergencyCell
import maya.domain.emergency.EmergencyPoiCacheStore
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.SpatialCellKey
import maya.domain.spatial.GeodesicBoundingBoxCalculator

/**
 * Pure AEAD cipher boundary enabling deterministic JVM unit testing of
 * [EncryptedEmergencyPoiCacheStore] without Android Keystore dependencies.
 */
interface EmergencyPoiAeadCipher {
    fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray
    fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray
}

/**
 * Isolated Tink AES-256-GCM provider for emergency POI caching, stored in
 * `maya_emergency_tink_keyset_prefs` (excluded from Android Auto Backup) so keyset recovery
 * never affects user consent/BYOK preferences or encrypted notes.
 */
internal class TinkEmergencyPoiAeadCipher(
    context: Context
) : EmergencyPoiAeadCipher {

    private val appContext = context.applicationContext
    private val aead: Aead by lazy { buildOrRecoverAead() }

    override fun encrypt(plaintext: ByteArray, associatedData: ByteArray): ByteArray =
        aead.encrypt(plaintext, associatedData)

    override fun decrypt(ciphertext: ByteArray, associatedData: ByteArray): ByteArray =
        aead.decrypt(ciphertext, associatedData)

    private fun buildOrRecoverAead(): Aead {
        AeadConfig.register()
        return try {
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        } catch (_: GeneralSecurityException) {
            resetKeysetOnly()
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        } catch (_: IOException) {
            resetKeysetOnly()
            createKeysetHandle().getPrimitive(RegistryConfiguration.get(), Aead::class.java)
        }
    }

    private fun createKeysetHandle() = AndroidKeysetManager.Builder()
        .withSharedPref(appContext, KEYSET_NAME, PREF_FILE_NAME)
        .withKeyTemplate(KeyTemplates.get(AEAD_TEMPLATE))
        .withMasterKeyUri(MASTER_KEY_URI)
        .build()
        .keysetHandle

    private fun resetKeysetOnly() {
        appContext.getSharedPreferences(PREF_FILE_NAME, Context.MODE_PRIVATE).edit { clear() }
    }

    internal companion object {
        const val PREF_FILE_NAME = "maya_emergency_tink_keyset_prefs"
        private const val KEYSET_NAME = "maya_emergency_poi_aead_keyset"
        private const val MASTER_KEY_URI = "android-keystore://maya_emergency_master_key"
        private const val AEAD_TEMPLATE = "AES256_GCM"
    }
}

/**
 * Atomic Tink AES-256 encrypted JSON file store holding up to [MAX_CELLS] (`20`) spatial cells
 * (`~1 km` resolution) with LRU eviction under `filesDir/encrypted_emergency_cache/poi_cache.enc`.
 *
 * Excluded from Android Auto Backup and Device Transfer via `backup_rules.xml` and
 * `data_extraction_rules.xml`.
 */
class EncryptedEmergencyPoiCacheStore(
    private val cacheFile: File,
    private val aeadCipher: EmergencyPoiAeadCipher,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxCells: Int = MAX_CELLS
) : EmergencyPoiCacheStore {

    constructor(
        context: Context,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO
    ) : this(
        cacheFile = File(
            File(context.applicationContext.filesDir, CACHE_DIR_NAME),
            CACHE_FILE_NAME
        ),
        aeadCipher = TinkEmergencyPoiAeadCipher(context.applicationContext),
        ioDispatcher = ioDispatcher
    )

    private val mutex = Mutex()

    override suspend fun readFresh(
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        freshTtlMs: Long
    ): CachedEmergencyCell? = withContext(ioDispatcher) {
        mutex.withLock {
            val cells = readCellsLocked()
            val match = findFreshCell(cells, latitude, longitude, nowEpochMs, freshTtlMs)
            if (match != null) {
                val touched = match.copy(lastAccessedEpochMs = nowEpochMs)
                writeCellsLocked(cells.map { if (it.cellKey == match.cellKey) touched else it })
                touched.recalculateDistancesFrom(latitude, longitude)
            } else {
                null
            }
        }
    }

    private fun findFreshCell(
        cells: List<CachedEmergencyCell>,
        latitude: Double,
        longitude: Double,
        nowEpochMs: Long,
        freshTtlMs: Long
    ): CachedEmergencyCell? {
        val targetKey = SpatialCellKey.fromCoordinates(latitude, longitude).encoded
        val eligible = cells.filter { cell ->
            cell.services.hasAnyPlace() &&
                isWithinAge(nowEpochMs, cell.savedAtEpochMs, freshTtlMs, strictLess = true)
        }
        val exact = eligible.firstOrNull { it.cellKey == targetKey }
        return exact ?: eligible
            .map { cell ->
                val dist = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                    lat1 = latitude,
                    lon1 = longitude,
                    lat2 = cell.anchorLatitude,
                    lon2 = cell.anchorLongitude
                )
                cell to dist
            }
            .filter { (_, dist) -> dist <= FRESH_CELL_RADIUS_METERS }
            .minByOrNull { (_, dist) -> dist }
            ?.first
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
            val nearest = cells
                .asSequence()
                .filter { cell ->
                    cell.services.hasAnyPlace() &&
                        isWithinAge(nowEpochMs, cell.savedAtEpochMs, maxStaleAgeMs, strictLess = false)
                }
                .map { cell ->
                    val cellDist = GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                        lat1 = latitude,
                        lon1 = longitude,
                        lat2 = cell.anchorLatitude,
                        lon2 = cell.anchorLongitude
                    )
                    cell to cellDist
                }
                .filter { (_, cellDist) -> cellDist <= maxDistanceMeters }
                .minByOrNull { (_, cellDist) -> cellDist }
                ?.first

            nearest?.recalculateDistancesFrom(latitude, longitude)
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
            val updatedEntry = CachedEmergencyCell(
                cellKey = key,
                anchorLatitude = latitude,
                anchorLongitude = longitude,
                savedAtEpochMs = nowEpochMs,
                lastAccessedEpochMs = nowEpochMs,
                services = services.copy(cachedAtEpochMs = nowEpochMs)
            )
            val lruTrimmed = (existing + updatedEntry)
                .sortedByDescending { it.lastAccessedEpochMs }
                .take(maxCells.coerceAtLeast(1))
            writeCellsLocked(lruTrimmed)
        }
    }

    private fun readCellsLocked(): List<CachedEmergencyCell> {
        if (!cacheFile.isFile) return emptyList()
        return try {
            val ciphertext = FileInputStream(cacheFile).use { it.readBytes() }
            val plaintext = aeadCipher.decrypt(ciphertext, ASSOCIATED_DATA)
            EmergencyPoiCacheCodec.decode(String(plaintext, Charsets.UTF_8))
        } catch (_: GeneralSecurityException) {
            cacheFile.delete()
            emptyList()
        } catch (_: IOException) {
            cacheFile.delete()
            emptyList()
        } catch (_: IllegalArgumentException) {
            cacheFile.delete()
            emptyList()
        }
    }

    private fun writeCellsLocked(cells: List<CachedEmergencyCell>) {
        cacheFile.parentFile?.mkdirs()
        val plaintext = EmergencyPoiCacheCodec.encode(cells).toByteArray(Charsets.UTF_8)
        val ciphertext = aeadCipher.encrypt(plaintext, ASSOCIATED_DATA)
        val tmpFile = File(cacheFile.parentFile, "${cacheFile.name}$TEMP_SUFFIX")
        FileOutputStream(tmpFile).use { out ->
            out.write(ciphertext)
            out.fd.sync()
        }
        if (!tmpFile.renameTo(cacheFile)) {
            cacheFile.delete()
            if (!tmpFile.renameTo(cacheFile)) {
                tmpFile.copyTo(cacheFile, overwrite = true)
                tmpFile.delete()
            }
        }
    }

    private fun CachedEmergencyCell.recalculateDistancesFrom(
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
        return if (ageMs < 0L) {
            false
        } else if (strictLess) {
            ageMs < limitMs
        } else {
            ageMs <= limitMs
        }
    }

    internal companion object {
        const val CACHE_DIR_NAME = "encrypted_emergency_cache"
        const val CACHE_FILE_NAME = "poi_cache.enc"
        const val MAX_CELLS = 20
        private const val FRESH_CELL_RADIUS_METERS = 1_000.0
        private const val TEMP_SUFFIX = ".tmp"
        private val ASSOCIATED_DATA = "maya_emergency_poi_cache_v1".toByteArray(Charsets.UTF_8)
    }
}
