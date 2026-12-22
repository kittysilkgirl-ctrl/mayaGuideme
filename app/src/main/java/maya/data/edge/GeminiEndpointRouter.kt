package maya.data.edge

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Selects the upstream HTTPS target for spatial location resolution, treating the personal
 * Gemini API key as an opaque trimmed string regardless of prefix (`AQ.`, `AIza`, etc.).
 *
 * Routing precedence:
 * 1. Explicit `maya-spatial-edge` base URL -> `POST <baseUrl>/v1/resolve-location`.
 * 2. Non-blank trimmed Gemini API key -> Google AI Studio `generativelanguage.googleapis.com` (`v1beta`).
 * 3. Neither configured -> [EndpointTarget.Unconfigured].
 */
object GeminiEndpointRouter {

    const val AI_STUDIO_HOST = "generativelanguage.googleapis.com"
    const val AI_STUDIO_GENERATE_CONTENT_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"

    private const val EDGE_RESOLVE_PATH = "/v1/resolve-location"

    /**
     * Resolves the [EndpointTarget] for the given optional [edgeServiceBaseUrl] and [geminiApiKey].
     * Treats [geminiApiKey] strictly as an opaque trimmed string and never auto-routes `AQ.` keys
     * to Vertex AI (`aiplatform.googleapis.com`).
     *
     * Verified by:
     * - HttpSpatialEdgeClientTest.`routes AQ auth key as opaque trimmed string to AI Studio`
     * - HttpSpatialEdgeClientTest.`routes AIza key to Google AI Studio generateContent with x-goog-api-key header`
     * - HttpSpatialEdgeClientTest.`routes arbitrary opaque Gemini key to Google AI Studio without prefix checks`
     * - HttpSpatialEdgeClientTest.`routes to maya-spatial-edge proxy when explicit base URL is configured`
     * - HttpSpatialEdgeClientTest.`returns EdgeEndpointNotConfigured or ConsentRequired without making HTTP calls`
     */
    fun route(
        edgeServiceBaseUrl: String?,
        geminiApiKey: String?
    ): EndpointTarget {
        val trimmedBaseUrl = edgeServiceBaseUrl?.trim()?.trimEnd('/').orEmpty()
        val trimmedKey = geminiApiKey?.trim().orEmpty()

        return when {
            trimmedBaseUrl.isNotEmpty() -> {
                val fullUrl = "$trimmedBaseUrl$EDGE_RESOLVE_PATH"
                val parsedHost = fullUrl.toHttpUrlOrNull()?.host ?: trimmedBaseUrl
                EndpointTarget.SpatialEdgeProxy(url = fullUrl, host = parsedHost)
            }
            trimmedKey.isEmpty() -> EndpointTarget.Unconfigured
            else -> EndpointTarget.GoogleAiStudio(
                url = AI_STUDIO_GENERATE_CONTENT_URL,
                host = AI_STUDIO_HOST,
                apiKey = trimmedKey
            )
        }
    }
}

/**
 * Resolved target endpoint and authentication mode for [HttpSpatialEdgeClient].
 */
sealed interface EndpointTarget {
    data class SpatialEdgeProxy(val url: String, val host: String) : EndpointTarget
    data class GoogleAiStudio(val url: String, val host: String, val apiKey: String) : EndpointTarget
    data object Unconfigured : EndpointTarget
}
