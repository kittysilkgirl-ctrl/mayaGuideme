"""Stage-2 spatial reconciliation orchestrator with 24h free-tier quotas, BYOK routing & w3w degradation."""

from __future__ import annotations

import logging
from dataclasses import dataclass

from app.clients.gemini_client import SpatialQuotaHttpError
from app.geo import OsmCandidate, haversine_distance_m, initial_bearing_deg
from app.ledger.models import LedgerEventType
from app.schemas import (
    ComparableWaypoint,
    GeminiSpatialDraft,
    NavigationTarget,
    QuotaScopeLiteral,
    QuotaStatusDto,
    ReconciledLocation,
    ReconciliationModeLiteral,
    SpatialReconcileQuotaErrorDto,
    SpatialReconcileRequest,
    SpatialReconcileResponse,
)
from app.services.protocols import (
    AuditWriterProtocol,
    GeminiClientProtocol,
    OverpassClientProtocol,
    RateLimiterProtocol,
    What3WordsClientProtocol,
)
from app.services.rate_limiter import ChannelBucketLimits

logger = logging.getLogger("maya_spatial_edge.reconcile")


@dataclass(frozen=True)
class ReconcileCallContext:
    """Ephemeral per-request metadata and optional personal BYOK keys (never persisted or logged)."""

    install_id: str = "default-install"
    client_ip: str = "127.0.0.1"
    correlation_id: str = "default-correlation"
    user_gemini_api_key: str | None = None
    user_what3words_api_key: str | None = None


