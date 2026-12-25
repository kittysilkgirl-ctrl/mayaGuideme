package maya.data.logging

import java.io.ByteArrayInputStream
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import maya.data.reconcile.CameraOrientationDto
import maya.data.reconcile.GpsRawDto
import maya.data.reconcile.NetworkLinkDto
import maya.data.reconcile.ReconciledLocationDto
import maya.data.reconcile.SpatialEdgeApiClient
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconcileRequestDto
import maya.data.reconcile.SpatialReconcileResponseDto
import maya.domain.camera.CameraCaptureGateway
import maya.domain.edge.AtomicLocationPayload
import maya.domain.edge.LocalGpsAnchoredEdgeClient
import maya.domain.emergency.CachedEmergencyCell
import maya.domain.emergency.EmergencyFetchOutcome
import maya.domain.emergency.EmergencyPlaceDetailsEnricher
import maya.domain.emergency.EmergencyPoiCacheStore
import maya.domain.emergency.EmergencyPoiContactDetails
import maya.domain.emergency.EmergencyPoiSecondaryLookupPort
import maya.domain.emergency.EmergencyPoiSecondaryLookupResult
import maya.domain.emergency.EmergencyRoute
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.emergency.EmergencyServicesResult
import maya.domain.emergency.EmergencyTravelMode
import maya.domain.emergency.NearbyEmergencyServices
import maya.domain.emergency.PoiFieldState
import maya.domain.image.EncodedSpatialImage
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.logging.NoOpGuidanceDiagnosticsLogger
import maya.domain.model.CellularTelemetry
import maya.domain.model.GpsFix
import maya.domain.model.GuidanceResult
import maya.domain.model.ResolutionSource
import maya.domain.model.ResolvedLocation
import maya.domain.notes.MediaLoadResult
import maya.domain.notes.MediaRepository
import maya.domain.notes.NoteEntry
import maya.domain.notes.NotesLoadResult
import maya.domain.notes.NotesRepository
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.SpatialSnapshot
import maya.domain.share.BuildLocationSharePayloadInteractor
import maya.domain.share.CaptureHighPassShareBundleInteractor
import maya.domain.share.CapturedShareBundle
import maya.domain.share.LocationShareTelemetrySnapshot
import maya.domain.share.ShareChannel
import maya.domain.share.ShareDispatchOutcome
import maya.domain.share.ShareDispatchRequest
import maya.domain.share.ShareImageProfile
import maya.domain.share.ShareIntentDispatcher
import maya.domain.share.ShareRecipient
import maya.domain.share.ShareSnapshotCapturer
import maya.domain.usecase.DeleteNoteInteractor
import maya.domain.usecase.DeleteNoteOutcome
import maya.domain.usecase.GetNotesInteractor
import maya.domain.usecase.LoadNearbyEmergencyServicesInteractor
import maya.domain.usecase.ReconcileInput
import maya.domain.usecase.ReconcileLocationInteractor
import maya.domain.usecase.ResolveEmergencyPoiDetailsInteractor
import maya.domain.usecase.ResolveGuidanceLocationInteractor
import maya.domain.usecase.SaveNoteInteractor
import maya.domain.usecase.SaveNoteRequest
import maya.domain.usecase.SaveNoteResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class OperationalLoggingDecoratorsTest {

    private val sampleGps = GpsFix(
        latitude = 51.5074,
        longitude = -0.1278,
        horizontalAccuracyM = 8.5f,
        timestampEpochMs = 1_700_000_000_000L,
        fixAgeMs = 500L
    )

    private val sampleImage = EncodedSpatialImage(
        widthPx = 768,
        heightPx = 576,
        base64Data = "RAW_BASE64_SECRET_PAYLOAD_BYTES",
        thumbnailArgbPixels = IntArray(4)
    )

    private val samplePlace = EmergencyServicePlace(
        id = "node/101",
        name = "Central Police Station",
        type = EmergencyServiceType.POLICE,
        latitude = 51.508,
        longitude = -0.125,
        distanceMeters = 240.0
    )

    private val sampleServices = NearbyEmergencyServices(
        policeStation = samplePlace,
        accidentAndEmergency = null,
        searchRadiusMeters = 8_000
    )

    private val sampleFix = ReconciledFix(
        latitude = 51.5074,
        longitude = -0.1278,
        accuracyMeters = 5f,
        confidenceScore = 0.95f,
        locationSource = LocationSource.HOSTED_RECONCILED
    )

    @Test
    fun `edge and what3words decorators log class method params and redact API keys and raw images`() =
        runBlocking {
            val entries = mutableListOf<Pair<String, String>>()
            val sink: OperationalLogSink = { tag, msg -> entries += tag to msg }

            val loggingApi = LoggingSpatialEdgeApiService(fakeSpatialEdgeApi(), sink)
            val endpoint = SpatialEdgeEndpointConfig(
                baseUrl = "https://maya-edge.example.com",
                consentGranted = true,
                installId = "install-42",
                geminiApiKey = "AIzaSySuperSecretKey123",
                what3wordsApiKey = "W3W-SUPER-SECRET-KEY"
            )
            val dto = SpatialReconcileRequestDto(
                captureEpochMs = 1_700_000_000_000L,
                image768HighpassBase64 = "SUPER_LONG_BASE64_FRAME_DATA",
                gpsRaw = GpsRawDto(51.5074, -0.1278, 8.5f, null, null),
                cameraOrientation = CameraOrientationDto(180f, 0f, 0f),
                networkLink = NetworkLinkDto("WIFI", null),
                navigationTarget = null
            )

            assertEquals("Whitehall", loggingApi.reconcile(endpoint, dto).streetAddress)
            assertTrue(loggingApi.warmUp("https://maya-edge.example.com"))

            val loggingEdgeClient = LoggingSpatialEdgeClient(
                delegate = LocalGpsAnchoredEdgeClient(),
                componentName = "HttpSpatialEdgeClient",
                log = sink
            )
            val payload = AtomicLocationPayload("cap-1", 1_700_000_000_000L, sampleGps, null, sampleImage)
            val edgeResult = loggingEdgeClient.resolveLocation(
                payload = payload,
                geminiApiKey = "AQ.SecretEnterpriseKey999",
                what3wordsApiKey = "W3W-KEY-999",
                consentGranted = true
            )
            assertTrue(edgeResult is GuidanceResult.Success)

            val loggingW3w = LoggingWhat3WordsResolver(
                delegate = { _, _, _ -> "filled.count.soap" },
                log = sink
            )
            assertEquals("filled.count.soap", loggingW3w.resolveThreeWords(51.5074, -0.1278, "W3W-PRIVATE"))

            assertEquals(4, entries.size)
            assertTrue(entries.all { it.first == MAYA_OPERATIONAL_LOG_TAG })
            assertTrue(entries[0].second.startsWith("SpatialEdgeApiService.reconcile("))
            assertTrue(entries[1].second.startsWith("SpatialEdgeApiService.warmUp("))
            assertTrue(entries[2].second.startsWith("HttpSpatialEdgeClient.resolveLocation("))
            assertTrue(entries[3].second.startsWith("HttpWhat3WordsResolver.resolveThreeWords("))

            val combined = entries.joinToString("\n") { it.second }
            assertFalse(combined.contains("AIzaSySuperSecretKey123"))
            assertFalse(combined.contains("AQ.SecretEnterpriseKey999"))
            assertFalse(combined.contains("W3W-SUPER-SECRET-KEY"))
            assertFalse(combined.contains("W3W-KEY-999"))
            assertFalse(combined.contains("W3W-PRIVATE"))
            assertFalse(combined.contains("SUPER_LONG_BASE64_FRAME_DATA"))
            assertFalse(combined.contains("RAW_BASE64_SECRET_PAYLOAD_BYTES"))
        }

    @Test
    fun `reconciliation repository and reconcile use case decorators log and redact inputs`() =
        runBlocking {
            val entries = mutableListOf<String>()
            val sink: OperationalLogSink = { _, msg -> entries += msg }

            val repo = LoggingSpatialReconciliationRepository(
                delegate = object : SpatialReconciliationRepository {
                    override suspend fun reconcile(snapshot: SpatialSnapshot) = Result.success(sampleFix)
                    override suspend fun warmUp() = true
                },
                log = sink
            )
            val snapshot = SpatialSnapshot(
                captureEpochMs = 1_700_000_000_000L,
                image768HighpassBase64 = "SECRET_IMAGE_BLOB",
                gpsRaw = sampleGps,
                azimuthDeg = 90f,
                transportType = "CELLULAR"
            )
            assertEquals(sampleFix, repo.reconcile(snapshot).getOrThrow())
            assertTrue(repo.warmUp())

            val reconcileUseCase = LoggingReconcileLocationUseCase(
                delegate = object : ReconcileLocationInteractor {
                    override suspend fun warmUp(consentGranted: Boolean) = consentGranted
                    override suspend fun execute(input: ReconcileInput) = GuidanceResult.Success(sampleFix)
                },
                log = sink
            )
            assertTrue(reconcileUseCase.warmUp(consentGranted = true))
            val input = ReconcileInput(
                consentGranted = true,
                imageBase64 = "RAW_IMAGE_BASE64_SHOULD_NOT_LOG",
                what3wordsApiKey = "PRIVATE_W3W_TOKEN"
            )
            assertTrue(reconcileUseCase.execute(input) is GuidanceResult.Success)

            assertEquals(4, entries.size)
            assertTrue(entries[0].startsWith("SpatialReconciliationRepository.reconcile("))
            assertEquals("SpatialReconciliationRepository.warmUp()", entries[1])
            assertEquals("ReconcileLocationUseCase.warmUp(consentGranted=true)", entries[2])
            assertTrue(entries[3].startsWith("ReconcileLocationUseCase.execute("))

            val combined = entries.joinToString("\n")
            assertFalse(combined.contains("SECRET_IMAGE_BLOB"))
            assertFalse(combined.contains("RAW_IMAGE_BASE64_SHOULD_NOT_LOG"))
            assertFalse(combined.contains("PRIVATE_W3W_TOKEN"))
        }

    @Test
    fun `resolve guidance use case decorator delegates properties and redacts keys`() = runBlocking {
        val entries = mutableListOf<String>()
        val sink: OperationalLogSink = { _, msg -> entries += msg }
        val resolvedLoc = ResolvedLocation(
            latitude = 51.5074,
            longitude = -0.1278,
            confidenceMeters = 8.5,
            latLonDisplay = "51.50740, -0.12780",
            streetAddress = null,
            what3words = null,
            resolutionSource = ResolutionSource.GPS_ANCHORED
        )
        val resolveUseCase = LoggingResolveGuidanceLocationUseCase(
            delegate = object : ResolveGuidanceLocationInteractor {
                override val diagnosticsLogger = NoOpGuidanceDiagnosticsLogger
                override suspend fun acquireGpsAnchor(consentGranted: Boolean) =
                    GuidanceResult.Success(resolvedLoc)
                override suspend fun execute(
                    image: EncodedSpatialImage,
                    consentGranted: Boolean,
                    geminiApiKey: String?,
                    what3wordsApiKey: String?,
                    onGpsAnchored: (ResolvedLocation) -> Unit
                ) = GuidanceResult.Success(resolvedLoc)
            },
            log = sink
        )

        assertSame(NoOpGuidanceDiagnosticsLogger, resolveUseCase.diagnosticsLogger)
        assertTrue(resolveUseCase.acquireGpsAnchor(true) is GuidanceResult.Success)
        assertTrue(resolveUseCase.execute(sampleImage, true, "AIzaSecret", "W3wSecret") is GuidanceResult.Success)

        assertEquals(2, entries.size)
        assertEquals("ResolveGuidanceLocationUseCase.acquireGpsAnchor(consentGranted=true)", entries[0])
        assertTrue(entries[1].startsWith("ResolveGuidanceLocationUseCase.execute("))
        assertFalse(entries[1].contains("AIzaSecret"))
        assertFalse(entries[1].contains("W3wSecret"))
    }

    @Test
    fun `emergency repository datasource and cache decorators log calls cleanly`() = runBlocking {
        val entries = mutableListOf<String>()
        val sink: OperationalLogSink = { _, msg -> entries += msg }
        val outcome = EmergencyFetchOutcome.Success(sampleServices)

        val repo = LoggingEmergencyServicesRepository(fakeEmergencyRepository(outcome), sink)
        val remote = LoggingEmergencyServicesRemoteDataSource(
            delegate = object : EmergencyServicesRemoteDataSource {
                override suspend fun fetchNearby(latitude: Double, longitude: Double) = outcome
            },
            log = sink
        )
        val cache = LoggingEmergencyPoiCacheStore(fakeEmergencyCache(), sink)

        assertEquals(sampleServices, repo.findNearestServices(51.5, -0.1).getOrThrow())
        assertEquals(sampleServices, repo.peekFreshInMemory(51.5, -0.1))
        assertEquals(outcome, repo.preCacheNearby(51.5, -0.1))
        assertEquals(outcome, repo.loadNearbyServices(51.5, -0.1, forceRefresh = true))
        assertEquals(outcome, remote.fetchNearby(51.5, -0.1))
        cache.readFresh(51.5, -0.1, 100L, 200L, 1500.0)
        cache.readStaleWithinRadius(51.5, -0.1, 100L, 300L, 15000.0)
        cache.write(51.5, -0.1, sampleServices, 100L)

        assertEquals(8, entries.size)
        assertTrue(entries.any { it.startsWith("OverpassEmergencyServicesDataSource.fetchNearby(") })
        assertTrue(entries.any { it.startsWith("EmergencyPoiCacheStore.write(") })
    }

    @Test
    fun `emergency route enrichment and use case decorators log calls cleanly`() = runBlocking {
        val entries = mutableListOf<String>()
        val sink: OperationalLogSink = { _, msg -> entries += msg }
        val details = EmergencyPoiContactDetails(
            poiId = samplePlace.id,
            addressState = PoiFieldState.Resolved("1 High St"),
            phoneState = PoiFieldState.Resolved("101")
        )

        val routeRepo = LoggingEmergencyRouteRepository(
            delegate = object : EmergencyRouteRepository {
                override suspend fun buildRoute(
                    originLat: Double,
                    originLon: Double,
                    destination: EmergencyServicePlace
                ) = EmergencyRoute.directFallback(originLat, originLon, destination)
            },
            log = sink
        )
        val enricher = LoggingEmergencyPlaceDetailsEnricher(
            delegate = object : EmergencyPlaceDetailsEnricher {
                override suspend fun enrichIfNeeded(place: EmergencyServicePlace) = place
            },
            log = sink
        )
        val lookupPort = LoggingEmergencyPoiSecondaryLookupPort(
            delegate = object : EmergencyPoiSecondaryLookupPort {
                override suspend fun lookupAddressAndCountry(poi: EmergencyServicePlace) =
                    EmergencyPoiSecondaryLookupResult(address = "1 High St", countryCode = "GB")
                override suspend fun lookupPhone(poi: EmergencyServicePlace) = "020 7946 0000"
            },
            log = sink
        )
        val loadUseCase = LoggingLoadNearbyEmergencyServicesUseCase(fakeLoadEmergencyInteractor(), sink)
        val resolveDetails = LoggingResolveEmergencyPoiDetailsUseCase(
            delegate = object : ResolveEmergencyPoiDetailsInteractor {
                override fun resolveAsFlow(
                    poi: EmergencyServicePlace,
                    osmTags: Map<String, String>
                ): Flow<EmergencyPoiContactDetails> = flowOf(details)
                override suspend fun resolve(
                    poi: EmergencyServicePlace,
                    osmTags: Map<String, String>
                ) = details
            },
            log = sink
        )
        routeRepo.buildRoute(51.5, -0.1, samplePlace)
        routeRepo.buildRoute(51.5, -0.1, samplePlace, EmergencyTravelMode.TRANSIT)
        assertEquals(samplePlace, enricher.enrichIfNeeded(samplePlace))
        assertEquals("GB", lookupPort.lookupAddressAndCountry(samplePlace).countryCode)
        assertEquals("020 7946 0000", lookupPort.lookupPhone(samplePlace))
        assertEquals(sampleServices, loadUseCase.peekCachedForImmediateRender(51.5, -0.1))
        assertTrue(loadUseCase.preCache(51.5, -0.1) is EmergencyServicesResult.Success)
        assertTrue(loadUseCase.execute(51.5, -0.1, true) is EmergencyServicesResult.Success)
        assertEquals(details, resolveDetails.resolveAsFlow(samplePlace, mapOf("phone" to "101")).first())
        assertEquals(details, resolveDetails.resolve(samplePlace, emptyMap()))

        assertEquals(10, entries.size)
        val hasTransitRouteLog = entries.any {
            it.startsWith("OsrmEmergencyRouteRepository.buildRoute(") && it.contains("TRANSIT")
        }
        assertTrue(hasTransitRouteLog)
        assertTrue(entries.any { it.startsWith("ResolveEmergencyPoiDetailsUseCase.resolveAsFlow(") })
    }

    @Test
    fun `sensor and camera decorators delegate and log calls`() = runBlocking {
        val entries = mutableListOf<String>()
        val sink: OperationalLogSink = { _, msg -> entries += msg }

        val locProvider = LoggingLocationProvider(
            delegate = object : LocationProvider {
                override fun isLocationEnabled() = true
                override suspend fun getCurrentFix(maxAgeMs: Long, timeoutMs: Long) =
                    GuidanceResult.Success(sampleGps)
            },
            log = sink
        )
        val cellProvider = LoggingCellularTelemetryProvider(
            delegate = object : CellularTelemetryProvider {
                override suspend fun collectCellularTelemetry(timeoutMs: Long): CellularTelemetry? = null
            },
            log = sink
        )
        val netProvider = LoggingNetworkConnectivityProvider(
            delegate = object : NetworkConnectivityProvider {
                override fun isOnline() = true
                override fun currentTransportType() = "WIFI"
            },
            log = sink
        )
        val cameraGateway = LoggingCameraCaptureGateway(
            delegate = object : CameraCaptureGateway {
                override suspend fun captureAndProcess() = GuidanceResult.Success(sampleImage)
            },
            log = sink
        )

        assertTrue(locProvider.isLocationEnabled())
        assertTrue(locProvider.getCurrentFix() is GuidanceResult.Success)
        cellProvider.collectCellularTelemetry()
        assertTrue(netProvider.isOnline())
        assertEquals("WIFI", netProvider.currentTransportType())
        assertTrue(cameraGateway.captureAndProcess() is GuidanceResult.Success)
        assertEquals(6, entries.size)
    }

    @Test
    fun `share decorators delegate and suppress recipient details`() = runBlocking {
        val entries = mutableListOf<String>()
        val sink: OperationalLogSink = { _, msg -> entries += msg }

        val buildShare = LoggingBuildLocationSharePayloadUseCase(
            BuildLocationSharePayloadInteractor { "Share payload" },
            sink
        )
        val captureBundle = LoggingCaptureHighPassShareBundleUseCase(
            CaptureHighPassShareBundleInteractor { _, _ -> CapturedShareBundle() },
            sink
        )
        val shareCapturer = LoggingShareSnapshotCapturer(
            ShareSnapshotCapturer { _, _ -> CapturedShareBundle() },
            sink
        )
        val shareDispatcher = LoggingShareIntentDispatcher(
            ShareIntentDispatcher { ShareDispatchOutcome.Launched() },
            sink
        )

        buildShare.execute(LocationShareTelemetrySnapshot(hasLocationPermission = true, isOffline = false))
        captureBundle.execute(ShareChannel.MMS, hasCameraPermission = true)
        shareCapturer.captureShareBundle(ShareImageProfile.MMS_768P, hasCameraPermission = true)
        shareDispatcher.dispatchShare(
            ShareDispatchRequest(
                channel = ShareChannel.SMS,
                recipient = ShareRecipient(ShareChannel.SMS, "Alice", "+447700900123"),
                payloadText = "PRIVATE_SMS_BODY"
            )
        )

        assertEquals(4, entries.size)
        val combined = entries.joinToString("\n")
        assertFalse(combined.contains("+447700900123"))
        assertFalse(combined.contains("PRIVATE_SMS_BODY"))
    }

    @Test
    fun `notes and media decorators delegate and suppress private note contents`() = runBlocking {
        val entries = mutableListOf<String>()
        val sink: OperationalLogSink = { _, msg -> entries += msg }
        val sampleNote = NoteEntry(
            id = "note-1",
            text = "PRIVATE_JOURNAL_CONTENT_DO_NOT_LOG",
            createdAtEpochMs = 1L,
            updatedAtEpochMs = 2L
        )
        val notesRepo = LoggingNotesRepository(
            delegate = object : NotesRepository {
                override suspend fun getNotes() = NotesLoadResult(notes = listOf(sampleNote))
                override suspend fun getNoteById(noteId: String) = sampleNote
                override suspend fun saveNote(note: NoteEntry) = Unit
                override suspend fun deleteNote(noteId: String) = true
            },
            log = sink
        )
        val mediaRepo = LoggingMediaRepository(
            delegate = object : MediaRepository {
                override suspend fun saveEncryptedImage(mediaId: String, inputStream: java.io.InputStream) =
                    Result.success(Unit)
                override suspend fun saveEncryptedImageBytes(mediaId: String, bytes: ByteArray) =
                    Result.success(Unit)
                override suspend fun readEncryptedImage(mediaId: String) = MediaLoadResult.Missing
                override suspend fun deleteEncryptedImage(mediaId: String) = true
            },
            log = sink
        )
        val getNotes = LoggingGetNotesUseCase(GetNotesInteractor { NotesLoadResult(emptyList()) }, sink)
        val saveNote = LoggingSaveNoteUseCase(SaveNoteInteractor { SaveNoteResult.Success(sampleNote) }, sink)
        val deleteNote = LoggingDeleteNoteUseCase(DeleteNoteInteractor { DeleteNoteOutcome(true, 1) }, sink)

        notesRepo.getNotes()
        notesRepo.getNoteById("note-1")
        notesRepo.saveNote(sampleNote)
        notesRepo.deleteNote("note-1")
        mediaRepo.saveEncryptedImage("m1", ByteArrayInputStream(byteArrayOf(1, 2, 3)))
        mediaRepo.saveEncryptedImageBytes("m1", byteArrayOf(1, 2, 3, 4))
        mediaRepo.readEncryptedImage("m1")
        mediaRepo.deleteEncryptedImage("m1")
        getNotes.execute()
        saveNote.execute(SaveNoteRequest(text = "PRIVATE_DRAFT_SECRET"))
        deleteNote.execute("note-1")

        assertEquals(11, entries.size)
        val combined = entries.joinToString("\n")
        assertFalse(combined.contains("PRIVATE_JOURNAL_CONTENT_DO_NOT_LOG"))
        assertFalse(combined.contains("PRIVATE_DRAFT_SECRET"))
    }

    private fun fakeSpatialEdgeApi(): SpatialEdgeApiClient = object : SpatialEdgeApiClient {
        override suspend fun reconcile(
            endpoint: SpatialEdgeEndpointConfig,
            requestDto: SpatialReconcileRequestDto
        ): SpatialReconcileResponseDto = SpatialReconcileResponseDto(
            reconciledLocation = ReconciledLocationDto(51.5074, -0.1278, 6.0f),
            confidenceScore = 0.9f,
            fallbackToRawGps = false,
            comparableWaypoints = emptyList(),
            headingToDestinationDeg = null,
            distanceToDestinationM = null,
            streetAddress = "Whitehall",
            what3words = "filled.count.soap",
            matchedLandmarkName = null,
            groundingSentence = null
        )

        override suspend fun warmUp(baseUrl: String): Boolean = true
    }

    private fun fakeEmergencyRepository(
        outcome: EmergencyFetchOutcome
    ): EmergencyServicesRepository = object : EmergencyServicesRepository {
        override suspend fun findNearestServices(latitude: Double, longitude: Double) =
            Result.success(sampleServices)
        override fun peekFreshInMemory(latitude: Double, longitude: Double) = sampleServices
        override suspend fun preCacheNearby(latitude: Double, longitude: Double) = outcome
        override suspend fun loadNearbyServices(
            latitude: Double,
            longitude: Double,
            forceRefresh: Boolean
        ) = outcome
    }

    private fun fakeEmergencyCache(): EmergencyPoiCacheStore = object : EmergencyPoiCacheStore {
        override suspend fun readFresh(
            latitude: Double,
            longitude: Double,
            nowEpochMs: Long,
            freshTtlMs: Long,
            maxDriftMeters: Double
        ): CachedEmergencyCell? = null
        override suspend fun readStaleWithinRadius(
            latitude: Double,
            longitude: Double,
            nowEpochMs: Long,
            maxStaleAgeMs: Long,
            maxDistanceMeters: Double
        ): CachedEmergencyCell? = null
        override suspend fun write(
            latitude: Double,
            longitude: Double,
            services: NearbyEmergencyServices,
            nowEpochMs: Long
        ) = Unit
    }

    private fun fakeLoadEmergencyInteractor(): LoadNearbyEmergencyServicesInteractor =
        object : LoadNearbyEmergencyServicesInteractor {
            override fun peekCachedForImmediateRender(latitude: Double?, longitude: Double?) = sampleServices
            override suspend fun preCache(latitude: Double?, longitude: Double?) =
                EmergencyServicesResult.Success(sampleServices)
            override suspend fun execute(
                latitude: Double?,
                longitude: Double?,
                forceRefresh: Boolean
            ) = EmergencyServicesResult.Success(sampleServices)
        }
}
