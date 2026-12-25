"""Structural Protocol interfaces for Dependency Inversion in maya-spatial-edge."""

from __future__ import annotations

from typing import Any, Protocol

from app.clients.what3words_client import What3WordsResolutionResult
from app.geo import OsmCandidate
from app.ledger.models import LedgerEventType, LedgerRecord
from app.schemas import (
    CameraOrientation,
    ExhaustedServiceLiteral,
    GeminiSpatialDraft,
    GpsRaw,
    QuotaScopeLiteral,
    SpatialReconcileRequest,
)
from app.services.rate_limiter import ChannelBucketLimits


class OverpassClientProtocol(Protocol):
    async def fetch_forward_candidates(
        self,
        gps_raw: GpsRaw,
        orientation: CameraOrientation,
    ) -> list[OsmCandidate]: ...


class GeminiClientProtocol(Protocol):
    @property
    def configured_api_key(self) -> str: ...

    async def reconcile(
        self,
        request: SpatialReconcileRequest,
        osm_candidates: list[OsmCandidate],
        api_key_override: str | None = None,
        scope: QuotaScopeLiteral = "SHARED_FREE_TIER",
    ) -> GeminiSpatialDraft: ...


class What3WordsClientProtocol(Protocol):
    async def convert_to_3wa(
        self,
        latitude: float,
        longitude: float,
        api_key: str,
    ) -> What3WordsResolutionResult: ...


class RateLimiterProtocol(Protocol):
    def try_acquire(
        self,
        *,
        channel: ExhaustedServiceLiteral,
        install_id: str,
        client_ip: str,
        limits_override: ChannelBucketLimits | None = None,
        window_seconds_override: int | None = None,
    ) -> bool: ...


class AuditWriterProtocol(Protocol):
    def append_event(
        self,
        *,
        correlation_id: str,
        event_type: LedgerEventType,
        payload: dict[str, Any],
    ) -> LedgerRecord: ...
