package maya.domain.reconcile

/**
 * Clean Architecture domain contract for hosted `maya-spatial-edge` spatial reconciliation.
 */
fun interface SpatialReconciliationRepository {
    /**
     * Dispatches [snapshot] (with or without a 768px grayscale image) to `POST /v1/spatial/reconcile`
     * and returns a [Result] wrapping [ReconciledFix] without throwing uncaught exceptions.
     *
     * Verified by:
     * - ReconcileLocationUseCaseTest.`no-photo snapshot reconciles hosted fix and comparable waypoints`
     * - ReconcileLocationUseCaseTest.`network or HTTP failure degrades cleanly to RAW_GPS_FALLBACK`
     */
    suspend fun reconcile(snapshot: SpatialSnapshot): Result<ReconciledFix>

    /**
     * Lightweight, zero-telemetry Cloud Run cold-start pre-warm (`GET /health`).
     * Swallows all transport and HTTP errors silently, returning `true` only on HTTP 2xx.
     */
    suspend fun warmUp(): Boolean = false
}
