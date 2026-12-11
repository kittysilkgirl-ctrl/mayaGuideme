"""Strict Pydantic v2 wire schemas matching the Shared API Contract."""

from __future__ import annotations

from pydantic import BaseModel, ConfigDict, Field, field_validator


class HealthResponse(BaseModel):
    """Health check response payload for GET /healthz."""

    model_config = ConfigDict(extra="forbid")

    status: str = "ok"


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


class SpatialReconcileResponse(BaseModel):
    """Response contract for POST /v1/spatial/reconcile."""

    model_config = ConfigDict(extra="forbid")

    reconciled_location: ReconciledLocation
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
