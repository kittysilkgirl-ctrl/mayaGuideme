package maya.domain.emergency

/**
 * Independent immutable lifecycle state for a single contact detail field (street address or
 * non-emergency phone) inside the Emergency POI Detail Sheet (`DEC-014` / Spec `DEC-008`).
 *
 * Pure Kotlin — zero Android, Intent, Uri, OkHttp, or OSMDroid imports.
 */
sealed interface PoiFieldState {
    data object Loading : PoiFieldState

    data class Resolved(
        val value: String,
        val label: String? = null,
        val dialUri: String? = null,
        val ctaLabel: String? = null
    ) : PoiFieldState

    data class Unavailable(val reason: String) : PoiFieldState
}

/**
 * Immutable snapshot of per-field contact resolution for a selected Police Station or A&E POI.
 */
data class EmergencyPoiContactDetails(
    val poiId: String,
    val addressState: PoiFieldState,
    val phoneState: PoiFieldState,
    val countryCode: String? = null
) {
    val lookupProgressText: String?
        get() = deriveLookupProgressText(addressState = addressState, phoneState = phoneState)

    val isStillLoading: Boolean
        get() = addressState is PoiFieldState.Loading || phoneState is PoiFieldState.Loading
}

/**
 * Pure deterministic derivation of the top loading progress subtitle from independent
 * [addressState] and [phoneState] values (`DEC-014` / Spec `DEC-008` Scenario 1).
 */
fun deriveLookupProgressText(
    addressState: PoiFieldState,
    phoneState: PoiFieldState
): String? = when {
    addressState is PoiFieldState.Loading && phoneState is PoiFieldState.Loading ->
        "Looking up address & non-emergency phone..."
    addressState is PoiFieldState.Loading ->
        "Looking up street address..."
    phoneState is PoiFieldState.Loading ->
        "Looking up non-emergency phone..."
    else -> null
}

/**
 * Result returned by secondary address + ISO country-code reverse geocoding.
 */
data class EmergencyPoiSecondaryLookupResult(
    val address: String? = null,
    val phoneNumber: String? = null,
    val countryCode: String? = null
)

/**
 * Domain boundary for on-demand secondary enrichment of a selected emergency POI.
 */
interface EmergencyPoiSecondaryLookupPort {
    suspend fun lookupAddressAndCountry(
        poi: EmergencyServicePlace
    ): EmergencyPoiSecondaryLookupResult

    suspend fun lookupPhone(poi: EmergencyServicePlace): String?
}

/**
 * Pure-Kotlin OSM non-emergency phone tag sanitizer enforcing tag precedence
 * (`contact:phone -> phone -> phone:GB -> telephone`) and rejecting emergency shortcodes
 * (`999`, `112`, `911`) from the non-emergency slot.
 */
object EmergencyPoiPhoneSanitizer {
    val OSM_TAG_PRECEDENCE: List<String> = listOf(
        "contact:phone",
        "phone",
        "phone:GB",
        "telephone"
    )

    val BLOCKED_EMERGENCY_SHORTCODES: Set<String> = setOf("999", "112", "911")
    private const val MIN_DIALABLE_DIGITS = 3

    fun sanitizeDirectPhone(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val digitsOnly = trimmed.filter { it.isDigit() }
        val isBlockedOrTooShort = digitsOnly.length < MIN_DIALABLE_DIGITS ||
            digitsOnly in BLOCKED_EMERGENCY_SHORTCODES
        return if (isBlockedOrTooShort) null else trimmed
    }

    fun extractDirectOsmPhone(
        osmTags: Map<String, String>,
        fallbackPhone: String? = null
    ): String? {
        for (key in OSM_TAG_PRECEDENCE) {
            val candidate = sanitizeDirectPhone(osmTags[key])
            if (candidate != null) return candidate
        }
        return sanitizeDirectPhone(fallbackPhone)
    }

    fun formatDialUri(displayNumber: String): String {
        val dialable = displayNumber.filter { it.isDigit() || it == '+' }
        return "tel:$dialable"
    }
}

/**
 * Deterministic UK jurisdiction evaluator (`DEC-014` / Spec `DEC-008`).
 *
 * Prefers resolved ISO `country_code == "GB"` when reverse-geocode metadata is available; when
 * offline or timed out, evaluates a deterministic Great Britain & Northern Ireland bounding check
 * while excluding the Republic of Ireland so offline/timed-out UK POIs still settle to `101`/`111`
 * without fabricating UK numbers outside the UK.
 */
object UkJurisdictionChecker {
    private const val UK_ISO_CODE = "GB"
    private const val UK_MIN_LAT = 49.85
    private const val UK_MAX_LAT = 60.90
    private const val UK_MIN_LON = -8.65
    private const val UK_MAX_LON = 1.80

    private const val IRELAND_WEST_LON_THRESHOLD = -5.85
    private const val IRELAND_MAX_LAT = 55.45

    private const val NI_MIN_LAT = 54.02
    private const val NI_MAX_LAT = 55.35
    private const val NI_MIN_LON = -8.18
    private const val NI_MAX_LON = -5.42
    private const val NI_SOUTHWEST_BORDER_LAT = 54.25
    private const val NI_SOUTHWEST_BORDER_LON = -7.50

    fun isUnitedKingdom(
        latitude: Double,
        longitude: Double,
        resolvedCountryCode: String?
    ): Boolean {
        val normalizedCode = resolvedCountryCode?.trim()?.takeIf { it.isNotEmpty() }
        return if (normalizedCode != null) {
            normalizedCode.equals(UK_ISO_CODE, ignoreCase = true)
        } else {
            isWithinUkBounds(latitude, longitude)
        }
    }

    private fun isWithinUkBounds(latitude: Double, longitude: Double): Boolean {
        val inOuterBox = latitude in UK_MIN_LAT..UK_MAX_LAT &&
            longitude in UK_MIN_LON..UK_MAX_LON
        val inRepublicOfIreland = inOuterBox &&
            longitude < IRELAND_WEST_LON_THRESHOLD &&
            latitude < IRELAND_MAX_LAT &&
            !isWithinNorthernIreland(latitude, longitude)
        return inOuterBox && !inRepublicOfIreland
    }

    private fun isWithinNorthernIreland(latitude: Double, longitude: Double): Boolean {
        val inNiBox = latitude in NI_MIN_LAT..NI_MAX_LAT &&
            longitude in NI_MIN_LON..NI_MAX_LON
        val inSouthwestBuffer = latitude < NI_SOUTHWEST_BORDER_LAT &&
            longitude < NI_SOUTHWEST_BORDER_LON
        return inNiBox && !inSouthwestBuffer
    }
}
