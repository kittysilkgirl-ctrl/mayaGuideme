package maya.domain.usecase

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.withTimeoutOrNull
import maya.domain.emergency.EmergencyPoiContactDetails
import maya.domain.emergency.EmergencyPoiPhoneSanitizer
import maya.domain.emergency.EmergencyPoiSecondaryLookupPort
import maya.domain.emergency.EmergencyPoiSecondaryLookupResult
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.PoiFieldState
import maya.domain.emergency.UkJurisdictionChecker

/**
 * Pure-Kotlin use case resolving independent [PoiFieldState] values for a selected Police Station
 * or A&E POI (`DEC-014` / Spec `DEC-008`):
 * - Evaluates pre-cached address and OSM phone tags immediately (`contact:phone -> phone ->
 *   phone:GB -> telephone`), rejecting `999`/`112`/`911` from the non-emergency slot.
 * - Emits partial completions immediately as each field finishes so the top progress header never
 *   falsely claims an already-resolved field is still loading.
 * - Enforces a strict `2,500 ms` timeout ceiling so slow/offline lookups settle deterministically
 *   with zero stuck spinners: UK Police -> `101` (`Dial 101`), UK A&E -> `111` (`Dial 111`),
 *   non-UK -> honest `Direct non-emergency number not listed` with no Dial CTA.
 */
/**
 * Domain interactor contract for [ResolveEmergencyPoiDetailsUseCase], enabling Kotlin `by` decorators.
 */
interface ResolveEmergencyPoiDetailsInteractor {
    fun resolveAsFlow(
        poi: EmergencyServicePlace,
        osmTags: Map<String, String> = emptyMap()
    ): Flow<EmergencyPoiContactDetails>

    suspend fun resolve(
        poi: EmergencyServicePlace,
        osmTags: Map<String, String> = emptyMap()
    ): EmergencyPoiContactDetails
}

