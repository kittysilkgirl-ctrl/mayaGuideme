package maya.domain.quota

/**
 * Persistent per-channel quota warning latch supporting one-time-per-transition 24-hour pop-ups.
 */
data class QuotaWarningLatch(
    val channel: QuotaChannel,
    val scope: QuotaScope = QuotaScope.SHARED_FREE_TIER,
    val status: QuotaLatchStatus = QuotaLatchStatus.AVAILABLE,
    val exhaustedAtEpochMs: Long? = null
) {
    /**
     * Returns true when [status] is [QuotaLatchStatus.EXHAUSTED_NOTIFIED] and fewer than
     * [QUOTA_RESUPPLY_WINDOW_MS] (24 hours) have elapsed since [exhaustedAtEpochMs].
     */
    fun isSuppressedAt(nowEpochMs: Long, activeScope: QuotaScope): Boolean {
        val isMatchingExhausted = status == QuotaLatchStatus.EXHAUSTED_NOTIFIED && scope == activeScope
        val latchedAt = exhaustedAtEpochMs
        return isMatchingExhausted &&
            latchedAt != null &&
            (nowEpochMs - latchedAt) in 0L until QUOTA_RESUPPLY_WINDOW_MS
    }
}

/**
 * Independent upstream signal channels whose free-tier or personal BYOK quotas degrade separately.
 */
enum class QuotaChannel {
    GEMINI_SPATIAL,
    WHAT3WORDS
}

/**
 * Credential pool whose quota or validity triggered a channel state transition.
 */
enum class QuotaScope {
    SHARED_FREE_TIER,
    USER_BYOK
}

/**
 * Edge-triggered notification latch state persisted across requests and app restarts.
 */
enum class QuotaLatchStatus {
    AVAILABLE,
    EXHAUSTED_NOTIFIED
}

/**
 * 24-hour quota resupply window in milliseconds (`86_400_000L`).
 */
const val QUOTA_RESUPPLY_WINDOW_MS: Long = 86_400_000L
