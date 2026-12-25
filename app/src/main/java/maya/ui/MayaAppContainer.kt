package maya.ui

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import com.mayaguideme.service.camera.CameraCapturePort
import com.mayaguideme.service.camera.CameraCaptureService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import maya.BuildConfig
import maya.core.storage.TinkDataStorePreferencesStore
import maya.data.camera.CameraXSpatialCaptureGateway
import maya.data.emergency.DataStoreEmergencyPoiCacheStore
import maya.data.emergency.EmergencyServicesRepositoryImpl
import maya.data.emergency.OsrmEmergencyRouteRepository
import maya.data.emergency.OverpassEmergencyServicesDataSource
import maya.data.emergency.WebEmergencyPlaceDetailsEnricher
import maya.data.location.AndroidCellularTelemetryProvider
import maya.data.location.AndroidCompassSensorProvider
import maya.data.location.AndroidNetworkConnectivityProvider
import maya.data.location.AndroidNetworkTransitionObserver
import maya.data.location.FusedLocationProvider
import maya.data.location.HttpWhat3WordsResolver
import maya.data.logging.LogcatGuidanceDiagnosticsLogger
import maya.data.logging.LoggingBuildLocationSharePayloadUseCase
import maya.data.logging.LoggingCameraCaptureGateway
import maya.data.logging.LoggingCaptureHighPassShareBundleUseCase
import maya.data.logging.LoggingCellularTelemetryProvider
import maya.data.logging.LoggingDeleteNoteUseCase
import maya.data.logging.LoggingEmergencyPlaceDetailsEnricher
import maya.data.logging.LoggingEmergencyPoiCacheStore
import maya.data.logging.LoggingEmergencyPoiSecondaryLookupPort
import maya.data.logging.LoggingEmergencyRouteRepository
import maya.data.logging.LoggingEmergencyServicesRemoteDataSource
import maya.data.logging.LoggingEmergencyServicesRepository
import maya.data.logging.LoggingGetNotesUseCase
import maya.data.logging.LoggingLoadNearbyEmergencyServicesUseCase
import maya.data.logging.LoggingLocationProvider
import maya.data.logging.LoggingMediaRepository
import maya.data.logging.LoggingNetworkConnectivityProvider
import maya.data.logging.LoggingNotesRepository
import maya.data.logging.LoggingReconcileLocationUseCase
import maya.data.logging.LoggingResolveEmergencyPoiDetailsUseCase
import maya.data.logging.LoggingResolveGuidanceLocationUseCase
import maya.data.logging.LoggingSaveNoteUseCase
import maya.data.logging.LoggingShareIntentDispatcher
import maya.data.logging.LoggingShareSnapshotCapturer
import maya.data.logging.LoggingSpatialEdgeApiService
import maya.data.logging.LoggingSpatialEdgeClient
import maya.data.logging.LoggingSpatialReconciliationRepository
import maya.data.logging.LoggingWhat3WordsResolver
import maya.data.network.HttpClientFactory
import maya.data.notes.EncryptedMediaLocalDataSource
import maya.data.notes.EncryptedNotesLocalDataSource
import maya.data.notes.MediaRepositoryImpl
import maya.data.notes.NotesRepositoryImpl
import maya.data.notes.TinkNotesCryptoProvider
import maya.data.reconcile.SpatialEdgeApiClient
import maya.data.reconcile.SpatialEdgeApiService
import maya.data.reconcile.SpatialEdgeEndpointConfig
import maya.data.reconcile.SpatialReconciliationRepositoryImpl
import maya.data.share.AndroidShareIntentDispatcher
import maya.data.share.AndroidShareSnapshotCapturer
import maya.domain.cache.ColdStartCacheSweeper
import maya.domain.cache.TempCacheSweeper
import maya.domain.camera.CameraCaptureGateway
import maya.domain.edge.LocalGpsAnchoredEdgeClient
import maya.domain.edge.SpatialEdgeClient
import maya.domain.emergency.EmergencyPlaceDetailsEnricher
import maya.domain.emergency.EmergencyPoiCacheStore
import maya.domain.emergency.EmergencyPoiSecondaryLookupPort
import maya.domain.emergency.EmergencyRouteRepository
import maya.domain.emergency.EmergencyServicesRemoteDataSource
import maya.domain.emergency.EmergencyServicesRepository
import maya.domain.location.CellularTelemetryProvider
import maya.domain.location.LocationProvider
import maya.domain.location.NetworkConnectivityProvider
import maya.domain.location.What3WordsResolver
import maya.domain.notes.MediaRepository
import maya.domain.notes.NotesRepository
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.share.BuildLocationSharePayloadInteractor
import maya.domain.share.BuildLocationSharePayloadUseCase
import maya.domain.share.CaptureHighPassShareBundleInteractor
import maya.domain.share.CaptureHighPassShareBundleUseCase
import maya.domain.share.ShareIntentDispatcher
import maya.domain.share.ShareSnapshotCapturer
import maya.domain.usecase.DeleteNoteInteractor
import maya.domain.usecase.DeleteNoteUseCase
import maya.domain.usecase.GetNotesInteractor
import maya.domain.usecase.GetNotesUseCase
import maya.domain.usecase.LoadNearbyEmergencyServicesInteractor
import maya.domain.usecase.LoadNearbyEmergencyServicesUseCase
import maya.domain.usecase.ReconcileLocationInteractor
import maya.domain.usecase.ReconcileLocationUseCase
import maya.domain.usecase.ReconcileRuntimeOptions
import maya.domain.usecase.ResolveEmergencyPoiDetailsInteractor
import maya.domain.usecase.ResolveEmergencyPoiDetailsUseCase
import maya.domain.usecase.ResolveGuidanceLocationInteractor
import maya.domain.usecase.ResolveGuidanceLocationUseCase
import maya.domain.usecase.SaveNoteInteractor
import maya.domain.usecase.SaveNoteUseCase
import maya.ui.emergency.EmergencyServicesAssistDeps
import maya.ui.emergency.EmergencyServicesViewModel
import maya.ui.guidance.GuidanceInteractors
import maya.ui.guidance.GuidanceViewModel
import maya.ui.guidance.HudShareDependencies
import maya.ui.notes.NotesInteractors
import maya.ui.notes.NotesViewModel
import maya.ui.onboarding.OnboardingViewModel
import okhttp3.OkHttpClient

