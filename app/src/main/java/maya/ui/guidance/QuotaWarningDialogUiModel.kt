package maya.ui.guidance

import maya.core.storage.SecurePreferencesStore
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaLatchStatus
import maya.domain.quota.QuotaScope
import maya.domain.quota.QuotaWarningLatch
import maya.domain.reconcile.LocationSource
import maya.domain.reconcile.ReconciledFix
import maya.domain.reconcile.SpatialQuotaErrorCode
import maya.domain.reconcile.SpatialQuotaFailure
import maya.domain.reconcile.SpatialQuotaStatus
import maya.domain.reconcile.What3WordsErrorReason
import maya.domain.time.QuotaClock

/**
 * Immutable UI model for the calm one-time-per-state-change 24-hour quota resupply dialog.
 *
 * All title, body, and CTA defaults match `ui_state_and_exact_popup_copy.exact_strings`
 * in `pre-launch-free-keys-byok-and-release-branch.yaml` verbatim.
 */
data class QuotaWarningDialogUiModel(
    val channel: QuotaChannel,
    val scope: QuotaScope,
    val title: String,
    val body: String = defaultBodyFor(channel, scope, title),
    val helpUrl: String? = defaultHelpUrlFor(channel, scope),
    val primaryActionLabel: String = PRIMARY_CTA_LABEL,
    val dismissActionLabel: String = DISMISS_CTA_LABEL
) {
    companion object {
        const val PRIMARY_CTA_LABEL = "Add Key in Settings"
        const val DISMISS_CTA_LABEL = "OK"
        const val GEMINI_API_KEY_HELP_URL = "https://aistudio.google.com/apikey"

        const val SHARED_GEMINI_TITLE = "Cloud landmark checks paused for up to 24 hours"
        const val SHARED_GEMINI_BODY =
            "The shared free Gemini key has reached its limit and will not be available again " +
                "until free keys are resupplied in the next 24-hour period. Your on-phone GPS, " +
                "live compass, and map are still working. You can add your own free Gemini key " +
                "in Settings (https://aistudio.google.com/apikey) to use cloud landmark checks " +
                "straight away."

        const val SHARED_W3W_TITLE = "3-word addresses paused for up to 24 hours"
        const val SHARED_W3W_BODY =
            "The shared free what3words key has reached its limit and will not be available " +
                "again until free keys are resupplied in the next 24-hour period. Your GPS, " +
                "compass, map landmarks, and visual checks are still working, and coordinates " +
                "are shown instead. You can add your own what3words key in Settings at any time."

        const val USER_BYOK_INVALID_TITLE = "Personal API key rejected"
        const val USER_BYOK_INVALID_BODY =
            "Your personal API key in Settings was not accepted by the provider. Your on-phone " +
                "GPS, live compass, and map are still working. Update or clear the key in " +
                "Settings to switch back to the shared free keys."

        const val USER_BYOK_QUOTA_TITLE = "Personal API key limit reached for up to 24 hours"
        const val USER_BYOK_QUOTA_BODY =
            "Your personal API key has reached its quota limit until the next 24-hour period. " +
                "Your on-phone GPS, live compass, and map are still working. You can update or " +
                "clear your key in Settings at any time."

        fun forTransition(
            channel: QuotaChannel,
            scope: QuotaScope,
            isInvalidKey: Boolean
        ): QuotaWarningDialogUiModel = when {
            scope == QuotaScope.USER_BYOK && isInvalidKey -> QuotaWarningDialogUiModel(
                channel = channel,
                scope = scope,
                title = USER_BYOK_INVALID_TITLE,
                body = USER_BYOK_INVALID_BODY,
                helpUrl = null
            )
            scope == QuotaScope.USER_BYOK -> QuotaWarningDialogUiModel(
                channel = channel,
                scope = scope,
                title = USER_BYOK_QUOTA_TITLE,
                body = USER_BYOK_QUOTA_BODY,
                helpUrl = null
            )
            channel == QuotaChannel.GEMINI_SPATIAL -> QuotaWarningDialogUiModel(
                channel = channel,
                scope = QuotaScope.SHARED_FREE_TIER,
                title = SHARED_GEMINI_TITLE,
                body = SHARED_GEMINI_BODY,
                helpUrl = GEMINI_API_KEY_HELP_URL
            )
            else -> QuotaWarningDialogUiModel(
                channel = QuotaChannel.WHAT3WORDS,
                scope = QuotaScope.SHARED_FREE_TIER,
                title = SHARED_W3W_TITLE,
                body = SHARED_W3W_BODY,
                helpUrl = null
            )
        }

        private fun defaultBodyFor(
            channel: QuotaChannel,
            scope: QuotaScope,
            title: String
        ): String = when {
            title == USER_BYOK_INVALID_TITLE -> USER_BYOK_INVALID_BODY
            scope == QuotaScope.USER_BYOK -> USER_BYOK_QUOTA_BODY
            channel == QuotaChannel.GEMINI_SPATIAL -> SHARED_GEMINI_BODY
            else -> SHARED_W3W_BODY
        }

        private fun defaultHelpUrlFor(
            channel: QuotaChannel,
            scope: QuotaScope
        ): String? = if (channel == QuotaChannel.GEMINI_SPATIAL && scope == QuotaScope.SHARED_FREE_TIER) {
            GEMINI_API_KEY_HELP_URL
        } else {
            null
        }
    }
}

/**
 * Evaluates 24-hour (`86_400_000L` ms) edge-triggered quota transitions against
 * [SecurePreferencesStore] + [QuotaClock] and maintains the sequential FIFO warning dialog queue.
 */
