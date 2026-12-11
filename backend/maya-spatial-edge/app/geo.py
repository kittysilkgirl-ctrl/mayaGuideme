"""Deterministic WGS84 geospatial math and 150m forward view-cone candidate ranking."""

from __future__ import annotations

import math
from dataclasses import dataclass

EARTH_RADIUS_M = 6_371_000.0


@dataclass(frozen=True)
class OsmCandidate:
    """Normalized OpenStreetMap feature within the search radius."""

    osm_id: str
    name: str
    category: str
    latitude: float
    longitude: float
    distance_m: float
    bearing_deg: float
    angular_offset_deg: float


def haversine_distance_m(
    lat1: float,
    lon1: float,
    lat2: float,
    lon2: float,
) -> float:
    """Computes great-circle distance in meters between two WGS84 coordinates."""
    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    d_phi = math.radians(lat2 - lat1)
    d_lambda = math.radians(lon2 - lon1)

    sin_half_phi = math.sin(d_phi / 2.0)
    sin_half_lambda = math.sin(d_lambda / 2.0)
    a = (
        sin_half_phi * sin_half_phi
        + math.cos(phi1) * math.cos(phi2) * sin_half_lambda * sin_half_lambda
    )
    clamped = min(1.0, max(0.0, a))
    return 2.0 * EARTH_RADIUS_M * math.atan2(math.sqrt(clamped), math.sqrt(1.0 - clamped))


def initial_bearing_deg(
    lat1: float,
    lon1: float,
    lat2: float,
    lon2: float,
) -> float:
    """Computes forward azimuth in degrees [0.0, 360.0) from (lat1, lon1) to (lat2, lon2)."""
    if abs(lat1 - lat2) < 1e-12 and abs(lon1 - lon2) < 1e-12:
        return 0.0

    phi1 = math.radians(lat1)
    phi2 = math.radians(lat2)
    d_lambda = math.radians(lon2 - lon1)

    y = math.sin(d_lambda) * math.cos(phi2)
    x = math.cos(phi1) * math.sin(phi2) - math.sin(phi1) * math.cos(phi2) * math.cos(d_lambda)
    theta = math.degrees(math.atan2(y, x))
    return (theta + 360.0) % 360.0


def angular_difference_deg(angle_a_deg: float, angle_b_deg: float) -> float:
    """Returns minimal unsigned angular separation in [0.0, 180.0] degrees."""
    diff = abs((angle_a_deg - angle_b_deg) % 360.0)
    return 360.0 - diff if diff > 180.0 else diff


def filter_and_rank_view_cone(
    origin_lat: float,
    origin_lon: float,
    azimuth_deg: float,
    raw_features: list[tuple[str, str, str, float, float]],
    radius_m: float = 150.0,
    half_cone_deg: float = 65.0,
    immediate_proximity_m: float = 18.0,
    max_candidates: int = 20,
) -> list[OsmCandidate]:
    """
    Deterministically filters and ranks OSM features inside the forward 150m view cone
    aligned with `azimuth_deg`.

    Features directly underfoot (`<= immediate_proximity_m`, e.g. the street or building
    the pedestrian is standing right next to) are also retained so tight urban canyons
    remain grounded even when azimuth jitter occurs.
    """
    candidates: list[OsmCandidate] = []
    seen_keys: set[tuple[str, str]] = set()

    for osm_id, name, category, feat_lat, feat_lon in raw_features:
        clean_name = name.strip()
        if not clean_name:
            continue
        dedupe_key = (clean_name.lower(), category.lower())
        if dedupe_key in seen_keys:
            continue

        dist_m = haversine_distance_m(origin_lat, origin_lon, feat_lat, feat_lon)
        if dist_m > radius_m:
            continue

        bearing = initial_bearing_deg(origin_lat, origin_lon, feat_lat, feat_lon)
        ang_offset = angular_difference_deg(azimuth_deg, bearing)

        if ang_offset <= half_cone_deg or dist_m <= immediate_proximity_m:
            seen_keys.add(dedupe_key)
            candidates.append(
                OsmCandidate(
                    osm_id=osm_id,
                    name=clean_name,
                    category=category,
                    latitude=feat_lat,
                    longitude=feat_lon,
                    distance_m=round(dist_m, 2),
                    bearing_deg=round(bearing, 2),
                    angular_offset_deg=round(ang_offset, 2),
                )
            )

    # Sort primarily by alignment inside the forward cone + proximity score.
    candidates.sort(key=lambda c: (c.angular_offset_deg * 0.8 + c.distance_m * 0.4, c.name))
    return candidates[:max_candidates]
