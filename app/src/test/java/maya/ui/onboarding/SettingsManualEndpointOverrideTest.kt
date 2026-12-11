package maya.ui.onboarding

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import java.io.File
import java.util.Base64
import java.util.Collections
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import maya.core.storage.TinkDataStorePreferencesStore
import maya.core.storage.ValueCipher
import maya.data.reconcile.SpatialEdgeApiService
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconciliationRepositoryImpl
import maya.domain.camera.CameraCaptureGateway
import maya.domain.edge.LocalGpsAnchoredEdgeClient
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.CompassSensorProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.model.CellularTelemetry
import maya.domain.model.CompassAccuracy
import maya.domain.model.CompassHeading
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.reconcile.LocationSource
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ReconcileRuntimeOptions
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.ui.guidance.GuidanceInteractors
import maya.ui.guidance.GuidanceViewModel
import maya.ui.guidance.MethodologyHealth
import maya.ui.guidance.MethodologyTileId
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * End-to-end verification of the GitHub Actions CI APK flow (`BuildConfig` edge defaults = `""`),
 * where the user manually enters both `edgeBaseUrl` and `edgeApiKey` via [ByokApiKeysDialog]
 * (`Settings` gear) into encrypted [TinkDataStorePreferencesStore] and triggers `Find Me`.
 */
class SettingsManualEndpointOverrideTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var testScope: CoroutineScope
    private lateinit var store: TinkDataStorePreferencesStore

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val file = File(tempFolder.root, "ci_apk_settings_test.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = testScope) { file }
        store = TinkDataStorePreferencesStore(dataStore, TestAeadCipher(), Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `blank BuildConfig APK saves manual Settings overrides encrypted and reconciles Find Me`() =
        runBlocking {
            val recordedRequests = Collections.synchronizedList(mutableListOf<Request>())
            val onboardingVm = OnboardingViewModel(store, testScope)
            val guidanceVm = buildCiApkGuidanceViewModel(recordedRequests)
            guidanceVm.onPermissionsUpdated(true, true, false)

            // 1. Accept consent on blank-BuildConfig CI APK and skip initial dialog
            onboardingVm.acceptConsent()
            awaitCondition { guidanceVm.uiState.value.consentGranted.takeIf { it } }
            onboardingVm.skipByokSetup()

            guidanceVm.onFindMeClick()
            val fallbackState = awaitCondition {
                guidanceVm.uiState.value.takeIf {
                    !it.isReconciling && !it.isResolving && it.resolvedLocation != null
                }
            }
            assertEquals(0, recordedRequests.size)
            assertEquals(LocationSource.RAW_GPS_FALLBACK, fallbackState.locationSource)

            // 2. Tap Settings gear, enter Edge URL + Edge Bearer Key + w3w key, tap Save
            onboardingVm.openByokSettings()
            assertTrue(onboardingVm.uiState.value.showByokSetup)
            onboardingVm.saveByokKeys(
                geminiApiKey = null,
                what3wordsApiKey = "  w3w-manual-key  ",
                edgeBaseUrl = "  https://maya-spatial-edge-928564132613.europe-west2.run.app/  ",
                edgeApiKey = "  manual-edge-secret-token  "
            )
            awaitCondition {
                (!onboardingVm.uiState.value.showByokSetup && guidanceVm.uiState.value.hasWhat3wordsByok)
                    .takeIf { it }
            }
            assertEquals("manual-edge-secret-token", store.edgeApiKeyFlow.first())

            // 3. Find Me now dispatches to manually configured Cloud Run URL with Bearer header
            guidanceVm.onFindMeClick()
            val hostedState = awaitCondition {
                guidanceVm.uiState.value.takeIf {
                    !it.isReconciling && it.locationSource == LocationSource.HOSTED_RECONCILED
                }
            }
            val sent = recordedRequests.single()
            assertEquals(EXPECTED_RECONCILE_URL, sent.url.toString())
            assertEquals("Bearer manual-edge-secret-token", sent.header("Authorization"))
            assertEquals("///filled.count.soap", hostedState.resolvedLocation?.what3words)
            val tiles = hostedState.methodologyTilesAt().associate { it.id to it.health }
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.OSM])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.W3W])
        }

    @Test
    fun `normalizes scheme-less host pasted reconcile path Bearer prefix and blank reset`() =
        runBlocking {
            val recordedRequests = Collections.synchronizedList(mutableListOf<Request>())
            val onboardingVm = OnboardingViewModel(store, testScope)
            val guidanceVm = buildCiApkGuidanceViewModel(recordedRequests)
            guidanceVm.onPermissionsUpdated(true, true, false)
            onboardingVm.acceptConsent()
            awaitCondition { guidanceVm.uiState.value.consentGranted.takeIf { it } }

            // User pastes host without https://, trailing /v1/spatial/reconcile, and "Bearer " prefix
            onboardingVm.saveByokKeys(
                geminiApiKey = null,
                what3wordsApiKey = null,
                edgeBaseUrl = "maya-spatial-edge-928564132613.europe-west2.run.app/v1/spatial/reconcile/",
                edgeApiKey = "  Bearer   pasted-token-with-newline\n "
            )
            awaitCondition { (!onboardingVm.uiState.value.showByokSetup).takeIf { it } }
            awaitCondition { store.edgeApiKeyFlow.first() }

            guidanceVm.onFindMeClick()
            awaitCondition {
                guidanceVm.uiState.value.takeIf {
                    !it.isReconciling && it.locationSource == LocationSource.HOSTED_RECONCILED
                }
            }

            val sent = recordedRequests.single()
            assertEquals(EXPECTED_RECONCILE_URL, sent.url.toString())
            assertEquals("Bearer pasted-token-with-newline", sent.header("Authorization"))

            // Re-opening Settings pre-populates values; saving blanks clears encrypted overrides
            onboardingVm.openByokSettings()
            assertTrue(onboardingVm.uiState.value.edgeApiKey.orEmpty().contains("pasted-token"))
            onboardingVm.saveByokKeys(null, null, "   ", "")
            awaitCondition { (!onboardingVm.uiState.value.showByokSetup).takeIf { it } }
            assertNull(store.edgeBaseUrlFlow.first())
            assertNull(store.edgeApiKeyFlow.first())
        }

    private suspend fun <T : Any> awaitCondition(probe: suspend () -> T?): T =
        withTimeout(ASYNC_TIMEOUT_MS) {
            var value = probe()
            while (value == null) {
                kotlinx.coroutines.delay(POLL_INTERVAL_MS)
                value = probe()
            }
            value
        }

    private fun buildCiApkGuidanceViewModel(recordedRequests: MutableList<Request>): GuidanceViewModel {
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                recordedRequests += req
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(HTTP_OK)
                    .message("OK")
                    .body(MOCK_EDGE_JSON.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val locationProvider = StaticLocationProvider()
        val cellularProvider = object : CellularTelemetryProvider {
            override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
        }
        val networkProvider = object : NetworkConnectivityProvider {
            override fun isOnline(): Boolean = true
        }
        val repository = SpatialReconciliationRepositoryImpl(
            apiService = SpatialEdgeApiService(mockHttp),
            endpointConfigProvider = {
                // Exact MainActivity.kt fallback when GitHub Actions BuildConfig values are ""
                SpatialEdgeEndpointConfig(
                    baseUrl = store.edgeBaseUrlFlow.first() ?: "",
                    bearerApiKey = store.edgeApiKeyFlow.first() ?: ""
                )
            },
            ioDispatcher = Dispatchers.Unconfined
        )
        val reconcileUseCase = ReconcileLocationUseCase(
            repository = repository,
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            networkProvider = networkProvider,
            options = ReconcileRuntimeOptions(
                what3WordsResolver = { _, _, _ -> "///filled.count.soap" }
            )
        )
        return GuidanceViewModel(
            preferencesStore = store,
            cameraCaptureGateway = object : CameraCaptureGateway {
                override suspend fun captureAndProcess(): GuidanceResult<EncodedSpatialImage> =
                    error("Unused in Find Me test")
            },
            interactors = GuidanceInteractors(
                resolveLocationUseCase = ResolveGuidanceLocationUseCase(
                    locationProvider = locationProvider,
                    cellularProvider = cellularProvider,
                    edgeClient = LocalGpsAnchoredEdgeClient()
                ),
                reconcileLocationUseCase = reconcileUseCase
            ),
            compassSensorProvider = StaticCompassProvider(),
            networkConnectivityProvider = networkProvider,
            externalScope = testScope
        )
    }

    private class StaticLocationProvider : LocationProvider {
        override fun isLocationEnabled(): Boolean = true
        override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long): GuidanceResult<GpsFix> =
            GuidanceResult.Success(GpsFix(OXFORD_LAT, OXFORD_LON, ALT_M, ACC_M, 0f, AGE_MS, EPOCH_MS))
    }

    private class StaticCompassProvider : CompassSensorProvider {
        override fun observeHeading(): Flow<GuidanceResult<CompassHeading>> =
            flowOf(GuidanceResult.Success(CompassHeading(HEADING_DEG, CompassAccuracy.HIGH)))
    }

    private class TestAeadCipher : ValueCipher {
        override fun encrypt(plaintext: String, associatedData: String): String =
            Base64.getEncoder().encodeToString("$associatedData::$plaintext".encodeToByteArray())

        override fun decrypt(encodedCiphertext: String, associatedData: String): String =
            String(Base64.getDecoder().decode(encodedCiphertext)).removePrefix("$associatedData::")
    }

    private companion object {
        const val ASYNC_TIMEOUT_MS = 5_000L
        const val POLL_INTERVAL_MS = 10L
        const val HTTP_OK = 200
        const val OXFORD_LAT = 51.7945
        const val OXFORD_LON = -1.2836
        const val ALT_M = 65.0
        const val ACC_M = 5.0f
        const val AGE_MS = 80L
        const val EPOCH_MS = 1_700_000_000_000L
        const val HEADING_DEG = 90f
        const val EXPECTED_RECONCILE_URL =
            "https://maya-spatial-edge-928564132613.europe-west2.run.app/v1/spatial/reconcile"
        val MOCK_EDGE_JSON = """
            {
              "reconciled_location": {"latitude": 51.7946, "longitude": -1.2835, "accuracy_m": 3.8},
              "confidence_score": 0.92,
              "fallback_to_raw_gps": false,
              "comparable_waypoints": [],
              "heading_to_destination_deg": null,
              "distance_to_destination_m": null
            }
        """.trimIndent()
    }
}
