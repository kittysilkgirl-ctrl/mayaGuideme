"""Stage-2 spatial reconciliation orchestrator with deterministic bounds & fallback safety."""

from __future__ import annotations

import logging

from app.clients.gemini_client import GeminiSpatialClient
from app.clients.overpass_client import OverpassClient
from app.geo import OsmCandidate, haversine_distance_m, initial_bearing_deg
from app.schemas import (
    ComparableWaypoint,
    NavigationTarget,
    ReconciledLocation,
    SpatialReconcileRequest,
    SpatialReconcileResponse,
)

logger = logging.getLogger("maya_spatial_edge.reconcile")


class ReconciliationService:
    """
    Orchestrates Overpass OSM candidate retrieval, Gemini multimodal/spatial reconciliation,
    anti-hallucination drift clamping, and deterministic navigation bearing/distance math.
    """

    def __init__(
        self,
        overpass_client: OverpassClient,
        gemini_client: GeminiSpatialClient,
        max_reconciled_drift_m: float = 200.0,
    ) -> None:
        self._overpass = overpass_client
        self._gemini = gemini_client
        self._max_drift_m = max_reconciled_drift_m

    async def reconcile(
        self,
        request: SpatialReconcileRequest,
    ) -> SpatialReconcileResponse:
        """Executes end-to-end spatial reconciliation, never raising unhandled upstream errors."""
        osm_candidates = await self._overpass.fetch_forward_candidates(
            gps_raw=request.gps_raw,
            orientation=request.camera_orientation,
        )

        has_photo = request.image_768_highpass_base64 is not None
        if not has_photo and not osm_candidates:
            # No photo and zero OSM candidates in view cone -> immediate grounded raw GPS fallback.
            return self._build_fallback_response(request=request, osm_candidates=[])

        try:
            draft = await self._gemini.reconcile(
                request=request,
                osm_candidates=osm_candidates,
            )
        except Exception as exc:  # noqa: BLE001 — upstream failure must degrade safely to raw GPS
            logger.warning(
                "gemini_reconcile_fallback",
                extra={"error_type": type(exc).__name__, "has_photo": has_photo},
            )
            return self._build_fallback_response(
                request=request,
                osm_candidates=osm_candidates,
            )

        return self._finalize_and_validate(
            request=request,
            draft=draft,
            osm_candidates=osm_candidates,
        )

    def _finalize_and_validate(
        self,
        request: SpatialReconcileRequest,
        draft: SpatialReconcileResponse,
        osm_candidates: list[OsmCandidate],
    ) -> SpatialReconcileResponse:
        raw = request.gps_raw
        drift_m = haversine_distance_m(
            raw.latitude,
            raw.longitude,
            draft.reconciled_location.latitude,
            draft.reconciled_location.longitude,
        )
        no_grounding = not osm_candidates and request.image_768_highpass_base64 is None
        must_fallback = (
            draft.fallback_to_raw_gps
            or no_grounding
            or drift_m > max(self._max_drift_m, float(raw.accuracy_m) * 2.0)
        )

        if must_fallback:
            reconciled_loc = ReconciledLocation(
                latitude=raw.latitude,
                longitude=raw.longitude,
                accuracy_m=raw.accuracy_m,
            )
            confidence = min(draft.confidence_score, 0.45) if no_grounding else draft.confidence_score
        else:
            reconciled_loc = draft.reconciled_location
            confidence = draft.confidence_score

        waypoints = self._ground_waypoints(
            origin=reconciled_loc,
            draft_waypoints=draft.comparable_waypoints,
            osm_candidates=osm_candidates,
        )
        dest_heading, dest_distance = self._compute_destination_vector(
            origin=reconciled_loc,
            target=request.navigation_target,
        )

        return SpatialReconcileResponse(
            reconciled_location=reconciled_loc,
            confidence_score=round(min(1.0, max(0.0, confidence)), 4),
            fallback_to_raw_gps=must_fallback,
            comparable_waypoints=waypoints,
            heading_to_destination_deg=dest_heading,
            distance_to_destination_m=dest_distance,
        )

    def _build_fallback_response(
        self,
        request: SpatialReconcileRequest,
        osm_candidates: list[OsmCandidate],
    ) -> SpatialReconcileResponse:
        raw = request.gps_raw
        reconciled_loc = ReconciledLocation(
            latitude=raw.latitude,
            longitude=raw.longitude,
            accuracy_m=raw.accuracy_m,
        )
        waypoints = self._candidates_to_waypoints(reconciled_loc, osm_candidates[:5])
        dest_heading, dest_distance = self._compute_destination_vector(
            origin=reconciled_loc,
            target=request.navigation_target,
        )
        return SpatialReconcileResponse(
            reconciled_location=reconciled_loc,
            confidence_score=0.35 if waypoints else 0.2,
            fallback_to_raw_gps=True,
            comparable_waypoints=waypoints,
            heading_to_destination_deg=dest_heading,
            distance_to_destination_m=dest_distance,
        )

    def _ground_waypoints(
        self,
        origin: ReconciledLocation,
        draft_waypoints: list[ComparableWaypoint],
        osm_candidates: list[OsmCandidate],
    ) -> list[ComparableWaypoint]:
        if not osm_candidates:
            return []

        by_name = {c.name.lower(): c for c in osm_candidates}
        grounded: list[ComparableWaypoint] = []
        used_names: set[str] = set()

        for wp in draft_waypoints:
            matched = by_name.get(wp.name.strip().lower())
            if matched is None or matched.name.lower() in used_names:
                continue
            used_names.add(matched.name.lower())
            grounded.append(self._candidate_to_waypoint(origin, matched))
            if len(grounded) >= 5:
                break

        if not grounded:
            grounded = self._candidates_to_waypoints(origin, osm_candidates[:5])

        return grounded[:5]

    def _candidates_to_waypoints(
        self,
        origin: ReconciledLocation,
        candidates: list[OsmCandidate],
    ) -> list[ComparableWaypoint]:
        return [self._candidate_to_waypoint(origin, c) for c in candidates[:5]]

    @staticmethod
    def _candidate_to_waypoint(
        origin: ReconciledLocation,
        candidate: OsmCandidate,
    ) -> ComparableWaypoint:
        dist_m = haversine_distance_m(
            origin.latitude,
            origin.longitude,
            candidate.latitude,
            candidate.longitude,
        )
        bearing_deg = initial_bearing_deg(
            origin.latitude,
            origin.longitude,
            candidate.latitude,
            candidate.longitude,
        )
        return ComparableWaypoint(
            name=candidate.name,
            category=candidate.category,
            latitude=candidate.latitude,
            longitude=candidate.longitude,
            distance_m=round(dist_m, 2),
            bearing_deg=round(bearing_deg, 2),
        )

    @staticmethod
    def _compute_destination_vector(
        origin: ReconciledLocation,
        target: NavigationTarget | None,
    ) -> tuple[float | None, float | None]:
        if target is None:
            return None, None
        dist_m = haversine_distance_m(
            origin.latitude,
            origin.longitude,
            target.latitude,
            target.longitude,
        )
        heading_deg = initial_bearing_deg(
            origin.latitude,
            origin.longitude,
            target.latitude,
            target.longitude,
        )
        return round(heading_deg, 2), round(dist_m, 2)
