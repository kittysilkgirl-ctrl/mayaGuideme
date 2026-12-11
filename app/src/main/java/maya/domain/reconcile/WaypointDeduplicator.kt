package maya.domain.reconcile

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure-Kotlin spatial and lexical deduplicator for [ComparableWaypoint] lists in Maya Guide Me.
 *
 * Retains the closest waypoint (ascending [ComparableWaypoint.distanceMeters]) and suppresses
 * redundant nearby OpenStreetMap nodes (`<= 25.0m`) without allowing short 2–5 character brand
 * prefixes (such as `"BP"`) to swallow distinct adjacent POIs (such as `"BP M&S Simply Food"`).
 */
object WaypointDeduplicator {

    private const val MAX_MERGE_DISTANCE_METERS = 25.0
    private const val MIN_PREFIX_STEM_LENGTH = 6
    private const val MIN_TOKEN_COUNT = 2
    private const val MIN_TOKEN_LENGTH = 2
    private const val MIN_TOKEN_OVERLAP_RATIO = 0.6
    private const val EARTH_RADIUS_METERS = 6_371_000.0
    private const val HALF_DIVISOR = 2.0

    private val NON_ALPHANUMERIC_REGEX = Regex("[^a-z0-9]+")
    private val STOP_WORDS = setOf("and", "the", "of", "at")

    /**
     * Deduplicates [waypoints] in ascending distance order using spatial proximity (`<= 25m`)
     * paired with exact-stem, long-prefix (`>= 6` chars), or multi-token (`>= 0.6`) similarity.
     *
     * Verified by:
     * - WaypointDeduplicatorTest.`merges Peartree Park and Ride and Pear Tree P+R within 25m`
     * - WaypointDeduplicatorTest.`short brand BP does not swallow BP M&S Simply Food while identical BPs merge`
     * - WaypointDeduplicatorTest.`Welcome Break and Welcome Break Forecourt merge under 25m and stay separate at 42m`
     */
    fun deduplicate(waypoints: List<ComparableWaypoint>): List<ComparableWaypoint> {
        if (waypoints.size <= 1) return waypoints
        val sorted = waypoints.sortedBy { it.distanceMeters }
        val retained = mutableListOf<IndexedSignature>()

        for (candidate in sorted) {
            val candidateSig = normalizeName(candidate.name)
            val isDuplicate = retained.any { existing ->
                shouldSuppressCandidate(existing, candidate, candidateSig)
            }
            if (!isDuplicate) {
                retained += IndexedSignature(waypoint = candidate, signature = candidateSig)
            }
        }
        return retained.map { it.waypoint }
    }

    private fun shouldSuppressCandidate(
        existing: IndexedSignature,
        candidate: ComparableWaypoint,
        candidateSig: LexicalSignature
    ): Boolean {
        val distanceMeters = haversineMeters(
            lat1 = existing.waypoint.latitude,
            lon1 = existing.waypoint.longitude,
            lat2 = candidate.latitude,
            lon2 = candidate.longitude
        )
        return distanceMeters <= MAX_MERGE_DISTANCE_METERS &&
            isLexicalMatch(existing.signature, candidateSig)
    }

    private fun isLexicalMatch(a: LexicalSignature, b: LexicalSignature): Boolean =
        isExactStemMatch(a.collapsedStem, b.collapsedStem) ||
            isLongPrefixMatch(a.collapsedStem, b.collapsedStem) ||
            hasTokenOverlap(a.tokens, b.tokens)

    private fun isExactStemMatch(stemA: String, stemB: String): Boolean =
        stemA.isNotEmpty() && stemA == stemB

    private fun isLongPrefixMatch(stemA: String, stemB: String): Boolean {
        val minLen = minOf(stemA.length, stemB.length)
        return minLen >= MIN_PREFIX_STEM_LENGTH &&
            (stemA.startsWith(stemB) || stemB.startsWith(stemA))
    }

    private fun hasTokenOverlap(tokensA: Set<String>, tokensB: Set<String>): Boolean {
        val minCount = minOf(tokensA.size, tokensB.size)
        if (minCount < MIN_TOKEN_COUNT) return false
        val shared = tokensA.intersect(tokensB).size.toDouble()
        return (shared / minCount.toDouble()) >= MIN_TOKEN_OVERLAP_RATIO
    }

    private fun normalizeName(rawName: String): LexicalSignature {
        val expanded = rawName
            .lowercase()
            .replace("p+r", " park and ride ")
            .replace("p&r", " park and ride ")
        val rawWords = expanded
            .split(NON_ALPHANUMERIC_REGEX)
            .filter { it.isNotEmpty() }
        val filteredWords = rawWords.filter { word ->
            word.length >= MIN_TOKEN_LENGTH && word !in STOP_WORDS
        }
        val stemWords = filteredWords.ifEmpty { rawWords }
        return LexicalSignature(
            collapsedStem = stemWords.joinToString(separator = ""),
            tokens = filteredWords.toSet()
        )
    }

    private fun haversineMeters(
        lat1: Double,
        lon1: Double,
        lat2: Double,
        lon2: Double
    ): Double {
        val phi1 = Math.toRadians(lat1)
        val phi2 = Math.toRadians(lat2)
        val dPhi = Math.toRadians(lat2 - lat1)
        val dLambda = Math.toRadians(lon2 - lon1)
        val sinPhi = sin(dPhi / HALF_DIVISOR)
        val sinLambda = sin(dLambda / HALF_DIVISOR)
        val a = (sinPhi * sinPhi + cos(phi1) * cos(phi2) * sinLambda * sinLambda).coerceIn(0.0, 1.0)
        return HALF_DIVISOR * EARTH_RADIUS_METERS * atan2(sqrt(a), sqrt(1.0 - a))
    }

    private data class LexicalSignature(
        val collapsedStem: String,
        val tokens: Set<String>
    )

    private data class IndexedSignature(
        val waypoint: ComparableWaypoint,
        val signature: LexicalSignature
    )
}
