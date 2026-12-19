package maya.domain.reconcile

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Horizontal accuracy classification tiers governing honest `what3words` presentation
 * (`rc4-gold-honesty-and-opsec-hardening` Scenario 2).
 */
enum class What3WordsPrecisionTier {
    EXACT,
    APPROX_AREA_CENTRE,
    WITHHELD_WIDE_ACCURACY
}

/**
 * Pure presentation decision produced by [What3WordsPrecisionPolicy] so a single `3m x 3m`
 * `what3words` square is never presented as exact when horizontal GPS accuracy is wide.
 */
sealed interface What3WordsDisplayDecision {
    val displayText: String?

    data object None : What3WordsDisplayDecision {
        override val displayText: String? = null
    }

    data class Exact(
        val words: String,
        val roundedAccuracyMeters: Int
    ) : What3WordsDisplayDecision {
        override val displayText: String = words
    }

    data class ApproxAreaCentre(
        val words: String,
        val roundedAccuracyMeters: Int
    ) : What3WordsDisplayDecision {
        override val displayText: String =
            "Approx. area centre (±$roundedAccuracyMeters m): $words"
    }

    data class WithheldWideAccuracy(
        val roundedAccuracyMeters: Int
    ) : What3WordsDisplayDecision {
        override val displayText: String =
            "3-word address withheld — GPS accuracy too wide (±$roundedAccuracyMeters m)"
    }
}

/**
 * Pure-Kotlin accuracy threshold policy for `what3words` 3-word addresses:
 * - `accuracyMeters <= 10.0f`: [What3WordsDisplayDecision.Exact] (`///word.word.word`)
 * - `10.0f < accuracyMeters <= 25.0f`: [What3WordsDisplayDecision.ApproxAreaCentre]
 * - `accuracyMeters > 25.0f`: [What3WordsDisplayDecision.WithheldWideAccuracy] (3-word string withheld)
 */
object What3WordsPrecisionPolicy {

    const val EXACT_ACCURACY_MAX_METERS = 10.0f
    const val APPROX_ACCURACY_MAX_METERS = 25.0f

    /**
     * Classifies [accuracyMeters] into a [What3WordsPrecisionTier].
     */
    fun classifyTier(accuracyMeters: Float): What3WordsPrecisionTier = when {
        accuracyMeters <= EXACT_ACCURACY_MAX_METERS -> What3WordsPrecisionTier.EXACT
        accuracyMeters <= APPROX_ACCURACY_MAX_METERS -> What3WordsPrecisionTier.APPROX_AREA_CENTRE
        else -> What3WordsPrecisionTier.WITHHELD_WIDE_ACCURACY
    }

    /**
     * Evaluates [rawWords] against [accuracyMeters] when location text is revealed.
     *
     * When `accuracyMeters > 25.0f`, any candidate 3-word square is completely withheld and
     * replaced by [What3WordsDisplayDecision.WithheldWideAccuracy] whenever a 3-word address
     * was present or attempted ([reportWithheldWhenWordsAbsent] = `true`).
     */
    fun evaluate(
        rawWords: String?,
        accuracyMeters: Float?,
        reportWithheldWhenWordsAbsent: Boolean = false
    ): What3WordsDisplayDecision {
        val cleanedWords = rawWords?.trim()?.takeIf { it.isNotEmpty() }
        val validAcc = accuracyMeters?.takeIf { it.isFinite() && it >= 0.0f }
            ?: return if (cleanedWords != null) {
                What3WordsDisplayDecision.Exact(words = cleanedWords, roundedAccuracyMeters = 0)
            } else {
                What3WordsDisplayDecision.None
            }

        val roundedMeters = validAcc.roundToInt()
        return when (classifyTier(validAcc)) {
            What3WordsPrecisionTier.EXACT ->
                if (cleanedWords != null) {
                    What3WordsDisplayDecision.Exact(cleanedWords, roundedMeters)
                } else {
                    What3WordsDisplayDecision.None
                }

            What3WordsPrecisionTier.APPROX_AREA_CENTRE ->
                if (cleanedWords != null) {
                    What3WordsDisplayDecision.ApproxAreaCentre(cleanedWords, roundedMeters)
                } else {
                    What3WordsDisplayDecision.None
                }

            What3WordsPrecisionTier.WITHHELD_WIDE_ACCURACY ->
                if (cleanedWords != null || reportWithheldWhenWordsAbsent) {
                    What3WordsDisplayDecision.WithheldWideAccuracy(roundedMeters)
                } else {
                    What3WordsDisplayDecision.None
                }
        }
    }
}

