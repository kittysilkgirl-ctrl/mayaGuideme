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
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaLatchStatus
import maya.domain.reconcile.LocationSource
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ReconcileRuntimeOptions
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.ui.guidance.GuidanceInteractors
import maya.ui.guidance.GuidanceViewModel
import maya.ui.guidance.MethodologyHealth
import maya.ui.guidance.MethodologyTileId
import maya.ui.guidance.toggleExactCoordinates
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * End-to-end integration test across [OnboardingViewModel], [TinkDataStorePreferencesStore],
 * [GuidanceViewModel], and [SpatialEdgeApiService] verifying Scenarios 1, 2, 3, and 6 on
 * `release/0.1.0`.
 */
class SettingsManualEndpointOverrideTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var testScope: CoroutineScope
    private lateinit var store: TinkDataStorePreferencesStore

    @Before
    fun setUp() {
        testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val file = File(tempFolder.root, "release_byok_settings_test.preferences_pb")
        val dataStore = PreferenceDataStoreFactory.create(scope = testScope) { file }
        store = TinkDataStorePreferencesStore(dataStore, TestAeadCipher(), Dispatchers.Unconfined)
    }

    @After
    fun tearDown() {
        testScope.cancel()
    }

    @Test
    fun `Scenario 1 out of the box free tier reconciles without Authorization header`() =
        runBlocking {
            // Given
            val recordedRequests = Collections.synchronizedList(mutableListOf<Request>())
            val onboardingVm = OnboardingViewModel(store, testScope)
            val guidanceVm = buildReleaseGuidanceViewModel(recordedRequests) { false }
            guidanceVm.onPermissionsUpdated(true, true, false)

            // When: user accepts consent — transitions to PermissionRequest with zero BYOK prompt
            onboardingVm.acceptConsent()
            awaitCondition { guidanceVm.uiState.value.consentGranted.takeIf { it } }
            assertEquals(OnboardingStep.PermissionRequest, onboardingVm.uiState.value.step)
            onboardingVm.onRuntimePermissionsResolved()
            assertEquals(OnboardingStep.Ready, onboardingVm.uiState.value.step)
            guidanceVm.onFindMeClick()
            val outOfBoxState = awaitCondition {
                guidanceVm.uiState.value.takeIf {
                    !it.isReconciling && it.locationSource == LocationSource.HOSTED_RECONCILED
                }
            }

            // Then: silent GET /health pre-warm carries zero telemetry headers, and POST reconcile omits Authorization
            val healthReq = recordedRequests.single { it.url.encodedPath == "/health" }
            assertEquals("GET", healthReq.method)
            assertNull(healthReq.header("Authorization"))
            assertNull(healthReq.header("X-Maya-Install-Id"))
            assertNull(healthReq.header("X-Consent-Granted"))

            val firstReq = recordedRequests.single { it.url.encodedPath == "/v1/spatial/reconcile" }
            assertEquals(EXPECTED_RECONCILE_URL, firstReq.url.toString())
            assertNull(firstReq.header("Authorization"))
            assertNull(firstReq.header("X-Gemini-Api-Key"))
            assertNull(firstReq.header("X-What3Words-Api-Key"))
            assertEquals("true", firstReq.header("X-Consent-Granted"))
            assertNotNull(firstReq.header("X-Maya-Install-Id"))
            assertEquals("///filled.count.soap", outOfBoxState.secondaryLocationReadout)
            guidanceVm.toggleExactCoordinates()
            assertNull(guidanceVm.uiState.value.secondaryLocationReadout)
            val tiles = outOfBoxState.methodologyTilesAt().associate { it.id to it.health }
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.OSM])
            assertEquals(MethodologyHealth.ACTIVE, tiles[MethodologyTileId.W3W])
        }

    @Test
    fun `Scenarios 2 and 3 saving personal BYOK keys resets 429 latch and surgical clear omits single header`() =
        runBlocking {
            // Given: consented install whose shared Gemini pool returns HTTP 429
            val recordedRequests = Collections.synchronizedList(mutableListOf<Request>())
            var simulateSharedGemini429 = true
            val onboardingVm = OnboardingViewModel(store, testScope)
            val guidanceVm = buildReleaseGuidanceViewModel(recordedRequests) {
                simulateSharedGemini429
            }
            guidanceVm.onPermissionsUpdated(true, true, false)
            onboardingVm.acceptConsent()
            awaitCondition { guidanceVm.uiState.value.consentGranted.takeIf { it } }

            guidanceVm.onFindMeClick()
            awaitCondition { guidanceVm.uiState.value.activeQuotaWarningDialog }
            assertEquals(
                QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).status
            )

            // When (Scenario 2): user taps "Add Key in Settings" and saves personal BYOK keys
            guidanceVm.onQuotaWarningOpenSettings()
            onboardingVm.openByokSettings()
            assertTrue(onboardingVm.uiState.value.showByokSetup)
            simulateSharedGemini429 = false
            onboardingVm.saveByokKeys("  AIzaStubUserKey123  ", "  w3wUserKey456  ")
            guidanceVm.onByokSettingsClosed()
            awaitCondition {
                (guidanceVm.uiState.value.hasGeminiByok &&
                    guidanceVm.uiState.value.hasWhat3wordsByok).takeIf { it }
            }
            assertEquals(
                QuotaLatchStatus.AVAILABLE,
                store.getQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL).status
            )

            guidanceVm.onFindMeClick()
            awaitCondition {
                val reconcileCount = recordedRequests.count { it.url.encodedPath == "/v1/spatial/reconcile" }
                guidanceVm.uiState.value.takeIf { !it.isReconciling && reconcileCount == 2 }
            }
            val reconcileReqsAfterSave = recordedRequests.filter { it.url.encodedPath == "/v1/spatial/reconcile" }
            assertEquals("AIzaStubUserKey123", reconcileReqsAfterSave[1].header("X-Gemini-Api-Key"))
            assertEquals("w3wUserKey456", reconcileReqsAfterSave[1].header("X-What3Words-Api-Key"))

            // When (Scenario 3): user clears ONLY Gemini key while keeping what3words key
            onboardingVm.openByokSettings()
            onboardingVm.saveByokKeys(geminiApiKey = "   ", what3wordsApiKey = "w3wUserKey456")
            guidanceVm.onByokSettingsClosed()
            awaitCondition { (!guidanceVm.uiState.value.hasGeminiByok).takeIf { it } }

            guidanceVm.onFindMeClick()
            awaitCondition {
                val reconcileCount = recordedRequests.count { it.url.encodedPath == "/v1/spatial/reconcile" }
                guidanceVm.uiState.value.takeIf { !it.isReconciling && reconcileCount == 3 }
            }

            // Then (Scenario 3): omits X-Gemini-Api-Key while preserving X-What3Words-Api-Key & installId
            val reconcileReqsFinal = recordedRequests.filter { it.url.encodedPath == "/v1/spatial/reconcile" }
            val clearedReq = reconcileReqsFinal[2]
            assertNull(clearedReq.header("X-Gemini-Api-Key"))
            assertEquals("w3wUserKey456", clearedReq.header("X-What3Words-Api-Key"))
            assertEquals(
                reconcileReqsFinal[0].header("X-Maya-Install-Id"),
                clearedReq.header("X-Maya-Install-Id")
            )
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

    private fun buildMockEdgeHttpClient(
        recordedRequests: MutableList<Request>,
        shouldReturn429: () -> Boolean
    ): OkHttpClient = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req = chain.request()
            recordedRequests += req
            val isHealth = req.url.encodedPath == "/health"
            val is429 = !isHealth && shouldReturn429()
            val code = if (is429) HTTP_TOO_MANY_REQUESTS else HTTP_OK
            val body = when {
                isHealth -> """{"status":"ok"}"""
                is429 -> MOCK_SHARED_429_JSON
                else -> MOCK_EDGE_200_JSON
            }
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("Mock")
                .body(body.toResponseBody("application/json".toMediaType()))
                .build()
        }
        .build()

    private fun buildReleaseGuidanceViewModel(
        recordedRequests: MutableList<Request>,
        shouldReturn429: () -> Boolean
    ): GuidanceViewModel {
        val mockHttp = buildMockEdgeHttpClient(recordedRequests, shouldReturn429)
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
                SpatialEdgeEndpointConfig(
                    baseUrl = PUBLIC_RELEASE_EDGE_URL,
                    consentGranted = store.consentGrantedFlow.first(),
                    installId = store.getOrCreateInstallId(),
                    geminiApiKey = store.geminiApiKeyFlow.first(),
                    what3wordsApiKey = store.what3wordsApiKeyFlow.first()
                )
            },
            ioDispatcher = Dispatchers.Unconfined,
            warmUpBaseUrlProvider = { PUBLIC_RELEASE_EDGE_URL }
        )
        val reconcileUseCase = ReconcileLocationUseCase(
            repository = repository,
            locationProvider = locationProvider,
            cellularProvider = cellularProvider,
            networkProvider = networkProvider,
            options = ReconcileRuntimeOptions(
                what3WordsResolver = { _, _, _ -> "///local.fallback.words" }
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
        override suspend fun getCurrentFix(
            maxAgeMs: Long,
            timeoutMs: Long
        ): GuidanceResult<GpsFix> = GuidanceResult.Success(
            GpsFix(OXFORD_LAT, OXFORD_LON, ALT_M, ACC_M, 0f, AGE_MS, EPOCH_MS)
        )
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
        const val HTTP_TOO_MANY_REQUESTS = 429
        const val OXFORD_LAT = 51.7945
        const val OXFORD_LON = -1.2836
        const val ALT_M = 65.0
        const val ACC_M = 5.0f
        const val AGE_MS = 80L
        const val EPOCH_MS = 1_797_373_200_000L
        const val HEADING_DEG = 90f
        const val PUBLIC_RELEASE_EDGE_URL =
            "https://maya-spatial-edge-928564132613.europe-west2.run.app"
        const val EXPECTED_RECONCILE_URL =
            "https://maya-spatial-edge-928564132613.europe-west2.run.app/v1/spatial/reconcile"
        val MOCK_EDGE_200_JSON = """
            {
              "reconciled_location": {"latitude": 51.7946, "longitude": -1.2835, "accuracy_m": 3.8},
              "confidence_score": 0.92,
              "fallback_to_raw_gps": false,
              "comparable_waypoints": [],
              "heading_to_destination_deg": null,
              "distance_to_destination_m": null,
              "street_address": "Woodstock Road, Oxford",
              "what3words": "///filled.count.soap",
              "quota_status": {
                "gemini_exhausted": false,
                "what3words_exhausted": false,
                "exhausted_scope": null,
                "what3words_error_reason": null,
                "resupply_window_hours": 24
              }
            }
        """.trimIndent()
        val MOCK_SHARED_429_JSON = """
            {
              "error_code": "SHARED_QUOTA_EXHAUSTED",
              "exhausted_service": "GEMINI_SPATIAL",
              "exhausted_scope": "SHARED_FREE_TIER",
              "retryable": false,
              "resupply_window_hours": 24
            }
        """.trimIndent()
    }
}