class ResolveEmergencyPoiDetailsUseCase(
    private val secondaryLookupPort: EmergencyPoiSecondaryLookupPort? = null,
    enrichmentTimeoutMs: Long = DEFAULT_ENRICHMENT_TIMEOUT_MS
) : ResolveEmergencyPoiDetailsInteractor {
    val effectiveTimeoutMs: Long = enrichmentTimeoutMs.coerceIn(1L, MAX_ENRICHMENT_TIMEOUT_MS)

    override fun resolveAsFlow(
        poi: EmergencyServicePlace,
        osmTags: Map<String, String>
    ): Flow<EmergencyPoiContactDetails> = channelFlow {
        val initialAddress = poi.address?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { PoiFieldState.Resolved(value = it) }
            ?: PoiFieldState.Loading
        val directPhone = EmergencyPoiPhoneSanitizer.extractDirectOsmPhone(
            osmTags = osmTags,
            fallbackPhone = poi.phoneNumber
        )
        val initialPhone = directPhone?.let(::buildDirectPhoneState) ?: PoiFieldState.Loading

        var current = EmergencyPoiContactDetails(
            poiId = poi.id,
            addressState = initialAddress,
            phoneState = initialPhone
        )
        send(current)

        if (!current.isStillLoading) return@channelFlow

        val port = secondaryLookupPort
        if (port == null) {
            send(finalizeTerminal(poi = poi, current = current))
            return@channelFlow
        }

        current = runBoundedSecondaryLookup(
            poi = poi,
            port = port,
            initial = current,
            onPartialUpdate = { updated -> send(updated) }
        )
        send(finalizeTerminal(poi = poi, current = current))
    }

    override suspend fun resolve(
        poi: EmergencyServicePlace,
        osmTags: Map<String, String>
    ): EmergencyPoiContactDetails = resolveAsFlow(poi = poi, osmTags = osmTags).last()

    private suspend fun runBoundedSecondaryLookup(
        poi: EmergencyServicePlace,
        port: EmergencyPoiSecondaryLookupPort,
        initial: EmergencyPoiContactDetails,
        onPartialUpdate: suspend (EmergencyPoiContactDetails) -> Unit
    ): EmergencyPoiContactDetails {
        var latest = initial
        withTimeoutOrNull(effectiveTimeoutMs) {
            latest = executeConcurrentLookups(
                poi = poi,
                port = port,
                initial = latest,
                onProgress = { updated ->
                    latest = updated
                    if (updated.isStillLoading) onPartialUpdate(updated)
                }
            )
        }
        return latest
    }

    private suspend fun executeConcurrentLookups(
        poi: EmergencyServicePlace,
        port: EmergencyPoiSecondaryLookupPort,
        initial: EmergencyPoiContactDetails,
        onProgress: suspend (EmergencyPoiContactDetails) -> Unit
    ): EmergencyPoiContactDetails = coroutineScope {
        val addressDeferred = if (initial.addressState is PoiFieldState.Loading) {
            async { safeLookupAddress(port, poi) }
        } else {
            null
        }
        val phoneDeferred = if (initial.phoneState is PoiFieldState.Loading) {
            async { safeLookupPhone(port, poi) }
        } else {
            null
        }

        var current = initial
        addressDeferred?.await()?.let { addressResult ->
            current = applyAddressLookup(current, addressResult)
            onProgress(current)
        }
        if (phoneDeferred != null && current.phoneState is PoiFieldState.Loading) {
            val sanitized = EmergencyPoiPhoneSanitizer.sanitizeDirectPhone(phoneDeferred.await())
            val nextPhone = sanitized?.let(::buildDirectPhoneState)
                ?: resolveFallbackPhoneState(poi, current.countryCode)
            current = current.copy(phoneState = nextPhone)
        }
        current
    }

    private fun applyAddressLookup(
        current: EmergencyPoiContactDetails,
        result: EmergencyPoiSecondaryLookupResult
    ): EmergencyPoiContactDetails {
        val nextAddress = result.address?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { PoiFieldState.Resolved(value = it) }
            ?: PoiFieldState.Unavailable(ADDRESS_UNAVAILABLE_TEXT)
        val secondaryPhone = if (current.phoneState is PoiFieldState.Loading) {
            EmergencyPoiPhoneSanitizer.sanitizeDirectPhone(result.phoneNumber)
                ?.let(::buildDirectPhoneState)
        } else {
            null
        }
        return current.copy(
            addressState = nextAddress,
            phoneState = secondaryPhone ?: current.phoneState,
            countryCode = result.countryCode ?: current.countryCode
        )
    }

    private fun finalizeTerminal(
        poi: EmergencyServicePlace,
        current: EmergencyPoiContactDetails
    ): EmergencyPoiContactDetails {
        val finalAddress = if (current.addressState is PoiFieldState.Loading) {
            PoiFieldState.Unavailable(ADDRESS_UNAVAILABLE_TEXT)
        } else {
            current.addressState
        }
        val finalPhone = if (current.phoneState is PoiFieldState.Loading) {
            resolveFallbackPhoneState(poi = poi, countryCode = current.countryCode)
        } else {
            current.phoneState
        }
        return current.copy(addressState = finalAddress, phoneState = finalPhone)
    }

    private fun buildDirectPhoneState(displayPhone: String): PoiFieldState.Resolved =
        PoiFieldState.Resolved(
            value = displayPhone,
            label = DIRECT_PHONE_LABEL,
            dialUri = EmergencyPoiPhoneSanitizer.formatDialUri(displayPhone),
            ctaLabel = "Dial $displayPhone"
        )

    private fun resolveFallbackPhoneState(
        poi: EmergencyServicePlace,
        countryCode: String?
    ): PoiFieldState {
        val isUk = UkJurisdictionChecker.isUnitedKingdom(
            latitude = poi.latitude,
            longitude = poi.longitude,
            resolvedCountryCode = countryCode
        )
        return when {
            !isUk -> PoiFieldState.Unavailable(PHONE_UNAVAILABLE_TEXT)
            poi.type == EmergencyServiceType.POLICE -> PoiFieldState.Resolved(
                value = UK_POLICE_FALLBACK_NUMBER,
                label = UK_POLICE_FALLBACK_LABEL,
                dialUri = EmergencyPoiPhoneSanitizer.formatDialUri(UK_POLICE_FALLBACK_NUMBER),
                ctaLabel = UK_POLICE_FALLBACK_CTA
            )
            else -> PoiFieldState.Resolved(
                value = UK_AE_FALLBACK_NUMBER,
                label = UK_AE_FALLBACK_LABEL,
                dialUri = EmergencyPoiPhoneSanitizer.formatDialUri(UK_AE_FALLBACK_NUMBER),
                ctaLabel = UK_AE_FALLBACK_CTA
            )
        }
    }

    private suspend fun safeLookupAddress(
        port: EmergencyPoiSecondaryLookupPort,
        poi: EmergencyServicePlace
    ): EmergencyPoiSecondaryLookupResult = try {
        port.lookupAddressAndCountry(poi)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        EmergencyPoiSecondaryLookupResult()
    }

    private suspend fun safeLookupPhone(
        port: EmergencyPoiSecondaryLookupPort,
        poi: EmergencyServicePlace
    ): String? = try {
        port.lookupPhone(poi)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    companion object {
        const val DEFAULT_ENRICHMENT_TIMEOUT_MS = 2_500L
        const val MAX_ENRICHMENT_TIMEOUT_MS = 2_500L

        const val ADDRESS_UNAVAILABLE_TEXT = "Street address unavailable"
        const val PHONE_UNAVAILABLE_TEXT = "Direct non-emergency number not listed"
        const val DIRECT_PHONE_LABEL = "Non-emergency phone"

        const val UK_POLICE_FALLBACK_LABEL = "Police non-emergency (station number not listed)"
        const val UK_POLICE_FALLBACK_NUMBER = "101"
        const val UK_POLICE_FALLBACK_CTA = "Dial 101"

        const val UK_AE_FALLBACK_LABEL = "NHS non-emergency (switchboard not listed)"
        const val UK_AE_FALLBACK_NUMBER = "111"
        const val UK_AE_FALLBACK_CTA = "Dial 111"
    }
}