/**
 * Immutable anchor of the most recently accepted `what3words` square (`accuracyMeters <= 25.0f`)
 * used by [What3WordsHysteresisPolicy] to suppress ordinary GPS drift churn.
 */
data class AcceptedWhat3WordsAnchor(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val words: String
)

/**
 * Candidate fix input for [What3WordsHysteresisPolicy.evaluate] keeping parameter arity compact.
 */
data class What3WordsFixCandidate(
    val latitude: Double,
    val longitude: Double,
    val accuracyMeters: Float,
    val candidateWords: String?,
    val isExplicitUserCapture: Boolean
)

/**
 * Pure-Kotlin drift hysteresis evaluation result pairing the effective 3-word candidate with the
 * updated [AcceptedWhat3WordsAnchor].
 */
data class What3WordsHysteresisOutcome(
    val effectiveWords: String?,
    val updatedAnchor: AcceptedWhat3WordsAnchor?
)

/**
 * Prevents `what3words` square churn on ordinary passive GPS drift smaller than
 * `max(8.0f, accuracyMeters * 0.5f)` unless the user explicitly triggers a fresh
 * `Find Me` or `Take Picture` capture (`rc4-gold-honesty-and-opsec-hardening` Scenario 2).
 */
object What3WordsHysteresisPolicy {

    const val MIN_DRIFT_METERS = 8.0f
    const val ACCURACY_DRIFT_FACTOR = 0.5f
    private const val EARTH_RADIUS_METERS = 6_371_000.0
    private const val HALF_DIVISOR = 2.0

    /**
     * Returns the minimum horizontal movement in metres required for a passive GPS update
     * to replace a previously accepted `what3words` square: `max(8m, accuracyMeters * 0.5f)`.
     */
    fun requiredDriftMeters(accuracyMeters: Float): Float {
        val clamped = if (accuracyMeters.isFinite() && accuracyMeters > 0f) accuracyMeters else 0f
        return max(MIN_DRIFT_METERS, clamped * ACCURACY_DRIFT_FACTOR)
    }

    /**
     * Resolves the effective `what3words` string and next [AcceptedWhat3WordsAnchor] given
     * [previousAnchor] and incoming [candidate].
     */
    fun evaluate(
        previousAnchor: AcceptedWhat3WordsAnchor?,
        candidate: What3WordsFixCandidate
    ): What3WordsHysteresisOutcome {
        val cleaned = candidate.candidateWords?.trim()?.takeIf { it.isNotEmpty() }
        val isWideAccuracy = !candidate.accuracyMeters.isFinite() ||
            candidate.accuracyMeters > What3WordsPrecisionPolicy.APPROX_ACCURACY_MAX_METERS

        return when {
            isWideAccuracy -> What3WordsHysteresisOutcome(
                effectiveWords = cleaned,
                updatedAnchor = if (candidate.isExplicitUserCapture) null else previousAnchor
            )
            cleaned == null && candidate.isExplicitUserCapture ->
                What3WordsHysteresisOutcome(effectiveWords = null, updatedAnchor = null)
            cleaned == null ->
                What3WordsHysteresisOutcome(
                    effectiveWords = previousAnchor?.words,
                    updatedAnchor = previousAnchor
                )
            candidate.isExplicitUserCapture || previousAnchor == null ->
                acceptFreshAnchor(candidate, cleaned)
            else -> evaluatePassiveDrift(previousAnchor, candidate, cleaned)
        }
    }

    private fun acceptFreshAnchor(
        candidate: What3WordsFixCandidate,
        cleanedWords: String
    ): What3WordsHysteresisOutcome {
        val anchor = AcceptedWhat3WordsAnchor(
            latitude = candidate.latitude,
            longitude = candidate.longitude,
            accuracyMeters = candidate.accuracyMeters,
            words = cleanedWords
        )
        return What3WordsHysteresisOutcome(effectiveWords = cleanedWords, updatedAnchor = anchor)
    }

    private fun evaluatePassiveDrift(
        previousAnchor: AcceptedWhat3WordsAnchor,
        candidate: What3WordsFixCandidate,
        cleanedWords: String
    ): What3WordsHysteresisOutcome {
        val movedMeters = haversineMeters(
            lat1 = previousAnchor.latitude,
            lon1 = previousAnchor.longitude,
            lat2 = candidate.latitude,
            lon2 = candidate.longitude
        )
        return if (movedMeters < requiredDriftMeters(candidate.accuracyMeters).toDouble()) {
            What3WordsHysteresisOutcome(
                effectiveWords = previousAnchor.words,
                updatedAnchor = previousAnchor
            )
        } else {
            acceptFreshAnchor(candidate, cleanedWords)
        }
    }

    internal fun haversineMeters(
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
}
