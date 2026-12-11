package maya.core.storage

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flowOf

/**
 * Contract for securely persisting user consent, optional Bring-Your-Own-Key (BYOK)
 * credentials, and optional runtime overrides for the hosted `maya-spatial-edge` endpoint.
 *
 * Exposes observable reactive streams via [Flow] and suspending update functions to allow
 * asynchronous persistence (DataStore + Tink AEAD) without blocking the main/UI thread.
 */
interface SecurePreferencesStore {

    val consentGrantedFlow: Flow<Boolean>

    val geminiApiKeyFlow: Flow<String?>

    val what3wordsApiKeyFlow: Flow<String?>

    /**
     * Emits an optional user-overridden `maya-spatial-edge` base URL, or null to use `BuildConfig`.
     */
    val edgeBaseUrlFlow: Flow<String?>
        get() = flowOf(null)

    /**
     * Emits an optional user-overridden `maya-spatial-edge` Bearer API key, or null to use `BuildConfig`.
     */
    val edgeApiKeyFlow: Flow<String?>
        get() = flowOf(null)

    suspend fun setConsentGranted(granted: Boolean)

    suspend fun setGeminiApiKey(apiKey: String?)

    suspend fun setWhat3wordsApiKey(apiKey: String?)

    suspend fun setEdgeBaseUrl(baseUrl: String?) = Unit

    suspend fun setEdgeApiKey(apiKey: String?) = Unit

    suspend fun clear()
}

/**
 * Pure in-memory implementation of [SecurePreferencesStore] used in unit tests and Compose previews.
 */
class InMemorySecurePreferencesStore(
    initialConsentGranted: Boolean = false,
    initialGeminiApiKey: String? = null,
    initialWhat3wordsApiKey: String? = null,
    initialEdgeBaseUrl: String? = null,
    initialEdgeApiKey: String? = null
) : SecurePreferencesStore {

    private val _consentGranted = MutableStateFlow(initialConsentGranted)
    override val consentGrantedFlow: Flow<Boolean> = _consentGranted.asStateFlow()

    private val _geminiApiKey = MutableStateFlow(initialGeminiApiKey)
    override val geminiApiKeyFlow: Flow<String?> = _geminiApiKey.asStateFlow()

    private val _what3wordsApiKey = MutableStateFlow(initialWhat3wordsApiKey)
    override val what3wordsApiKeyFlow: Flow<String?> = _what3wordsApiKey.asStateFlow()

    private val _edgeBaseUrl = MutableStateFlow(initialEdgeBaseUrl)
    override val edgeBaseUrlFlow: Flow<String?> = _edgeBaseUrl.asStateFlow()

    private val _edgeApiKey = MutableStateFlow(initialEdgeApiKey)
    override val edgeApiKeyFlow: Flow<String?> = _edgeApiKey.asStateFlow()

    override suspend fun setConsentGranted(granted: Boolean) {
        _consentGranted.value = granted
    }

    override suspend fun setGeminiApiKey(apiKey: String?) {
        _geminiApiKey.value = apiKey?.takeIf { it.isNotBlank() }
    }

    override suspend fun setWhat3wordsApiKey(apiKey: String?) {
        _what3wordsApiKey.value = apiKey?.takeIf { it.isNotBlank() }
    }

    override suspend fun setEdgeBaseUrl(baseUrl: String?) {
        _edgeBaseUrl.value = baseUrl?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun setEdgeApiKey(apiKey: String?) {
        _edgeApiKey.value = apiKey?.trim()?.takeIf { it.isNotEmpty() }
    }

    override suspend fun clear() {
        _consentGranted.value = false
        _geminiApiKey.value = null
        _what3wordsApiKey.value = null
        _edgeBaseUrl.value = null
        _edgeApiKey.value = null
    }
}
