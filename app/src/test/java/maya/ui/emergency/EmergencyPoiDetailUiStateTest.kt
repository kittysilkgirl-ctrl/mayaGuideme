package maya.ui.emergency

import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.PoiFieldState
import maya.domain.emergency.deriveLookupProgressText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1:1 BDD unit tests for [EmergencyPoiDetailUiState] and [deriveLookupProgressText] covering
 * `emergency-poi-detail-sheet-resolution-and-101-fallback.yaml` Scenario 1 (all 4 progress
 * banner combinations).
 */
class EmergencyPoiDetailUiStateTest {

    private val policePoi = EmergencyServicePlace(
        id = "way/1001",
        type = EmergencyServiceType.POLICE,
        name = "Thames Valley Police Headquarters South",
        latitude = 51.81346,
        longitude = -1.27819,
        distanceMeters = 2_100.0
    )

    @Test
    fun `Scenario 1 - both fields loading shows combined address and phone progress copy`() {
        val state = EmergencyPoiDetailUiState(
            poi = policePoi,
            addressState = PoiFieldState.Loading,
            phoneState = PoiFieldState.Loading
        )

        assertTrue(state.isStillLoading)
        assertEquals(
            "Looking up address & non-emergency phone...",
            state.lookupProgressText
        )
    }

    @Test
    fun `Scenario 1 - address resolved while phone loading immediately drops address from subtitle`() {
        val state = EmergencyPoiDetailUiState(
            poi = policePoi,
            addressState = PoiFieldState.Resolved("Oxford Road, OX5 2NX"),
            phoneState = PoiFieldState.Loading
        )

        assertTrue(state.isStillLoading)
        assertEquals("Looking up non-emergency phone...", state.lookupProgressText)
        assertFalse(state.lookupProgressText.orEmpty().contains("address", ignoreCase = true))
    }

    @Test
    fun `Scenario 1 - phone resolved while address loading shows street address lookup copy only`() {
        val state = EmergencyPoiDetailUiState(
            poi = policePoi,
            addressState = PoiFieldState.Loading,
            phoneState = PoiFieldState.Resolved(
                value = "101",
                label = "Police non-emergency (station number not listed)",
                dialUri = "tel:101",
                ctaLabel = "Dial 101"
            )
        )

        assertTrue(state.isStillLoading)
        assertEquals("Looking up street address...", state.lookupProgressText)
    }

    @Test
    fun `Scenario 1 - all terminal combinations clear progress subtitle and spinner completely`() {
        val resolvedAddress = PoiFieldState.Resolved("Oxford Road, OX5 2NX")
        val unavailableAddress = PoiFieldState.Unavailable("Street address unavailable")
        val resolvedPhone = PoiFieldState.Resolved(
            value = "101",
            label = "Police non-emergency (station number not listed)",
            dialUri = "tel:101",
            ctaLabel = "Dial 101"
        )
        val unavailablePhone = PoiFieldState.Unavailable("Direct non-emergency number not listed")

        assertNull(deriveLookupProgressText(resolvedAddress, resolvedPhone))
        assertNull(deriveLookupProgressText(resolvedAddress, unavailablePhone))
        assertNull(deriveLookupProgressText(unavailableAddress, resolvedPhone))
        assertNull(deriveLookupProgressText(unavailableAddress, unavailablePhone))

        val terminalUiState = EmergencyPoiDetailUiState(
            poi = policePoi,
            addressState = resolvedAddress,
            phoneState = resolvedPhone
        )
        assertFalse(terminalUiState.isStillLoading)
        assertNull(terminalUiState.lookupProgressText)
    }
}
