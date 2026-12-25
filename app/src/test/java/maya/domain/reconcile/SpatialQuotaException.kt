package maya.domain.reconcile

import java.io.IOException

/**
 * Pure domain test [IOException] carrying a structured [SpatialQuotaFailure] for unit tests.
 */
class SpatialQuotaException(
    override val quotaFailure: SpatialQuotaFailure,
    message: String = "Spatial quota error: ${quotaFailure.errorCode} (HTTP ${quotaFailure.httpStatus})"
) : IOException(message), SpatialQuotaErrorCarrier
