package maya.ui.emergency

import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.NearbyEmergencyServices

/**
 * Immutable UDF state for the Nearby Emergency Services (Police & A&E) dialog.
 */
data class EmergencyServicesUiState(
    val isDialogVisible: Boolean = false,
    val isLoading: Boolean = false,
    val services: NearbyEmergencyServices? = null,
    val selectedPlace: EmergencyServicePlace? = null,
    val errorMessage: String? = null
)
