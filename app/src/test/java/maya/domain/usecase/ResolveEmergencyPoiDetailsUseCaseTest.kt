package maya.domain.usecase

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import maya.domain.emergency.EmergencyPoiSecondaryLookupPort
import maya.domain.emergency.EmergencyPoiSecondaryLookupResult
import maya.domain.emergency.EmergencyServicePlace
import maya.domain.emergency.EmergencyServiceType
import maya.domain.emergency.PoiFieldState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 1:1 BDD unit tests for [ResolveEmergencyPoiDetailsUseCase] covering
 * `emergency-poi-detail-sheet-resolution-and-101-fallback.yaml` Scenarios 2, 3, 4, 5, and 6.
 */
class ResolveEmergencyPoiDetailsUseCaseTest {

    // Thames Valley Police Headquarters South (from 24 Dec 2026 Pixel walkthrough evidence)
    private val ukPolicePoi = EmergencyServicePlace(
        id = "way/1001",
        type = EmergencyServiceType.POLICE,
        name = "Thames Valley Police Headquarters South",
        latitude = 51.81346,
        longitude = -1.27819,
        distanceMeters = 2_100.0,
        address = "Oxford Road, OX5 2NX",
        phoneNumber = null
    )

    private val ukAePoi = EmergencyServicePlace(
        id = "way/2002",
        type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
        name = "John Radcliffe Hospital",
        latitude = 51.7638,
        longitude = -1.2198,
        distanceMeters = 5_500.0,
        address = "Headley Way, Oxford OX3 9DU",
        phoneNumber = null,
        hasConfirmedAeDepartment = true
    )

    @Test
    fun `Scenario 2 - UK Police POI without listed OSM phone settles cleanly to 101 with Dial 101 CTA`() =
        runBlocking {
            val port = object : EmergencyPoiSecondaryLookupPort {
                override suspend fun lookupAddressAndCountry(
                    poi: EmergencyServicePlace
                ): EmergencyPoiSecondaryLookupResult = EmergencyPoiSecondaryLookupResult(
                    address = "Oxford Road, OX5 2NX",
                    countryCode = "GB"
                )

                override suspend fun lookupPhone(poi: EmergencyServicePlace): String? = null
            }
            val useCase = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = port)

            val resolved = useCase.resolve(ukPolicePoi)

