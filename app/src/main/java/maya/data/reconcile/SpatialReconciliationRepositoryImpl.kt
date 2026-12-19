package maya.data.reconcile

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialReconciliationRepository
import maya.domain.reconcile.SpatialSnapshot

/**
 * Concrete [SpatialReconciliationRepository] running on [ioDispatcher] (`Dispatchers.IO`),
 * mapping [SpatialSnapshot] to [SpatialReconcileRequestDto] and trapping network/parse
 * failures into [Result.failure] while propagating [CancellationException] cooperatively.
 */
class SpatialReconciliationRepositoryImpl(
    private val apiService: SpatialEdgeApiService,
    private val endpointConfigProvider: suspend () -> SpatialEdgeEndpointConfig,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val warmUpBaseUrlProvider: (suspend () -> String)? = null
) : SpatialReconciliationRepository {

    /**
     * Dispatches [snapshot] to `maya-spatial-edge` and maps the response to [ReconciledFix].
     */
    override suspend fun reconcile(snapshot: SpatialSnapshot): Result<ReconciledFix> =
        withContext(ioDispatcher) {
            try {
                val config = endpointConfigProvider()
                val responseDto = apiService.reconcile(
                    endpoint = config,
                    requestDto = snapshot.toDto()
                )
                Result.success(responseDto.toDomain())
            } catch (ce: CancellationException) {
                throw ce
            } catch (ioe: IOException) {
                Result.failure(ioe)
            } catch (iae: IllegalArgumentException) {
                Result.failure(iae)
            }
        }

    /**
     * Issues a silent, zero-telemetry `GET /health` pre-warm on [ioDispatcher] without touching
     * user telemetry or surfacing errors.
     */
    override suspend fun warmUp(): Boolean =
        withContext(ioDispatcher) {
            try {
                val baseUrl = warmUpBaseUrlProvider?.invoke() ?: endpointConfigProvider().baseUrl
                apiService.warmUp(baseUrl)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: IOException) {
                false
            } catch (_: IllegalArgumentException) {
                false
            }
        }
}