class ReconciliationService:
    """
    Orchestrates 24h shared free-tier rate limits, ephemeral BYOK key overrides,
    Overpass OSM candidate retrieval, Gemini spatial reconciliation, anti-hallucination
    drift clamping, and partial HTTP 200 what3words degradation.
    """

    def __init__(
        self,
        overpass_client: OverpassClientProtocol,
        gemini_client: GeminiClientProtocol,
        what3words_client: What3WordsClientProtocol | None = None,
        rate_limiter: RateLimiterProtocol | None = None,
        shared_gemini_api_key: str = "",
        shared_what3words_api_key: str = "",
        edge_free_tier_enabled: bool = True,
        free_tier_window_seconds: int = 86_400,
        gemini_bucket_limits: ChannelBucketLimits = ChannelBucketLimits(25, 60, 1_000),
        w3w_bucket_limits: ChannelBucketLimits = ChannelBucketLimits(25, 60, 1_000),
        max_reconciled_drift_m: float = 200.0,
        audit_writer: AuditWriterProtocol | None = None,
    ) -> None:
        self._overpass = overpass_client
        self._gemini = gemini_client
        self._what3words = what3words_client
        self._rate_limiter = rate_limiter
        self._shared_gemini_key = (shared_gemini_api_key or gemini_client.configured_api_key).strip()
        self._shared_w3w_key = shared_what3words_api_key.strip()
        self._edge_free_tier_enabled = edge_free_tier_enabled
        self._window_seconds = free_tier_window_seconds
        self._gemini_limits = gemini_bucket_limits
        self._w3w_limits = w3w_bucket_limits
        self._max_drift_m = max_reconciled_drift_m
        self._audit_writer = audit_writer

    def _record_audit_event(
        self,
        *,
        correlation_id: str,
        event_type: LedgerEventType,
        payload: dict[str, object],
    ) -> None:
        if self._audit_writer is not None:
            self._audit_writer.append_event(
                correlation_id=correlation_id,
                event_type=event_type,
                payload=payload,
            )

    async def reconcile(
        self,
        request: SpatialReconcileRequest,
        context: ReconcileCallContext = ReconcileCallContext(),
    ) -> SpatialReconcileResponse:
        """Executes end-to-end spatial reconciliation with per-channel quota isolation & audit ledger."""
        user_gemini_key = (context.user_gemini_api_key or "").strip() or None
        gemini_scope: QuotaScopeLiteral = (
            "USER_BYOK" if user_gemini_key is not None else "SHARED_FREE_TIER"
        )
        has_photo = request.image_768_highpass_base64 is not None

        self._record_audit_event(
            correlation_id=context.correlation_id,
            event_type=LedgerEventType.REQUEST_RECEIVED,
            payload={
                "has_photo": has_photo,
                "gemini_scope": gemini_scope,
                "gps_accuracy_m": request.gps_raw.accuracy_m,
                "transport_type": request.network_link.transport_type,
            },
        )

        if gemini_scope == "SHARED_FREE_TIER":
            self._enforce_shared_budget_with_audit(context)

        osm_candidates = await self._fetch_overpass_with_audit(request, context)
        base_response = await self._reconcile_with_gemini_or_fallback(
            request=request,
            osm_candidates=osm_candidates,
            user_gemini_key=user_gemini_key,
            gemini_scope=gemini_scope,
            context=context,
        )
        return await self._enrich_what3words_and_complete(base_response, context)

    def _enforce_shared_budget_with_audit(self, context: ReconcileCallContext) -> None:
        try:
            self._enforce_shared_gemini_budget(context)
        except SpatialQuotaHttpError as quota_err:
            self._record_audit_event(
                correlation_id=context.correlation_id,
                event_type=LedgerEventType.REQUEST_COMPLETED,
                payload={
                    "status": "FAIL",
                    "error_code": quota_err.dto.error_code,
                    "http_status": quota_err.http_status,
                },
            )
            raise

    async def _fetch_overpass_with_audit(
        self,
        request: SpatialReconcileRequest,
        context: ReconcileCallContext,
    ) -> list[OsmCandidate]:
        osm_candidates = await self._overpass.fetch_forward_candidates(
            gps_raw=request.gps_raw,
            orientation=request.camera_orientation,
        )
        self._record_audit_event(
            correlation_id=context.correlation_id,
            event_type=LedgerEventType.SUBQUERY_RESULT,
            payload={
                "subquery": "overpass",
                "status": "OK" if osm_candidates else "EMPTY_OR_DEGRADED",
                "candidate_count": len(osm_candidates),
            },
        )
        return osm_candidates

    async def _reconcile_with_gemini_or_fallback(
        self,
        request: SpatialReconcileRequest,
        osm_candidates: list[OsmCandidate],
        user_gemini_key: str | None,
        gemini_scope: QuotaScopeLiteral,
        context: ReconcileCallContext,
    ) -> SpatialReconcileResponse:
        has_photo = request.image_768_highpass_base64 is not None
        if not has_photo and not osm_candidates:
            self._record_audit_event(
                correlation_id=context.correlation_id,
                event_type=LedgerEventType.SUBQUERY_RESULT,
                payload={"subquery": "gemini", "status": "SKIPPED_NO_INPUT"},
            )
            return self._build_fallback_response(request=request, osm_candidates=[])

        try:
            draft = await self._gemini.reconcile(
                request=request,
                osm_candidates=osm_candidates,
                api_key_override=user_gemini_key,
                scope=gemini_scope,
            )
            base_response = self._finalize_and_validate(
                request=request,
                draft=draft,
                osm_candidates=osm_candidates,
            )
            self._record_audit_event(
                correlation_id=context.correlation_id,
                event_type=LedgerEventType.SUBQUERY_RESULT,
                payload={
                    "subquery": "gemini",
                    "status": "OK",
                    "reconciliation_mode": base_response.reconciliation_mode,
                    "fallback_to_raw_gps": base_response.fallback_to_raw_gps,
                },
            )
            return base_response
        except SpatialQuotaHttpError as quota_err:
            self._record_audit_event(
                correlation_id=context.correlation_id,
                event_type=LedgerEventType.SUBQUERY_RESULT,
                payload={
                    "subquery": "gemini",
                    "status": "FAIL",
                    "error_code": quota_err.dto.error_code,
                },
            )
            self._record_audit_event(
                correlation_id=context.correlation_id,
                event_type=LedgerEventType.REQUEST_COMPLETED,
                payload={
                    "status": "FAIL",
                    "error_code": quota_err.dto.error_code,
                    "http_status": quota_err.http_status,
                },
            )
            raise
        except Exception as exc:  # noqa: BLE001 — non-quota failure degrades safely to raw GPS
            logger.warning(
                "gemini_reconcile_fallback",
                extra={"error_type": type(exc).__name__, "has_photo": has_photo},
            )
            self._record_audit_event(
                correlation_id=context.correlation_id,
                event_type=LedgerEventType.SUBQUERY_RESULT,
                payload={
                    "subquery": "gemini",
                    "status": "FALLBACK",
                    "error_type": type(exc).__name__,
                },
            )
            return self._build_fallback_response(
                request=request,
                osm_candidates=osm_candidates,
            )

    async def _enrich_what3words_and_complete(
        self,
        base_response: SpatialReconcileResponse,
        context: ReconcileCallContext,
    ) -> SpatialReconcileResponse:
        words, quota_status = await self._resolve_what3words_and_status(
            location=base_response.reconciled_location,
            context=context,
        )
        w3w_status = (
            "EXHAUSTED"
            if quota_status.what3words_exhausted
            else ("OK" if words else "SKIPPED_OR_UNAVAILABLE")
        )
        self._record_audit_event(
            correlation_id=context.correlation_id,
            event_type=LedgerEventType.SUBQUERY_RESULT,
            payload={"subquery": "what3words", "status": w3w_status},
        )
        final_response = base_response.model_copy(
            update={"what3words": words, "quota_status": quota_status}
        )
        self._record_audit_event(
            correlation_id=context.correlation_id,
            event_type=LedgerEventType.REQUEST_COMPLETED,
            payload={
                "status": "OK",
                "reconciliation_mode": final_response.reconciliation_mode,
                "fallback_to_raw_gps": final_response.fallback_to_raw_gps,
                "waypoint_count": len(final_response.comparable_waypoints),
                "what3words_exhausted": quota_status.what3words_exhausted,
            },
        )
        return final_response

    def _enforce_shared_gemini_budget(self, context: ReconcileCallContext) -> None:
        if not self._edge_free_tier_enabled or not self._shared_gemini_key:
            raise SpatialQuotaHttpError(
                http_status=429,
                dto=SpatialReconcileQuotaErrorDto(
                    error_code="SHARED_QUOTA_EXHAUSTED",
                    exhausted_service="GEMINI_SPATIAL",
                    exhausted_scope="SHARED_FREE_TIER",
                    retryable=False,
                    resupply_window_hours=24,
                ),
            )

        if self._rate_limiter is not None:
            allowed = self._rate_limiter.try_acquire(
                channel="GEMINI_SPATIAL",
                install_id=context.install_id,
                client_ip=context.client_ip,
                limits_override=self._gemini_limits,
                window_seconds_override=self._window_seconds,
            )
            if not allowed:
                raise SpatialQuotaHttpError(
                    http_status=429,
                    dto=SpatialReconcileQuotaErrorDto(
                        error_code="SHARED_QUOTA_EXHAUSTED",
                        exhausted_service="GEMINI_SPATIAL",
                        exhausted_scope="SHARED_FREE_TIER",
                        retryable=False,
                        resupply_window_hours=24,
                    ),
                )

    async def _resolve_what3words_and_status(
        self,
        location: ReconciledLocation,
        context: ReconcileCallContext,
    ) -> tuple[str | None, QuotaStatusDto]:
        if self._what3words is None:
            return None, QuotaStatusDto()

        user_w3w_key = (context.user_what3words_api_key or "").strip() or None
        if user_w3w_key is not None:
            res = await self._what3words.convert_to_3wa(
                latitude=location.latitude,
                longitude=location.longitude,
                api_key=user_w3w_key,
            )
            if res.exhausted:
                return None, QuotaStatusDto(
                    gemini_exhausted=False,
                    what3words_exhausted=True,
                    exhausted_scope="USER_BYOK",
                    what3words_error_reason=res.error_reason or "QUOTA_EXCEEDED",
                    resupply_window_hours=24,
                )
            return res.words, QuotaStatusDto()

        if not self._edge_free_tier_enabled or not self._shared_w3w_key:
            return None, self._shared_w3w_exhausted_status()

        if self._rate_limiter is not None:
            allowed = self._rate_limiter.try_acquire(
                channel="WHAT3WORDS",
                install_id=context.install_id,
                client_ip=context.client_ip,
                limits_override=self._w3w_limits,
                window_seconds_override=self._window_seconds,
            )
            if not allowed:
                return None, self._shared_w3w_exhausted_status()

        res = await self._what3words.convert_to_3wa(
            latitude=location.latitude,
            longitude=location.longitude,
            api_key=self._shared_w3w_key,
        )
        if res.exhausted:
            return None, self._shared_w3w_exhausted_status()
        return res.words, QuotaStatusDto()

    @staticmethod
    def _shared_w3w_exhausted_status() -> QuotaStatusDto:
        return QuotaStatusDto(
            gemini_exhausted=False,
            what3words_exhausted=True,
            exhausted_scope="SHARED_FREE_TIER",
            what3words_error_reason="QUOTA_EXCEEDED",
            resupply_window_hours=24,
        )

    def _finalize_and_validate(
        self,
        request: SpatialReconcileRequest,
        draft: GeminiSpatialDraft,
        osm_candidates: list[OsmCandidate],
    ) -> SpatialReconcileResponse:
        raw = request.gps_raw
        drift_m = haversine_distance_m(
            raw.latitude,
            raw.longitude,
            draft.reconciled_location.latitude,
            draft.reconciled_location.longitude,
        )
        has_photo = request.image_768_highpass_base64 is not None
        no_grounding = not osm_candidates and not has_photo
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
            visual_frame_used = False
            reconciliation_mode: ReconciliationModeLiteral = "RAW_GPS_FALLBACK"
            street_address = None
        else:
            reconciled_loc = draft.reconciled_location
            confidence = draft.confidence_score
            visual_frame_used = has_photo
            reconciliation_mode = "VISUAL_AND_OSM" if has_photo else "GPS_AND_OSM_ONLY"
            street_address = self._ground_street_address(
                draft_address=draft.street_address,
                osm_candidates=osm_candidates,
            )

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
            street_address=street_address,
            confidence_score=round(min(1.0, max(0.0, confidence)), 4),
            fallback_to_raw_gps=must_fallback,
            comparable_waypoints=waypoints,
            heading_to_destination_deg=dest_heading,
            distance_to_destination_m=dest_distance,
            visual_frame_used=visual_frame_used,
            reconciliation_mode=reconciliation_mode,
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
            street_address=None,
            confidence_score=0.35 if waypoints else 0.2,
            fallback_to_raw_gps=True,
            comparable_waypoints=waypoints,
            heading_to_destination_deg=dest_heading,
            distance_to_destination_m=dest_distance,
            visual_frame_used=False,
            reconciliation_mode="RAW_GPS_FALLBACK",
        )

    @staticmethod
    def _ground_street_address(
        draft_address: str | None,
        osm_candidates: list[OsmCandidate],
    ) -> str | None:
        if not osm_candidates:
            return None

        candidate_names = [c.name for c in osm_candidates]
        if draft_address and draft_address.strip():
            cleaned_draft = draft_address.strip()
            lower_draft = cleaned_draft.lower()
            for name in candidate_names:
                if name.lower() in lower_draft or lower_draft == name.lower():
                    return cleaned_draft

        for candidate in osm_candidates:
            if candidate.category.startswith("street:"):
                return candidate.name
        return osm_candidates[0].name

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