            assertFalse(resolved.isStillLoading)
            assertNull(resolved.lookupProgressText)
            assertEquals(PoiFieldState.Resolved("Oxford Road, OX5 2NX"), resolved.addressState)
            assertEquals(
                PoiFieldState.Resolved(
                    value = "101",
                    label = "Police non-emergency (station number not listed)",
                    dialUri = "tel:101",
                    ctaLabel = "Dial 101"
                ),
                resolved.phoneState
            )
        }

    @Test
    fun `Scenario 3 - Police POI with valid OSM contact phone tag resolves immediately without secondary lookup`() =
        runBlocking {
            var secondaryPhoneCalls = 0
            val port = object : EmergencyPoiSecondaryLookupPort {
                override suspend fun lookupAddressAndCountry(
                    poi: EmergencyServicePlace
                ): EmergencyPoiSecondaryLookupResult = error("Should not run when address exists")

                override suspend fun lookupPhone(poi: EmergencyServicePlace): String? {
                    secondaryPhoneCalls++
                    return null
                }
            }
            val useCase = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = port)

            val resolved = useCase.resolve(
                poi = ukPolicePoi,
                osmTags = mapOf(
                    "contact:phone" to "+44 1865 841148",
                    "phone" to "01865 000000"
                )
            )

            assertEquals(0, secondaryPhoneCalls)
            assertFalse(resolved.isStillLoading)
            assertNull(resolved.lookupProgressText)
            assertEquals(
                PoiFieldState.Resolved(
                    value = "+44 1865 841148",
                    label = "Non-emergency phone",
                    dialUri = "tel:+441865841148",
                    ctaLabel = "Dial +44 1865 841148"
                ),
                resolved.phoneState
            )
        }

    @Test
    fun `Scenario 4 - hanging secondary lookup times out cleanly at ceiling without stuck spinner`() =
        runBlocking {
            assertEquals(2_500L, ResolveEmergencyPoiDetailsUseCase.DEFAULT_ENRICHMENT_TIMEOUT_MS)
            val clampedUseCase = ResolveEmergencyPoiDetailsUseCase(enrichmentTimeoutMs = 99_000L)
            assertEquals(2_500L, clampedUseCase.effectiveTimeoutMs)

            var addressCancelled = false
            var phoneCancelled = false
            val hangingPort = object : EmergencyPoiSecondaryLookupPort {
                override suspend fun lookupAddressAndCountry(
                    poi: EmergencyServicePlace
                ): EmergencyPoiSecondaryLookupResult = try {
                    delay(5_000L)
                    EmergencyPoiSecondaryLookupResult(address = "Never reached")
                } catch (e: CancellationException) {
                    addressCancelled = true
                    throw e
                }

                override suspend fun lookupPhone(poi: EmergencyServicePlace): String? = try {
                    delay(5_000L)
                    "+44 1865 999999"
                } catch (e: CancellationException) {
                    phoneCancelled = true
                    throw e
                }
            }

            val missingBothUkPolice = ukPolicePoi.copy(address = null, phoneNumber = null)
            val useCase = ResolveEmergencyPoiDetailsUseCase(
                secondaryLookupPort = hangingPort,
                enrichmentTimeoutMs = 60L
            )

            val emissions = useCase.resolveAsFlow(missingBothUkPolice).toList()
            val initial = emissions.first()
            val terminal = emissions.last()

            // Initial state reports both fields loading
            assertEquals("Looking up address & non-emergency phone...", initial.lookupProgressText)
            assertTrue(addressCancelled)
            assertTrue(phoneCancelled)

            // Terminal state clears spinner completely and settles deterministically
            assertFalse(terminal.isStillLoading)
            assertNull(terminal.lookupProgressText)
            assertEquals(
                PoiFieldState.Unavailable("Street address unavailable"),
                terminal.addressState
            )
            assertEquals(
                PoiFieldState.Resolved(
                    value = "101",
                    label = "Police non-emergency (station number not listed)",
                    dialUri = "tel:101",
                    ctaLabel = "Dial 101"
                ),
                terminal.phoneState
            )
        }

    @Test
    fun `Scenario 5 - emergency shortcodes 999 and 112 in OSM phone tags are rejected and fall back cleanly`() =
        runBlocking {
            val useCase = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = null)

            val policeWith999 = useCase.resolve(
                poi = ukPolicePoi.copy(phoneNumber = "999"),
                osmTags = mapOf("phone" to "999", "contact:phone" to "112")
            )
            val aeWith112 = useCase.resolve(
                poi = ukAePoi.copy(phoneNumber = "112"),
                osmTags = mapOf("phone" to "112")
            )

            assertEquals(
                PoiFieldState.Resolved(
                    value = "101",
                    label = "Police non-emergency (station number not listed)",
                    dialUri = "tel:101",
                    ctaLabel = "Dial 101"
                ),
                policeWith999.phoneState
            )
            assertEquals(
                PoiFieldState.Resolved(
                    value = "111",
                    label = "NHS non-emergency (switchboard not listed)",
                    dialUri = "tel:111",
                    ctaLabel = "Dial 111"
                ),
                aeWith112.phoneState
            )
        }

    @Test
    fun `Scenario 6 - non-UK POI without direct phone omits 101 and 111 and shows honest unavailable text`() =
        runBlocking {
            val dublinPolice = EmergencyServicePlace(
                id = "node/3003",
                type = EmergencyServiceType.POLICE,
                name = "Store Street Garda Station",
                latitude = 53.3501,
                longitude = -6.2520,
                distanceMeters = 900.0,
                address = "Store Street, Dublin",
                phoneNumber = null
            )
            val parisHospital = EmergencyServicePlace(
                id = "node/3004",
                type = EmergencyServiceType.ACCIDENT_AND_EMERGENCY,
                name = "Hôpital Hôtel-Dieu",
                latitude = 48.8547,
                longitude = 2.3488,
                distanceMeters = 1_200.0,
                address = null,
                phoneNumber = null,
                hasConfirmedAeDepartment = true
            )
            val francePort = object : EmergencyPoiSecondaryLookupPort {
                override suspend fun lookupAddressAndCountry(
                    poi: EmergencyServicePlace
                ): EmergencyPoiSecondaryLookupResult = EmergencyPoiSecondaryLookupResult(
                    address = "1 Parvis Notre-Dame, Paris",
                    countryCode = "FR"
                )

                override suspend fun lookupPhone(poi: EmergencyServicePlace): String? = null
            }

            // Offline / bounding-box exclusion for Dublin (Republic of Ireland)
            val offlineResult = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = null)
                .resolve(dublinPolice)
            assertEquals(
                PoiFieldState.Unavailable("Direct non-emergency number not listed"),
                offlineResult.phoneState
            )
            assertFalse(offlineResult.isStillLoading)

            // Online ISO country_code = FR for Paris hospital
            val onlineResult = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = francePort)
                .resolve(parisHospital)
            assertEquals(
                PoiFieldState.Resolved("1 Parvis Notre-Dame, Paris"),
                onlineResult.addressState
            )
            assertEquals(
                PoiFieldState.Unavailable("Direct non-emergency number not listed"),
                onlineResult.phoneState
            )
            assertNull(onlineResult.lookupProgressText)
        }

    @Test
    fun `partial resolution emits address immediately before slow phone lookup finishes`() =
        runBlocking {
            val port = object : EmergencyPoiSecondaryLookupPort {
                override suspend fun lookupAddressAndCountry(
                    poi: EmergencyServicePlace
                ): EmergencyPoiSecondaryLookupResult = EmergencyPoiSecondaryLookupResult(
                    address = "Oxford Road, OX5 2NX",
                    countryCode = "GB"
                )

                override suspend fun lookupPhone(poi: EmergencyServicePlace): String? {
                    delay(40L)
                    return null
                }
            }
            val useCase = ResolveEmergencyPoiDetailsUseCase(secondaryLookupPort = port)
            val missingBoth = ukPolicePoi.copy(address = null, phoneNumber = null)

            val emissions = useCase.resolveAsFlow(missingBoth).toList()

            assertEquals(3, emissions.size)
            assertEquals("Looking up address & non-emergency phone...", emissions[0].lookupProgressText)
            assertEquals(PoiFieldState.Resolved("Oxford Road, OX5 2NX"), emissions[1].addressState)
            assertEquals("Looking up non-emergency phone...", emissions[1].lookupProgressText)
            assertNull(emissions[2].lookupProgressText)
            assertEquals("101", (emissions[2].phoneState as PoiFieldState.Resolved).value)
        }
}
