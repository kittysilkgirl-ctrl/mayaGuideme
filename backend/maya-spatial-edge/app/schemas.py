"""Strict Pydantic v2 wire schemas matching pre-launch-free-keys-byok-and-release-branch.yaml."""

from __future__ import annotations

from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, field_validator

QuotaScopeLiteral = Literal["SHARED_FREE_TIER", "USER_BYOK"]
What3WordsErrorReasonLiteral = Literal["QUOTA_EXCEEDED", "INVALID_KEY"]
ExhaustedServiceLiteral = Literal["GEMINI_SPATIAL", "WHAT3WORDS"]
QuotaErrorCodeLiteral = Literal[
    "SHARED_QUOTA_EXHAUSTED",
    "USER_BYOK_QUOTA_EXHAUSTED",
    "USER_BYOK_INVALID",
    "TRANSIENT_RATE_BURST",
    "CONSENT_REQUIRED",
]
ReconciliationModeLiteral = Literal[
    "VISUAL_AND_OSM",
    "GPS_AND_OSM_ONLY",
    "RAW_GPS_FALLBACK",
]
SecretPresenceLiteral = Literal["PRESENT", "MISSING"]


class HealthResponse(BaseModel):
    """Health check response payload for GET /health and GET /healthz."""

    model_config = ConfigDict(extra="forbid")

    status: str = "ok"


class ReadinessResponse(BaseModel):
    """Non-secret readiness summary for managed free-tier Secret Manager bindings."""

    model_config = ConfigDict(extra="forbid")

    status: Literal["ready", "degraded"]
    edge_free_tier_enabled: bool
    gemini_free_tier_secret: SecretPresenceLiteral
    what3words_free_tier_secret: SecretPresenceLiteral


class GpsRaw(BaseModel):
    """Raw on-device GNSS/indoor location fix at capture time."""

    model_config = ConfigDict(extra="forbid")

    latitude: float = Field(..., ge=-90.0, le=90.0, allow_inf_nan=False)
    longitude: float = Field(..., ge=-180.0, le=180.0, allow_inf_nan=False)
    accuracy_m: float = Field(..., ge=0.0, allow_inf_nan=False)
    altitude_m: float | None = Field(default=None, allow_inf_nan=False)
    speed_mps: float | None = Field(default=None, ge=0.0, allow_inf_nan=False)


class CameraOrientation(BaseModel):
    """3-axis handset orientation in degrees at capture time."""

    model_config = ConfigDict(extra="forbid")

    azimuth_deg: float = Field(..., ge=0.0, le=360.0, allow_inf_nan=False)
    pitch_deg: float = Field(..., ge=-180.0, le=180.0, allow_inf_nan=False)
    roll_deg: float = Field(..., ge=-180.0, le=180.0, allow_inf_nan=False)


class NetworkLink(BaseModel):
    """Active device transport metadata."""

    model_config = ConfigDict(extra="forbid")

    transport_type: str = Field(..., min_length=1, max_length=64)
    signal_strength_dbm: int | None = Field(default=None)


class NavigationTarget(BaseModel):
    """Optional destination coordinate for heading and distance calculation."""

    model_config = ConfigDict(extra="forbid")

    latitude: float = Field(..., ge=-90.0, le=90.0, allow_inf_nan=False)
    longitude: float = Field(..., ge=-180.0, le=180.0, allow_inf_nan=False)
    label: str | None = Field(default=None, max_length=200)


class SpatialReconcileRequest(BaseModel):
    """Request contract for POST /v1/spatial/reconcile."""

    model_config = ConfigDict(extra="forbid")

    capture_epoch_ms: int = Field(..., ge=0)
    image_768_highpass_base64: str | None = Field(default=None)
    gps_raw: GpsRaw
    camera_orientation: CameraOrientation
    network_link: NetworkLink
    navigation_target: NavigationTarget | None = Field(default=None)

    @field_validator("image_768_highpass_base64")
    @classmethod
    def normalize_optional_image(cls, value: str | None) -> str | None:
        if value is None:
            return None
        stripped = value.strip()
        return stripped if stripped else None


