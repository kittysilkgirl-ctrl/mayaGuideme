package maya.domain.notes

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteGeoClustererTest {

    // At 51.7533°N (Oxford), 1° latitude ≈ 111,319.5 m -> 0.0001° ≈ 11.13 m.
    private val oxfordOrigin = NoteGeoRef(latitude = 51.75330, longitude = -1.25400)
    private val within12Meters = NoteGeoRef(latitude = 51.75341, longitude = -1.25400) // ~12.2 m north
    private val within19Meters = NoteGeoRef(latitude = 51.75347, longitude = -1.25400) // ~18.9 m north
    private val beyond25Meters = NoteGeoRef(latitude = 51.75355, longitude = -1.25400) // ~27.8 m north
    private val beyond45Meters = NoteGeoRef(latitude = 51.75370, longitude = -1.25400) // ~44.5 m north

    @Test
    fun `empty input returns empty group list`() {
        assertTrue(NoteGeoClusterer.groupByProximity(emptyList()).isEmpty())
    }

    @Test
    fun `notes within 20m merge into one geo group ordered newest first`() {
        val older = note("n1", "Coffee shop corner", 1_000L, oxfordOrigin, "Radcliffe Camera")
        val mid = note("n2", "Step up to doorway", 2_000L, within12Meters, null)
        val newest = note("n3", "Bench on the left", 3_000L, within19Meters, "///filled.count.soap")

        val groups = NoteGeoClusterer.groupByProximity(listOf(older, newest, mid))

        assertEquals(1, groups.size)
        val group = groups.single()
        assertEquals(within19Meters, group.anchorGeoRef)
        assertEquals("///filled.count.soap", group.label)
        assertEquals(listOf("n3", "n2", "n1"), group.notes.map { it.id })
        assertEquals(3_000L, group.latestUpdatedAtEpochMs)
    }

    @Test
    fun `notes further than 20m apart split into separate groups ordered by latest timestamp`() {
        val southOlder = note("n1", "South entrance", 1_000L, oxfordOrigin, "South Gate")
        val northNewer = note("n2", "North arch", 5_000L, beyond45Meters, "North Arch")
        val southFollowUp = note("n3", "South tactile paving", 2_000L, within12Meters, null)

        val groups = NoteGeoClusterer.groupByProximity(listOf(southOlder, northNewer, southFollowUp))

        assertEquals(2, groups.size)
        assertEquals("North Arch", groups[0].label)
        assertEquals(listOf("n2"), groups[0].notes.map { it.id })
        assertEquals("South Gate", groups[1].label)
        assertEquals(listOf("n3", "n1"), groups[1].notes.map { it.id })
    }

    @Test
    fun `two notes just over 20m apart do not merge`() {
        val first = note("n1", "Point 1", 2_000L, oxfordOrigin, "Point 1")
        val second = note("n2", "Point 2", 1_000L, beyond25Meters, "Point 2")

        val groups = NoteGeoClusterer.groupByProximity(listOf(first, second))

        assertEquals(2, groups.size)
        assertEquals(listOf("n1"), groups[0].notes.map { it.id })
        assertEquals(listOf("n2"), groups[1].notes.map { it.id })
    }

    @Test
    fun `notes without geoRef are grouped into a trailing unlocated section`() {
        val located = note("n1", "Located note", 1_000L, oxfordOrigin, null)
        val unlocatedOlder = note("n2", "Legacy v1 note", 500L, null, "Old stamp")
        val unlocatedNewer = note("n3", "Unlocated recent", 9_000L, null, null)

        val groups = NoteGeoClusterer.groupByProximity(listOf(unlocatedOlder, located, unlocatedNewer))

        assertEquals(2, groups.size)
        assertEquals(oxfordOrigin.formattedLatLon(), groups[0].label)
        assertEquals(listOf("n1"), groups[0].notes.map { it.id })

        assertEquals(NoteGeoClusterer.UNLOCATED_GROUP_ID, groups[1].groupId)
        assertEquals(NoteGeoClusterer.UNLOCATED_GROUP_LABEL, groups[1].label)
        assertNull(groups[1].anchorGeoRef)
        assertEquals(listOf("n3", "n2"), groups[1].notes.map { it.id })
        assertEquals(9_000L, groups[1].latestUpdatedAtEpochMs)
    }

    @Test
    fun `note assigns to nearest matching cluster when multiple anchors exist`() {
        val anchorA = NoteGeoRef(latitude = 51.75330, longitude = -1.25400)
        val anchorB = NoteGeoRef(latitude = 51.75355, longitude = -1.25400) // ~27.8 m north of A
        val nearB = NoteGeoRef(latitude = 51.75350, longitude = -1.25400) // ~5.6 m from B, ~22.2 m from A

        val groups = NoteGeoClusterer.groupByProximity(
            listOf(
                note("a", "At A", 3_000L, anchorA, "Point A"),
                note("b", "At B", 2_000L, anchorB, "Point B"),
                note("c", "Near B", 1_000L, nearB, null)
            )
        )

        assertEquals(2, groups.size)
        assertEquals(listOf("a"), groups[0].notes.map { it.id })
        assertEquals(listOf("b", "c"), groups[1].notes.map { it.id })
    }

    @Test(expected = IllegalArgumentException::class)
    fun `NoteGeoRef rejects out-of-range latitude`() {
        NoteGeoRef(latitude = 91.0, longitude = 0.0)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `NoteGeoRef rejects non-finite longitude`() {
        NoteGeoRef(latitude = 0.0, longitude = Double.NaN)
    }

    private fun note(
        id: String,
        text: String,
        updatedAt: Long,
        geoRef: NoteGeoRef?,
        spatialStamp: String?
    ): NoteEntry = NoteEntry(
        id = id,
        text = text,
        createdAtEpochMs = updatedAt,
        updatedAtEpochMs = updatedAt,
        spatialStamp = spatialStamp,
        geoRef = geoRef
    )
}
