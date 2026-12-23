package maya.domain.notes

import maya.domain.spatial.GeodesicBoundingBoxCalculator

/**
 * Pure-Kotlin proximity grouper that clusters geo-referenced [NoteEntry] records within a
 * configurable geodesic radius (default [DEFAULT_CLUSTER_RADIUS_METERS] = `20.0` m).
 *
 * Every note placed into a geo-referenced [NoteGeoGroup] is guaranteed to lie within
 * `radiusMeters` of that group's [NoteGeoGroup.anchorGeoRef]. Notes without coordinates are
 * grouped into a trailing [UNLOCATED_GROUP_LABEL] section when present.
 */
object NoteGeoClusterer {

    const val DEFAULT_CLUSTER_RADIUS_METERS = 20.0
    const val UNLOCATED_GROUP_ID = "unlocated"
    const val UNLOCATED_GROUP_LABEL = "No geo-ref"

    private val noteTimestampOrder = compareByDescending<NoteEntry> { it.updatedAtEpochMs }
        .thenByDescending { it.createdAtEpochMs }
        .thenBy { it.id }

    fun groupByProximity(
        notes: List<NoteEntry>,
        radiusMeters: Double = DEFAULT_CLUSTER_RADIUS_METERS
    ): List<NoteGeoGroup> {
        require(radiusMeters.isFinite() && radiusMeters >= 0.0) {
            "radiusMeters must be finite and non-negative"
        }
        val sorted = notes.sortedWith(noteTimestampOrder)
        val clusters = mutableListOf<MutableGeoCluster>()
        val unlocated = mutableListOf<NoteEntry>()

        for (note in sorted) {
            val geoRef = note.geoRef
            if (geoRef == null) {
                unlocated += note
            } else {
                assignToNearestCluster(note, geoRef, clusters, radiusMeters)
            }
        }

        val geoGroups = clusters.map { cluster -> cluster.toGroup(radiusMeters) }
        return if (unlocated.isEmpty()) {
            geoGroups
        } else {
            geoGroups + NoteGeoGroup(
                groupId = UNLOCATED_GROUP_ID,
                anchorGeoRef = null,
                label = UNLOCATED_GROUP_LABEL,
                radiusMeters = radiusMeters,
                notes = unlocated.toList(),
                latestUpdatedAtEpochMs = unlocated.first().updatedAtEpochMs
            )
        }
    }

    private fun assignToNearestCluster(
        note: NoteEntry,
        geoRef: NoteGeoRef,
        clusters: MutableList<MutableGeoCluster>,
        radiusMeters: Double
    ) {
        val nearest = clusters
            .map { cluster ->
                cluster to GeodesicBoundingBoxCalculator.geodesicDistanceMeters(
                    lat1 = cluster.anchorGeoRef.latitude,
                    lon1 = cluster.anchorGeoRef.longitude,
                    lat2 = geoRef.latitude,
                    lon2 = geoRef.longitude
                )
            }
            .filter { (_, distance) -> distance <= radiusMeters }
            .minByOrNull { (_, distance) -> distance }
            ?.first

        if (nearest != null) {
            nearest.notes += note
        } else {
            clusters += MutableGeoCluster(
                groupId = "geo-${note.id}",
                anchorGeoRef = geoRef,
                notes = mutableListOf(note)
            )
        }
    }

    private class MutableGeoCluster(
        val groupId: String,
        val anchorGeoRef: NoteGeoRef,
        val notes: MutableList<NoteEntry>
    ) {
        fun toGroup(radiusMeters: Double): NoteGeoGroup {
            val resolvedLabel = notes
                .asSequence()
                .mapNotNull { it.spatialStamp?.trim()?.takeIf(String::isNotEmpty) }
                .firstOrNull()
                ?: anchorGeoRef.formattedLatLon()
            return NoteGeoGroup(
                groupId = groupId,
                anchorGeoRef = anchorGeoRef,
                label = resolvedLabel,
                radiusMeters = radiusMeters,
                notes = notes.toList(),
                latestUpdatedAtEpochMs = notes.first().updatedAtEpochMs
            )
        }
    }
}

/**
 * Immutable group of [NoteEntry] items sharing a geo-referenced proximity zone (or unlocated).
 */
data class NoteGeoGroup(
    val groupId: String,
    val anchorGeoRef: NoteGeoRef?,
    val label: String,
    val radiusMeters: Double,
    val notes: List<NoteEntry>,
    val latestUpdatedAtEpochMs: Long
)