class ReconciledLocation(BaseModel):
    """Verified reconciled WGS84 coordinate and estimated horizontal accuracy."""

    model_config = ConfigDict(extra="forbid")

    latitude: float = Field(..., ge=-90.0, le=90.0, allow_inf_nan=False)
    longitude: float = Field(..., ge=-180.0, le=180.0, allow_inf_nan=False)
    accuracy_m: float = Field(..., ge=0.0, allow_inf_nan=False)


class ComparableWaypoint(BaseModel):
    """Real nearby OSM street, building, or POI grounded within the forward view cone."""

    model_config = ConfigDict(extra="forbid")

    name: str = Field(..., min_length=1, max_length=200)
    category: str = Field(..., min_length=1, max_length=100)
    latitude: float = Field(..., ge=-90.0, le=90.0, allow_inf_nan=False)
    longitude: float = Field(..., ge=-180.0, le=180.0, allow_inf_nan=False)
    distance_m: float = Field(..., ge=0.0, allow_inf_nan=False)
    bearing_deg: float = Field(..., ge=0.0, le=360.0, allow_inf_nan=False)


class QuotaStatusDto(BaseModel):
    """HTTP 200 quota status payload matching QuotaStatusDto JSON Schema."""

    model_config = ConfigDict(extra="forbid")

    gemini_exhausted: bool = False
    what3words_exhausted: bool = False
    exhausted_scope: QuotaScopeLiteral | None = None
    what3words_error_reason: What3WordsErrorReasonLiteral | None = None
    resupply_window_hours: Literal[24] = 24


class SpatialReconcileQuotaErrorDto(BaseModel):
    """HTTP 401/403/429/503 error envelope matching SpatialReconcileQuotaErrorDto JSON Schema."""

    model_config = ConfigDict(extra="forbid")

    error_code: QuotaErrorCodeLiteral
    exhausted_service: ExhaustedServiceLiteral | None
    exhausted_scope: QuotaScopeLiteral | None
    retryable: bool
    resupply_window_hours: int | None


class GeminiSpatialDraft(BaseModel):
    """Internal structured output parsed from Gemini spatial generation."""

    model_config = ConfigDict(extra="ignore")

    reconciled_location: ReconciledLocation
    street_address: str | None = Field(default=None, max_length=300)
    confidence_score: float = Field(..., ge=0.0, le=1.0, allow_inf_nan=False)
    fallback_to_raw_gps: bool
    comparable_waypoints: list[ComparableWaypoint] = Field(
        default_factory=list,
        max_length=5,
    )
    heading_to_destination_deg: float | None = Field(
        default=None,
        ge=0.0,
        le=360.0,
        allow_inf_nan=False,
    )
    distance_to_destination_m: float | None = Field(
        default=None,
        ge=0.0,
        allow_inf_nan=False,
    )


class SpatialReconcileResponse(BaseModel):
    """HTTP 200 response contract for POST /v1/spatial/reconcile."""

    model_config = ConfigDict(extra="forbid")

    reconciled_location: ReconciledLocation
    street_address: str | None = Field(default=None, max_length=300)
    what3words: str | None = Field(default=None, max_length=120)
    confidence_score: float = Field(..., ge=0.0, le=1.0, allow_inf_nan=False)
    fallback_to_raw_gps: bool
    comparable_waypoints: list[ComparableWaypoint] = Field(
        default_factory=list,
        max_length=5,
    )
    heading_to_destination_deg: float | None = Field(
        default=None,
        ge=0.0,
        le=360.0,
        allow_inf_nan=False,
    )
    distance_to_destination_m: float | None = Field(
        default=None,
        ge=0.0,
        allow_inf_nan=False,
    )
    visual_frame_used: bool = False
    reconciliation_mode: ReconciliationModeLiteral = "RAW_GPS_FALLBACK"
    quota_status: QuotaStatusDto = Field(default_factory=QuotaStatusDto)
