package maya.domain.notes

import maya.domain.model.TelemetryValidators

/**
 * Versioned encrypted local note domain entity stored strictly on-device (`NOTE-01`).
 */
data class NoteEntry(
    val id: String,
    val text: String,
    val createdAtEpochMs: Long,
    val updatedAtEpochMs: Long,
    val spatialStamp: String? = null,
    val geoRef: NoteGeoRef? = null,
    val mediaAttachments: List<MediaAttachmentRef> = emptyList(),
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION = 2
    }
}

/**
 * Validated WGS84 geo-reference coordinates attached to a local note.
 */
data class NoteGeoRef(
    val latitude: Double,
    val longitude: Double
) {
    init {
        require(latitude.isFinite() && latitude in MIN_LATITUDE..MAX_LATITUDE) {
            "latitude must be a finite WGS84 value in [$MIN_LATITUDE, $MAX_LATITUDE]"
        }
        require(longitude.isFinite() && longitude in MIN_LONGITUDE..MAX_LONGITUDE) {
            "longitude must be a finite WGS84 value in [$MIN_LONGITUDE, $MAX_LONGITUDE]"
        }
    }

    fun formattedLatLon(): String = TelemetryValidators.formatLatLon(latitude, longitude)

    companion object {
        private const val MIN_LATITUDE = -90.0
        private const val MAX_LATITUDE = 90.0
        private const val MIN_LONGITUDE = -180.0
        private const val MAX_LONGITUDE = 180.0

        fun fromOrNull(latitude: Double?, longitude: Double?): NoteGeoRef? =
            if (latitude != null && longitude != null && isValid(latitude, longitude)) {
                NoteGeoRef(latitude, longitude)
            } else {
                null
            }

        private fun isValid(latitude: Double, longitude: Double): Boolean {
            val latOk = latitude.isFinite() && latitude in MIN_LATITUDE..MAX_LATITUDE
            val lonOk = longitude.isFinite() && longitude in MIN_LONGITUDE..MAX_LONGITUDE
            return latOk && lonOk
        }
    }
}

/**
 * Result of loading locally encrypted notes, separating readable records from the count of
 * records quarantined after cryptographic or structural corruption (`NOTE-05`).
 */
data class NotesLoadResult(
    val notes: List<NoteEntry>,
    val quarantinedCount: Int = 0
)