/**
 * IoC Composition Root for Maya Guide Me.
 *
 * Owns container-scoped singletons (shared base [OkHttpClient] connection pool, location/network/
 * cellular providers, [TempCacheSweeper], Tink stores, and [CameraCapturePort]) and wires
 * `by`-delegation operational logging decorators strictly on [BuildConfig.DEBUG] builds.
 */
internal class MayaAppContainer(
    private val appContext: Context,
    private val baseOkHttpClient: OkHttpClient = HttpClientFactory.sharedBaseClient
) {

    val preferencesStore: TinkDataStorePreferencesStore by lazy {
        TinkDataStorePreferencesStore(appContext)
    }

    val cameraCapturePort: CameraCapturePort by lazy {
        CameraCaptureService(appContext)
    }

    val shareSnapshotCapturer: AndroidShareSnapshotCapturer by lazy {
        AndroidShareSnapshotCapturer(
            appContext = appContext,
            cameraCaptureService = cameraCapturePort
        )
    }

    val shareIntentDispatcher: AndroidShareIntentDispatcher by lazy {
        AndroidShareIntentDispatcher(appContext = appContext)
    }

    val tempCacheSweeper: TempCacheSweeper by lazy {
        ColdStartCacheSweeper(appContext.cacheDir)
    }

    val diagnosticsLogger: LogcatGuidanceDiagnosticsLogger by lazy {
        LogcatGuidanceDiagnosticsLogger()
    }

    private val locationProvider: LocationProvider by lazy {
        debugDecorate<LocationProvider>(
            FusedLocationProvider(context = appContext, diagnosticsLogger = diagnosticsLogger),
            ::LoggingLocationProvider
        )
    }

    private val cellularProvider: CellularTelemetryProvider by lazy {
        debugDecorate<CellularTelemetryProvider>(
            AndroidCellularTelemetryProvider(appContext),
            ::LoggingCellularTelemetryProvider
        )
    }

    private val networkProvider: NetworkConnectivityProvider by lazy {
        debugDecorate<NetworkConnectivityProvider>(
            AndroidNetworkConnectivityProvider(appContext),
            ::LoggingNetworkConnectivityProvider
        )
    }

    private inline fun <T> debugDecorate(raw: T, decorate: (T) -> T): T =
        if (BuildConfig.DEBUG) decorate(raw) else raw

    fun buildOnboardingViewModel(): OnboardingViewModel =
        OnboardingViewModel(preferencesStore)

    fun buildEmergencyServicesViewModel(): EmergencyServicesViewModel {
        val rawDetailsEnricher = WebEmergencyPlaceDetailsEnricher(
            networkConnectivityProvider = networkProvider,
            callFactory = WebEmergencyPlaceDetailsEnricher.defaultOkHttpClient(baseOkHttpClient),
            diagnosticsLogger = diagnosticsLogger
        )
        val remoteDataSource = debugDecorate<EmergencyServicesRemoteDataSource>(
            OverpassEmergencyServicesDataSource(
                callFactory = OverpassEmergencyServicesDataSource.defaultOkHttpClient(
                    baseOkHttpClient
                ),
                diagnosticsLogger = diagnosticsLogger
            ),
            ::LoggingEmergencyServicesRemoteDataSource
        )
        val cacheStore = debugDecorate<EmergencyPoiCacheStore>(
            DataStoreEmergencyPoiCacheStore(appContext),
            ::LoggingEmergencyPoiCacheStore
        )
        val repository = debugDecorate<EmergencyServicesRepository>(
            EmergencyServicesRepositoryImpl(remoteDataSource = remoteDataSource, cacheStore = cacheStore),
            ::LoggingEmergencyServicesRepository
        )
        val secondaryLookupPort = debugDecorate<EmergencyPoiSecondaryLookupPort>(
            rawDetailsEnricher,
            ::LoggingEmergencyPoiSecondaryLookupPort
        )
        return EmergencyServicesViewModel(
            loadNearbyUseCase = debugDecorate<LoadNearbyEmergencyServicesInteractor>(
                LoadNearbyEmergencyServicesUseCase(repository = repository),
                ::LoggingLoadNearbyEmergencyServicesUseCase
            ),
            deps = EmergencyServicesAssistDeps(
                locationProvider = locationProvider,
                networkTransitionObserver = AndroidNetworkTransitionObserver(context = appContext),
                placeDetailsEnricher = debugDecorate<EmergencyPlaceDetailsEnricher>(
                    rawDetailsEnricher,
                    ::LoggingEmergencyPlaceDetailsEnricher
                ),
                resolvePoiDetailsUseCase = debugDecorate<ResolveEmergencyPoiDetailsInteractor>(
                    ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = secondaryLookupPort),
                    ::LoggingResolveEmergencyPoiDetailsUseCase
                ),
                routeRepository = debugDecorate<EmergencyRouteRepository>(
                    OsrmEmergencyRouteRepository(
                        callFactory = OsrmEmergencyRouteRepository.defaultOkHttpClient(
                            baseOkHttpClient
                        ),
                        networkConnectivityProvider = networkProvider,
                        diagnosticsLogger = diagnosticsLogger
                    ),
                    ::LoggingEmergencyRouteRepository
                )
            )
        )
    }

    fun buildNotesViewModel(): NotesViewModel {
        val cryptoProvider = TinkNotesCryptoProvider(appContext)
        val notesRepo = debugDecorate<NotesRepository>(
            NotesRepositoryImpl(
                localDataSource = EncryptedNotesLocalDataSource(
                    context = appContext,
                    aeadCipher = cryptoProvider.aeadCipher
                )
            ),
            ::LoggingNotesRepository
        )
        val mediaRepo = debugDecorate<MediaRepository>(
            MediaRepositoryImpl(
                localDataSource = EncryptedMediaLocalDataSource(
                    context = appContext,
                    streamingCipher = cryptoProvider.streamingCipher
                )
            ),
            ::LoggingMediaRepository
        )
        return NotesViewModel(
            consentGrantedFlow = preferencesStore.consentGrantedFlow,
            interactors = NotesInteractors(
                getNotesUseCase = debugDecorate<GetNotesInteractor>(
                    GetNotesUseCase(notesRepo),
                    ::LoggingGetNotesUseCase
                ),
                saveNoteUseCase = debugDecorate<SaveNoteInteractor>(
                    SaveNoteUseCase(notesRepo),
                    ::LoggingSaveNoteUseCase
                ),
                deleteNoteUseCase = debugDecorate<DeleteNoteInteractor>(
                    DeleteNoteUseCase(notesRepo, mediaRepo),
                    ::LoggingDeleteNoteUseCase
                ),
                mediaRepository = mediaRepo
            )
        )
    }

    fun buildGuidanceViewModel(): GuidanceViewModel {
        val edgeClient = debugDecorate<SpatialEdgeClient>(LocalGpsAnchoredEdgeClient()) {
            LoggingSpatialEdgeClient(delegate = it, componentName = "LocalGpsAnchoredEdgeClient")
        }
        val resolveUseCase = debugDecorate<ResolveGuidanceLocationInteractor>(
            ResolveGuidanceLocationUseCase(
                locationProvider = locationProvider,
                cellularProvider = cellularProvider,
                edgeClient = edgeClient,
                diagnosticsLogger = diagnosticsLogger
            ),
            ::LoggingResolveGuidanceLocationUseCase
        )
        val what3WordsResolver = debugDecorate<What3WordsResolver>(
            HttpWhat3WordsResolver(
                callFactory = HttpWhat3WordsResolver.defaultWhat3WordsOkHttpClient(baseOkHttpClient),
                diagnosticsLogger = diagnosticsLogger
            ),
            ::LoggingWhat3WordsResolver
        )
        val reconcileUseCase = debugDecorate<ReconcileLocationInteractor>(
            ReconcileLocationUseCase(
                repository = buildReconcileRepository(),
                locationProvider = locationProvider,
                cellularProvider = cellularProvider,
                networkProvider = networkProvider,
                options = ReconcileRuntimeOptions(
                    what3WordsResolver = what3WordsResolver,
                    diagnosticsLogger = diagnosticsLogger
                )
            ),
            ::LoggingReconcileLocationUseCase
        )
        return GuidanceViewModel(
            preferencesStore = preferencesStore,
            cameraCaptureGateway = debugDecorate<CameraCaptureGateway>(
                CameraXSpatialCaptureGateway(cameraCapturePort),
                ::LoggingCameraCaptureGateway
            ),
            interactors = GuidanceInteractors(
                resolveLocationUseCase = resolveUseCase,
                reconcileLocationUseCase = reconcileUseCase,
                hudShare = buildHudShareDependencies()
            ),
            compassSensorProvider = AndroidCompassSensorProvider(appContext),
            networkConnectivityProvider = networkProvider
        )
    }

    private fun buildReconcileRepository(): SpatialReconciliationRepository {
        val apiService = debugDecorate<SpatialEdgeApiClient>(
            SpatialEdgeApiService(callFactory = SpatialEdgeApiService.defaultClient(baseOkHttpClient)),
            ::LoggingSpatialEdgeApiService
        )
        return debugDecorate<SpatialReconciliationRepository>(
            SpatialReconciliationRepositoryImpl(
                apiService = apiService,
                endpointConfigProvider = {
                    SpatialEdgeEndpointConfig(
                        baseUrl = BuildConfig.MAYA_EDGE_BASE_URL,
                        consentGranted = preferencesStore.consentGrantedFlow.first(),
                        installId = preferencesStore.getOrCreateInstallId(),
                        geminiApiKey = preferencesStore.geminiApiKeyFlow.first(),
                        what3wordsApiKey = preferencesStore.what3wordsApiKeyFlow.first()
                    )
                },
                ioDispatcher = Dispatchers.IO,
                warmUpBaseUrlProvider = { BuildConfig.MAYA_EDGE_BASE_URL }
            ),
            ::LoggingSpatialReconciliationRepository
        )
    }

    private fun buildHudShareDependencies(): HudShareDependencies {
        val snapshotCapturer = debugDecorate<ShareSnapshotCapturer>(
            shareSnapshotCapturer,
            ::LoggingShareSnapshotCapturer
        )
        return HudShareDependencies(
            buildPayloadUseCase = debugDecorate<BuildLocationSharePayloadInteractor>(
                BuildLocationSharePayloadUseCase(locationProvider = locationProvider),
                ::LoggingBuildLocationSharePayloadUseCase
            ),
            captureBundleUseCase = debugDecorate<CaptureHighPassShareBundleInteractor>(
                CaptureHighPassShareBundleUseCase(snapshotCapturer = snapshotCapturer),
                ::LoggingCaptureHighPassShareBundleUseCase
            ),
            intentDispatcher = debugDecorate<ShareIntentDispatcher>(
                shareIntentDispatcher,
                ::LoggingShareIntentDispatcher
            )
        )
    }
}

internal inline fun <reified T : ViewModel> singleViewModelFactory(
    crossinline creator: () -> T
): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
    override fun <VM : ViewModel> create(modelClass: Class<VM>): VM {
        if (modelClass.isAssignableFrom(T::class.java)) {
            return modelClass.cast(creator())
                ?: error("Failed to cast ${T::class.java.simpleName}")
        }
        throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
    }
}
