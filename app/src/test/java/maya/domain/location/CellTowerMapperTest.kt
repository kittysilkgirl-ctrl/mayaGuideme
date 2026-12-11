package maya.domain.location

import maya.domain.model.CellRadioType
import maya.domain.model.CellTowerSample
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for [CellTowerMapper] verifying serving cell selection,
 * descending signal sorting, 8-neighbor cap, and dBm clamping per `camerax-and-location-update.yaml`.
 */
class CellTowerMapperTest {

    @Test
    fun `selects first registered cell and sorts top 8 neighbors`() {
        // Given
        val serving = RawCellObservation(
            isRegistered = true,
            sample = CellTowerSample(CellRadioType.NR, "234", "15", 100, 999L, 42, -85)
        )
        val neighbors = (1..10).map { idx ->
            RawCellObservation(
                isRegistered = false,
                sample = CellTowerSample(
                    radioType = CellRadioType.LTE,
                    mcc = "234",
                    mnc = "15",
                    areaCode = 10,
                    cellId = idx.toLong(),
                    physicalCellId = idx,
                    signalDbm = -120 + idx * 3
                )
            )
        }

        // When
        val telemetry = CellTowerMapper.buildTelemetry(listOf(serving) + neighbors)

        // Then
        assertNotNull(telemetry)
        assertEquals(999L, telemetry?.servingCell?.cellId)
        assertEquals("234", telemetry?.operatorMcc)
        assertEquals("15", telemetry?.operatorMnc)
        assertEquals(8, telemetry?.neighborCells?.size)
        assertEquals(-90, telemetry?.neighborCells?.first()?.signalDbm)
        assertEquals(-111, telemetry?.neighborCells?.last()?.signalDbm)
    }

    @Test
    fun `returns null when observations are empty or no serving cell is registered`() {
        // Given
        val onlyUnregistered = listOf(
            RawCellObservation(
                isRegistered = false,
                sample = CellTowerSample(CellRadioType.GSM, null, null, 1, 2L, null, -95)
            )
        )

        // When / Then
        assertNull(CellTowerMapper.buildTelemetry(emptyList()))
        assertNull(CellTowerMapper.buildTelemetry(onlyUnregistered))
    }

    @Test
    fun `clamps out of bounds signal dBm into edge contract range -156 to -30`() {
        // Given
        val observations = listOf(
            RawCellObservation(
                isRegistered = true,
                sample = CellTowerSample(CellRadioType.LTE, "234", "10", 1, 100L, 1, -10)
            ),
            RawCellObservation(
                isRegistered = false,
                sample = CellTowerSample(CellRadioType.WCDMA, "234", "10", 1, 101L, 2, -200)
            )
        )

        // When
        val telemetry = CellTowerMapper.buildTelemetry(observations)

        // Then
        assertEquals(-30, telemetry?.servingCell?.signalDbm)
        assertEquals(-156, telemetry?.neighborCells?.single()?.signalDbm)
    }
}
