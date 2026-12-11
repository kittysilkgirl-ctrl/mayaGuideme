package maya.domain.emergency

import kotlinx.coroutines.flow.Flow
import maya.domain.model.GuidanceResult

/**
 * Drop 2 domain model for a configured trusted emergency contact.
 * Defined as a clean architectural boundary only; Drop 2 UI and dispatch are out of Drop 1 scope.
 */
data class EmergencyContact(
    val displayName: String,
    val phoneNumber: String,
    val emailAddress: String? = null
)

/**
 * Drop 2 domain boundary for persisting emergency contact settings in DataStore + Tink.
 */
interface EmergencyContactStore {
    val emergencyContactFlow: Flow<EmergencyContact?>
    suspend fun saveEmergencyContact(contact: EmergencyContact)
    suspend fun clearEmergencyContact()
}

/**
 * Drop 2 domain boundary for consent-gated Panic / Send-a-Friend alert dispatch.
 */
interface PanicAlertDispatcher {
    suspend fun dispatchPanicAlert(consentGranted: Boolean): GuidanceResult<Unit>
}
