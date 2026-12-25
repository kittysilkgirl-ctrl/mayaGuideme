package maya.core.storage

import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import maya.domain.quota.QuotaChannel
import maya.domain.quota.QuotaWarningLatch

/**
 * Pure in-memory test fake for [SecurePreferencesStore] mirroring [TinkDataStorePreferencesStore]
 * latch reset and trimming semantics identically without shipping test doubles in `src/main`.
 */
class InMemorySecurePreferencesStore(
    initialConsentGranted: Boolean = false,
    initialGeminiApiKey: String? = null,
    initialWhat3wordsApiKey: String? = null,
    initialInstallId: String? = null,
    initialShowExactCoordinates: Boolean = true
) : SecurePreferencesStore {

    private val mutex = Mutex()

    private val _consentGranted = MutableStateFlow(initialConsentGranted)
    override val consentGrantedFlow: Flow<Boolean> = _consentGranted.asStateFlow()

    private val _geminiApiKey = MutableStateFlow(initialGeminiApiKey?.trim()?.takeIf { it.isNotEmpty() })
    override val geminiApiKeyFlow: Flow<String?> = _geminiApiKey.asStateFlow()

    private val _what3wordsApiKey = MutableStateFlow(initialWhat3wordsApiKey?.trim()?.takeIf { it.isNotEmpty() })
    override val what3wordsApiKeyFlow: Flow<String?> = _what3wordsApiKey.asStateFlow()

    private val _showExactCoordinates = MutableStateFlow(initialShowExactCoordinates)
    override val showExactCoordinatesFlow: Flow<Boolean> = _showExactCoordinates.asStateFlow()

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

    override suspend fun setShowExactCoordinates(visible: Boolean) {
        _showExactCoordinates.value = visible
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

    override suspend fun clear() {
        mutex.withLock {
            _consentGranted.value = false
            _geminiApiKey.value = null
            _what3wordsApiKey.value = null
            _showExactCoordinates.value = true
            installId = null
            latches[QuotaChannel.GEMINI_SPATIAL] = QuotaWarningLatch(channel = QuotaChannel.GEMINI_SPATIAL)
            latches[QuotaChannel.WHAT3WORDS] = QuotaWarningLatch(channel = QuotaChannel.WHAT3WORDS)
        }
    }
}
