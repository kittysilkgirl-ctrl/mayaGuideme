package maya.domain.location

/**
 * Pure-Kotlin domain port for optional BYOK `what3words` 3-word address enrichment in Maya Guide Me.
 */
fun interface What3WordsResolver {
    suspend fun resolveThreeWords(
        latitude: Double,
        longitude: Double,
        apiKey: String
    ): String?
}

/**
 * Default no-op [What3WordsResolver] returning `null` when no resolver is wired.
 */
object NoOpWhat3WordsResolver : What3WordsResolver {
    override suspend fun resolveThreeWords(
        latitude: Double,
        longitude: Double,
        apiKey: String
    ): String? = null
}
