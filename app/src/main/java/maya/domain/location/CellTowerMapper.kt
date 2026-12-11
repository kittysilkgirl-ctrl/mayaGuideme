package maya.domain.location

import maya.domain.model.CellTowerSample
import maya.domain.model.CellularTelemetry

/**
 * Platform-neutral wrapper associating a mapped [CellTowerSample] with its registration state.
 */
data class RawCellObservation(
    val isRegistered: Boolean,
    val sample: CellTowerSample
)

/**
 * Pure-Kotlin mapper turning raw cellular observations into [CellularTelemetry]
 * matching `camerax-and-location-update.yaml` and `edge-service-contract.yaml`.
 */
object CellTowerMapper {

    private const val MAX_NEIGHBOR_CELLS = 8
    private const val MIN_SIGNAL_DBM = -156
    private const val MAX_SIGNAL_DBM = -30

    /**
     * Selects the first registered cell as `servingCell`, clamps all signal readings to `[-156, -30]`,
     * and sorts remaining non-registered cells descending by `signalDbm` capped at 8 entries.
     * Returns null when no registered serving cell is present.
     *
     * Verified by:
     * - CellTowerMapperTest.`selects first registered cell and sorts top 8 neighbors`
     * - CellTowerMapperTest.`returns null when observations are empty or no serving cell is registered`
     * - CellTowerMapperTest.`clamps out of bounds signal dBm into edge contract range -156 to -30`
     */
    fun buildTelemetry(observations: List<RawCellObservation>): CellularTelemetry? {
        val servingObs = observations.firstOrNull { it.isRegistered } ?: return null
        val clampedServing = servingObs.sample.clampSignal()
        val neighbors = observations
            .asSequence()
            .filterNot { it === servingObs || it.isRegistered }
            .map { it.sample.clampSignal() }
            .sortedByDescending { it.signalDbm }
            .take(MAX_NEIGHBOR_CELLS)
            .toList()

        return CellularTelemetry(
            operatorMcc = clampedServing.mcc,
            operatorMnc = clampedServing.mnc,
            servingCell = clampedServing,
            neighborCells = neighbors
        )
    }

    /**
     * Clamps `signalDbm` into the edge-service schema range `[-156, -30]`.
     *
     * Verified by:
     * - CellTowerMapperTest.`clamps out of bounds signal dBm into edge contract range -156 to -30`
     */
    private fun CellTowerSample.clampSignal(): CellTowerSample =
        copy(signalDbm = signalDbm.coerceIn(MIN_SIGNAL_DBM, MAX_SIGNAL_DBM))
}