internal class QuotaLatchCoordinator(
    private val preferencesStore: SecurePreferencesStore,
    private val quotaClock: QuotaClock
) {
    private val pendingQueue = ArrayDeque<QuotaWarningDialogUiModel>()

    /**
     * Evaluates [fix] (`HTTP 200` `quotaStatus` or `401`/`429` `quotaFailure`), persists updated
     * [QuotaWarningLatch] records, and returns the updated active dialog (preserving any currently
     * visible dialog while queueing newly triggered channel transitions in FIFO order).
     */
    suspend fun evaluateReconciledFix(
        fix: ReconciledFix,
        currentActiveDialog: QuotaWarningDialogUiModel?
    ): QuotaWarningDialogUiModel? {
        val newlyTriggered = mutableListOf<QuotaWarningDialogUiModel>()

        when {
            fix.quotaFailure != null -> evaluateQuotaFailure(fix.quotaFailure)?.let(newlyTriggered::add)
            fix.quotaStatus != null -> newlyTriggered.addAll(evaluateHttp200Status(fix.quotaStatus))
            fix.locationSource == LocationSource.HOSTED_RECONCILED -> {
                preferencesStore.resetQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL)
                if (!fix.what3words.isNullOrBlank()) {
                    preferencesStore.resetQuotaWarningLatch(QuotaChannel.WHAT3WORDS)
                }
            }
        }

        var nextActive = currentActiveDialog
        for (dialog in newlyTriggered) {
            if (nextActive == null) {
                nextActive = dialog
            } else if (nextActive.channel != dialog.channel && pendingQueue.none { it.channel == dialog.channel }) {
                pendingQueue.addLast(dialog)
            }
        }
        return nextActive
    }

    /**
     * Dismisses the active dialog and pops the next queued channel warning in FIFO order, if any.
     */
    fun popNextOrNull(): QuotaWarningDialogUiModel? = pendingQueue.removeFirstOrNull()

    private suspend fun evaluateHttp200Status(
        status: SpatialQuotaStatus
    ): List<QuotaWarningDialogUiModel> {
        val dialogs = mutableListOf<QuotaWarningDialogUiModel>()
        if (!status.geminiExhausted) {
            preferencesStore.resetQuotaWarningLatch(QuotaChannel.GEMINI_SPATIAL)
        } else {
            val scope = status.exhaustedScope ?: QuotaScope.SHARED_FREE_TIER
            maybeLatchAndBuildDialog(QuotaChannel.GEMINI_SPATIAL, scope, isInvalidKey = false)
                ?.let(dialogs::add)
        }

        if (!status.what3wordsExhausted) {
            preferencesStore.resetQuotaWarningLatch(QuotaChannel.WHAT3WORDS)
        } else {
            val scope = status.exhaustedScope ?: QuotaScope.SHARED_FREE_TIER
            val isInvalid = status.what3wordsErrorReason == What3WordsErrorReason.INVALID_KEY
            maybeLatchAndBuildDialog(QuotaChannel.WHAT3WORDS, scope, isInvalidKey = isInvalid)
                ?.let(dialogs::add)
        }
        return dialogs
    }

    private suspend fun evaluateQuotaFailure(
        failure: SpatialQuotaFailure
    ): QuotaWarningDialogUiModel? = when (failure.errorCode) {
        SpatialQuotaErrorCode.TRANSIENT_RATE_BURST,
        SpatialQuotaErrorCode.CONSENT_REQUIRED -> null
        SpatialQuotaErrorCode.SHARED_QUOTA_EXHAUSTED -> {
            val channel = failure.exhaustedService ?: QuotaChannel.GEMINI_SPATIAL
            val scope = failure.exhaustedScope ?: QuotaScope.SHARED_FREE_TIER
            maybeLatchAndBuildDialog(channel, scope, isInvalidKey = false)
        }
        SpatialQuotaErrorCode.USER_BYOK_QUOTA_EXHAUSTED -> {
            val channel = failure.exhaustedService ?: QuotaChannel.GEMINI_SPATIAL
            val scope = failure.exhaustedScope ?: QuotaScope.USER_BYOK
            maybeLatchAndBuildDialog(channel, scope, isInvalidKey = false)
        }
        SpatialQuotaErrorCode.USER_BYOK_INVALID -> {
            val channel = failure.exhaustedService ?: QuotaChannel.GEMINI_SPATIAL
            val scope = failure.exhaustedScope ?: QuotaScope.USER_BYOK
            maybeLatchAndBuildDialog(channel, scope, isInvalidKey = true)
        }
    }

    private suspend fun maybeLatchAndBuildDialog(
        channel: QuotaChannel,
        scope: QuotaScope,
        isInvalidKey: Boolean
    ): QuotaWarningDialogUiModel? {
        val nowMs = quotaClock.nowEpochMs()
        val existing = preferencesStore.getQuotaWarningLatch(channel)
        return if (existing.isSuppressedAt(nowEpochMs = nowMs, activeScope = scope)) {
            null
        } else {
            preferencesStore.setQuotaWarningLatch(
                QuotaWarningLatch(
                    channel = channel,
                    scope = scope,
                    status = QuotaLatchStatus.EXHAUSTED_NOTIFIED,
                    exhaustedAtEpochMs = nowMs
                )
            )
            QuotaWarningDialogUiModel.forTransition(
                channel = channel,
                scope = scope,
                isInvalidKey = isInvalidKey
            )
        }
    }
}
