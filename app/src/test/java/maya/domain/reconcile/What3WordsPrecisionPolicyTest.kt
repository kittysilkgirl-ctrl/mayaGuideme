package maya.domain.reconcile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Deterministic unit tests for [What3WordsPrecisionPolicy] and [What3WordsHysteresisPolicy]
 * mapped 1:1 to `okf/.okf/requirements/rc4-gold-honesty-and-opsec-hardening.yaml` Scenario 2.
 */
class What3WordsPrecisionPolicyTest {

    @Test
    fun `evaluate enforces exact 10m 25m and wide accuracy boundaries`() {
        val sampleWords = "///filled.count.soap"

        // <= 10.0m -> exact 3-word address
        val at10 = What3WordsPrecisionPolicy.evaluate(rawWords = sampleWords, accuracyMeters = 10.0f)
        assertTrue(at10 is What3WordsDisplayDecision.Exact)
        assertEquals("///filled.count.soap", at10.displayText)

        // 10.1m -> calm approx area centre label
        val at10Point1 = What3WordsPrecisionPolicy.evaluate(rawWords = sampleWords, accuracyMeters = 10.1f)
        assertTrue(at10Point1 is What3WordsDisplayDecision.ApproxAreaCentre)
        assertEquals("Approx. area centre (±10 m): ///filled.count.soap", at10Point1.displayText)

        // 25.0m -> calm approx area centre label (inclusive upper bound)
        val at25 = What3WordsPrecisionPolicy.evaluate(rawWords = sampleWords, accuracyMeters = 25.0f)
        assertTrue(at25 is What3WordsDisplayDecision.ApproxAreaCentre)
        assertEquals("Approx. area centre (±25 m): ///filled.count.soap", at25.displayText)

        // 25.1m -> 3-word address withheld completely
        val at25Point1 = What3WordsPrecisionPolicy.evaluate(rawWords = sampleWords, accuracyMeters = 25.1f)
        assertTrue(at25Point1 is What3WordsDisplayDecision.WithheldWideAccuracy)
        assertEquals("3-word address withheld — GPS accuracy too wide (±25 m)", at25Point1.displayText)
        assertFalse(at25Point1.displayText.orEmpty().contains("filled.count.soap"))

        // 30.0m -> 3-word address withheld completely (indoor wide-accuracy case)
        val at30 = What3WordsPrecisionPolicy.evaluate(rawWords = sampleWords, accuracyMeters = 30.0f)
        assertTrue(at30 is What3WordsDisplayDecision.WithheldWideAccuracy)
        assertEquals("3-word address withheld — GPS accuracy too wide (±30 m)", at30.displayText)
        assertFalse(at30.displayText.orEmpty().contains("///"))
    }

    @Test
    fun `requiredDriftMeters uses max of 8m and half of horizontal accuracy`() {
        assertEquals(8.0f, What3WordsHysteresisPolicy.requiredDriftMeters(4.0f), 1e-4f)
        assertEquals(8.0f, What3WordsHysteresisPolicy.requiredDriftMeters(16.0f), 1e-4f)
        assertEquals(11.0f, What3WordsHysteresisPolicy.requiredDriftMeters(22.0f), 1e-4f)
    }

    @Test
    fun `hysteresis suppresses passive GPS jitter below threshold and accepts explicit refresh`() {
        val originLat = 51.752000
        val originLon = -1.257700

        // Initial explicit Find Me capture anchors ///filled.count.soap at ±20m (threshold = max(8, 10) = 10m)
        val initial = What3WordsHysteresisPolicy.evaluate(
            previousAnchor = null,
            candidate = What3WordsFixCandidate(
                latitude = originLat,
                longitude = originLon,
                accuracyMeters = 20.0f,
                candidateWords = "///filled.count.soap",
                isExplicitUserCapture = true
            )
        )
        assertEquals("///filled.count.soap", initial.effectiveWords)
        val anchor1 = requireNotNull(initial.updatedAnchor)

        // Passive GPS drift of ~4.5m north (+0.000040 deg lat) < 10m threshold -> does NOT churn w3w square
        val jittered = What3WordsHysteresisPolicy.evaluate(
            previousAnchor = anchor1,
            candidate = What3WordsFixCandidate(
                latitude = originLat + 0.000040,
                longitude = originLon,
                accuracyMeters = 20.0f,
                candidateWords = "///churned.nearby.square",
                isExplicitUserCapture = false
            )
        )
        assertEquals("///filled.count.soap", jittered.effectiveWords)
        assertEquals(anchor1, jittered.updatedAnchor)

        // Explicit user Find Me / Take Picture at that same ~4.5m offset -> accepts fresh square immediately
        val explicitRefresh = What3WordsHysteresisPolicy.evaluate(
            previousAnchor = anchor1,
            candidate = What3WordsFixCandidate(
                latitude = originLat + 0.000040,
                longitude = originLon,
                accuracyMeters = 6.0f,
                candidateWords = "///fresh.explicit.capture",
                isExplicitUserCapture = true
            )
        )
        assertEquals("///fresh.explicit.capture", explicitRefresh.effectiveWords)
    }

    @Test
    fun `hysteresis advances anchor on large passive movement and clears on wide explicit capture`() {
        val originLat = 51.752000
        val originLon = -1.257700
        val anchor1 = AcceptedWhat3WordsAnchor(originLat, originLon, 20.0f, "///filled.count.soap")

        // Passive GPS movement of ~18m north (+0.000162 deg lat) >= 10m threshold -> advances anchor cleanly
        val walked = What3WordsHysteresisPolicy.evaluate(
            previousAnchor = anchor1,
            candidate = What3WordsFixCandidate(
                latitude = originLat + 0.000162,
                longitude = originLon,
                accuracyMeters = 20.0f,
                candidateWords = "///walked.further.north",
                isExplicitUserCapture = false
            )
        )
        assertEquals("///walked.further.north", walked.effectiveWords)
        assertEquals("///walked.further.north", walked.updatedAnchor?.words)

        // Explicit capture with wide accuracy (> 25m) clears the prior accepted anchor
        val wideExplicit = What3WordsHysteresisPolicy.evaluate(
            previousAnchor = walked.updatedAnchor,
            candidate = What3WordsFixCandidate(
                latitude = originLat,
                longitude = originLon,
                accuracyMeters = 28.0f,
                candidateWords = "///wide.indoor.square",
                isExplicitUserCapture = true
            )
        )
        assertNull(wideExplicit.updatedAnchor)
    }
}
