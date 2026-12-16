package maya.domain.time

/**
 * Deterministic wall-clock seam for evaluating 24-hour quota resupply windows.
 *
 * Production defaults to [System.currentTimeMillis]; unit tests inject a controllable fake clock.
 */
fun interface QuotaClock {
    fun nowEpochMs(): Long
}
