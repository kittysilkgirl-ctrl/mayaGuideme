package maya.core.storage

import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaWarningLatch

/**
 * Contract for securely persisting user consent, anonymous install identifier, per-channel
 * 24-hour quota warning latches, and optional Bring-Your-Own-Key (BYOK) credentials.
 *
 * Exposes observable reactive streams via [Flow] and suspending update functions to allow
 * asynchronous persistence (DataStore + Tink AEAD) without blocking the main/UI thread.
 */
interface SecurePreferencesStore {

    val consentGrantedFlow: Flow<Boolean>

    val geminiApiKeyFlow: Flow<String?>

    val what3wordsApiKeyFlow: Flow<String?>

    /**
     * Legacy optional base URL stream retained only as a default null flow for interface compatibility.
     */
    val edgeBaseUrlFlow: Flow<String?>
        get() = flowOf(null)

    /**
     * Legacy optional bearer stream retained only as a default null flow for interface compatibility.
     */
    val edgeApiKeyFlow: Flow<String?>
        get() = flowOf(null)

    suspend fun setConsentGranted(granted: Boolean)

    suspend fun setGeminiApiKey(apiKey: String?)

    suspend fun setWhat3wordsApiKey(apiKey: String?)

    suspend fun getOrCreateInstallId(): String

    suspend fun getQuotaWarningLatch(channel: QuotaChannel): QuotaWarningLatch

    suspend fun setQuotaWarningLatch(latch: QuotaWarningLatch)

    suspend fun resetQuotaWarningLatch(channel: QuotaChannel)

    suspend fun setEdgeBaseUrl(baseUrl: String?) = Unit

    suspend fun setEdgeApiKey(apiKey: String?) = Unit

    suspend fun clear()
}

/**
 * Pure in-memory implementation of [SecurePreferencesStore] used in unit tests and Compose previews.
 * Mirrors [TinkDataStorePreferencesStore] latch reset and trimming semantics identically.
 */
class InMemorySecurePreferencesStore(
    initialConsentGranted: Boolean = false,
    initialGeminiApiKey: String? = null,
    initialWhat3wordsApiKey: String? = null,
    initialInstallId: String? = null,
    initialEdgeBaseUrl: String? = null,
    initialEdgeApiKey: String? = null
) : SecurePreferencesStore {

    private val mutex = Mutex()

    private val _consentGranted = MutableStateFlow(initialConsentGranted)
    override val consentGrantedFlow: Flow<Boolean> = _consentGranted.asStateFlow()

    private val _geminiApiKey = MutableStateFlow(initialGeminiApiKey?.trim()?.takeIf { it.isNotEmpty() })
    override val geminiApiKeyFlow: Flow<String?> = _geminiApiKey.asStateFlow()

    private val _what3wordsApiKey = MutableStateFlow(initialWhat3wordsApiKey?.trim()?.takeIf { it.isNotEmpty() })
    override val what3wordsApiKeyFlow: Flow<String?> = _what3wordsApiKey.asStateFlow()

    private val _edgeBaseUrl = MutableStateFlow(initialEdgeBaseUrl?.trim()?.takeIf { it.isNotEmpty() })
    override val edgeBaseUrlFlow: Flow<String?> = _edgeBaseUrl.asStateFlow()

    private val _edgeApiKey = MutableStateFlow(initialEdgeApiKey?.trim()?.takeIf { it.isNotEmpty() })
    override val edgeApiKeyFlow: Flow<String?> = _edgeApiKey.asStateFlow()

    private var installId: String? = initialInstallId?.trim()?.takeIf { it.isNotEmpty() }
    private val latches: MutableMap<QuotaChannel, QuotaWarningLatch> = mutableMapOf(
        QuotaChannel.GEMINI_SPATIAL to QuotaWarningLatch(channel = QuotaChannel.GEMINI_SPATIAL),
        QuotaChannel.WHAT3WORDS to QuotaWarningLatch(channel = QuotaChannel.WHAT3WORDS)
    )

    override suspend fun setConsentGranted(granted: Boolean) {
        _consentGranted.value = granted
    }

    override suspend fun setGeminiApiKey(apiKey: String?) {
        val normalized = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        mutex.withLock {
            _geminiApiKey.value = normalized
            latches[QuotaChannel.GEMINI_SPATIAL] = QuotaWarningLatch(channel = QuotaChannel.GEMINI_SPATIAL)
        }
    }

    override suspend fun setWhat3wordsApiKey(apiKey: String?) {
        val normalized = apiKey?.trim()?.takeIf { it.isNotEmpty() }
        mutex.withLock {
            _what3wordsApiKey.value = normalized
            latches[QuotaChannel.WHAT3WORDS] = QuotaWarningLatch(channel = QuotaChannel.WHAT3WORDS)
        }
    }

    override suspend fun getOrCreateInstallId(): String = mutex.withLock {
        val existing = installId
        if (!existing.isNullOrBlank()) {
            existing
        } else {
            val generated = UUID.randomUUID().toString()
            installId = generated
            generated
        }
    }

    override suspend fun getQuotaWarningLatch(channel: QuotaChannel): QuotaWarningLatch = mutex.withLock {
        latches[channel] ?: QuotaWarningLatch(channel = channel)
    }

    override suspend fun setQuotaWarningLatch(latch: QuotaWarningLatch) {
        mutex.withLock {
            latches[latch.channel] = latch
        }
    }

    override suspend fun resetQuotaWarningLatch(channel: QuotaChannel) {
        mutex.withLock {
            latches[channel] = QuotaWarningLatch(channel = channel)
        }
    }

    override suspend fun setEdgeBaseUrl(baseUrl: String?) {
        _edgeBaseUrl.value = baseUrl?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun setEdgeApiKey(apiKey: String?) {
        _edgeApiKey.value = apiKey?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun clear() {
        mutex.withLock {
            _consentGranted.value = false
            _geminiApiKey.value = null
            _what3wordsApiKey.value = null
            _edgeBaseUrl.value = null
            _edgeApiKey.value = null
            installId = null
            latches[QuotaChannel.GEMINI_SPATIAL] = QuotaWarningLatch(channel = QuotaChannel.GEMINI_SPATIAL)
            latches[QuotaChannel.WHAT3WORDS] = QuotaWarningLatch(channel = QuotaChannel.WHAT3WORDS)
        }
    }
}
