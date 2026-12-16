package maya.core.storage

import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.stringPreferencesKey
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaLatchStatus
import maya.domain.quota.QuotaScope
import maya.domain.quota.QuotaWarningLatch

/**
 * Internal compact serializer for persisting [QuotaWarningLatch] records inside Tink AEAD ciphertexts.
 */
internal object QuotaLatchCodec {

    private const val DELIMITER = "|"
    private const val EXPECTED_PARTS = 4
    private const val INDEX_CHANNEL = 0
    private const val INDEX_SCOPE = 1
    private const val INDEX_STATUS = 2
    private const val INDEX_TIMESTAMP = 3

    private val KEY_LATCH_GEMINI = stringPreferencesKey("quota_latch_gemini_spatial_enc")
    private val KEY_LATCH_W3W = stringPreferencesKey("quota_latch_what3words_enc")

    fun preferenceKeyFor(channel: QuotaChannel): Preferences.Key<String> = when (channel) {
        QuotaChannel.GEMINI_SPATIAL -> KEY_LATCH_GEMINI
        QuotaChannel.WHAT3WORDS -> KEY_LATCH_W3W
    }

    fun encode(latch: QuotaWarningLatch): String = listOf(
        latch.channel.name,
        latch.scope.name,
        latch.status.name,
        latch.exhaustedAtEpochMs?.toString().orEmpty()
    ).joinToString(DELIMITER)

    fun decode(channel: QuotaChannel, raw: String?): QuotaWarningLatch {
        val parts = raw?.split(DELIMITER)?.takeIf { it.size == EXPECTED_PARTS }
            ?: return QuotaWarningLatch(channel = channel)

        val parsedChannel = enumValueOrNull<QuotaChannel>(parts[INDEX_CHANNEL])
        val parsedScope = enumValueOrNull<QuotaScope>(parts[INDEX_SCOPE])
        val parsedStatus = enumValueOrNull<QuotaLatchStatus>(parts[INDEX_STATUS])
        val rawTs = parts[INDEX_TIMESTAMP]
        val parsedTs = if (rawTs.isEmpty()) null else rawTs.toLongOrNull()
        val tsValid = rawTs.isEmpty() || parsedTs != null

        val headerMatches = parsedChannel == channel && parsedScope != null
        val statusMatches = parsedStatus != null && tsValid
        return if (headerMatches && statusMatches) {
            QuotaWarningLatch(
                channel = channel,
                scope = requireNotNull(parsedScope),
                status = requireNotNull(parsedStatus),
                exhaustedAtEpochMs = parsedTs
            )
        } else {
            QuotaWarningLatch(channel = channel)
        }
    }

    private inline fun <reified T : Enum<T>> enumValueOrNull(name: String): T? =
        enumValues<T>().firstOrNull { it.name == name }
}
