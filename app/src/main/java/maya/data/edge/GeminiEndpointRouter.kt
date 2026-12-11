package maya.data.edge

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * Selects the upstream HTTPS target for spatial location resolution without rejecting Enterprise keys.
 *
 * Routing precedence:
 * 1. Explicit `maya-spatial-edge` base URL -> `POST <baseUrl>/v1/resolve-location`.
 * 2. `AIza*` Google AI Studio key -> `generativelanguage.googleapis.com` (`v1beta`).
 * 3. `AQ.*` or any other non-`AIza` Enterprise / Vertex AI authentication key ->
 *    `aiplatform.googleapis.com` (`v1/publishers/google/models/gemini-2.5-flash:generateContent`).
 * 4. Neither configured -> [EndpointTarget.Unconfigured].
 */
object GeminiEndpointRouter {

    const val VERTEX_AI_HOST = "aiplatform.googleapis.com"
    const val VERTEX_AI_GENERATE_CONTENT_URL =
        "https://aiplatform.googleapis.com/v1/publishers/google/models/gemini-2.5-flash:generateContent"

    const val AI_STUDIO_HOST = "generativelanguage.googleapis.com"
    const val AI_STUDIO_GENERATE_CONTENT_URL =
        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash:generateContent"

    private const val AI_STUDIO_KEY_PREFIX = "AIza"
    private const val EDGE_RESOLVE_PATH = "/v1/resolve-location"

    /**
     * Resolves the [EndpointTarget] for the given optional [edgeServiceBaseUrl] and [geminiApiKey].
     * Never validates against an `AIza`-only allowlist so `AQ.` Vertex AI keys work natively.
     *
     * Verified by:
     * - HttpSpatialEdgeClientTest.`routes AQ enterprise key to Vertex AI Express with x-goog-api-key header`
     * - HttpSpatialEdgeClientTest.`routes AIza key to Google AI Studio generateContent with x-goog-api-key header`
     * - HttpSpatialEdgeClientTest.`does not reject custom non-AIza enterprise keys and routes to Vertex AI surface`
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
            trimmedKey.startsWith(AI_STUDIO_KEY_PREFIX) -> EndpointTarget.GoogleAiStudio(
                url = AI_STUDIO_GENERATE_CONTENT_URL,
                host = AI_STUDIO_HOST,
                apiKey = trimmedKey
            )
            else -> EndpointTarget.VertexAiExpress(
                url = VERTEX_AI_GENERATE_CONTENT_URL,
                host = VERTEX_AI_HOST,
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
    data class VertexAiExpress(val url: String, val host: String, val apiKey: String) : EndpointTarget
    data class GoogleAiStudio(val url: String, val host: String, val apiKey: String) : EndpointTarget
    data object Unconfigured : EndpointTarget
}
