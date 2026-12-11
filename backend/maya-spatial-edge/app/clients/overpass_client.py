"""Async OpenStreetMap Overpass API client with indexed bbox query & 150m view-cone ranking."""

from __future__ import annotations

import logging
import math
from typing import Any

import httpx

from app.geo import OsmCandidate, filter_and_rank_view_cone
from app.schemas import CameraOrientation, GpsRaw

logger = logging.getLogger("maya_spatial_edge.overpass")

_FALLBACK_OVERPASS_MIRROR = "https://overpass-api.de/api/interpreter"
_METERS_PER_DEGREE_LAT = 111_320.0


class OverpassClient:
    """Queries OpenStreetMap via Overpass for nearby streets, buildings, and POIs."""

    def __init__(
        self,
        overpass_url: str,
        user_agent: str,
        timeout_seconds: float = 6.0,
        radius_m: float = 150.0,
        half_cone_deg: float = 65.0,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self._overpass_url = overpass_url
        self._user_agent = user_agent
        self._timeout_seconds = timeout_seconds
        self._radius_m = radius_m
        self._half_cone_deg = half_cone_deg
        self._external_client = http_client

    async def fetch_forward_candidates(
        self,
        gps_raw: GpsRaw,
        orientation: CameraOrientation,
    ) -> list[OsmCandidate]:
        """
        Fetches named OSM streets, buildings, and POIs within `radius_m` (default 150m)
        and ranks candidates aligned with `orientation.azimuth_deg`.

        Degrades gracefully to an empty list on network errors, timeouts, or 5xx responses.
        """
        effective_radius = min(max(self._radius_m, float(gps_raw.accuracy_m)), 200.0)
        query = self._build_query(
            lat=gps_raw.latitude,
            lon=gps_raw.longitude,
            radius_m=effective_radius,
        )
        headers = {
            "User-Agent": self._user_agent,
            "Accept": "application/json",
        }

        payload = await self._query_with_fallback(query=query, headers=headers)
        if payload is None:
            return []

        raw_features = self._extract_named_features(payload)
        return filter_and_rank_view_cone(
            origin_lat=gps_raw.latitude,
            origin_lon=gps_raw.longitude,
            azimuth_deg=orientation.azimuth_deg,
            raw_features=raw_features,
            radius_m=self._radius_m,
            half_cone_deg=self._half_cone_deg,
        )

    async def _query_with_fallback(
        self,
        query: str,
        headers: dict[str, str],
    ) -> dict[str, Any] | None:
        urls = [self._overpass_url]
        if (
            self._external_client is None
            and self._overpass_url != _FALLBACK_OVERPASS_MIRROR
        ):
            urls.append(_FALLBACK_OVERPASS_MIRROR)

        last_exc: Exception | None = None
        for url in urls:
            try:
                data = await self._post_query(url=url, query=query, headers=headers)
                if not isinstance(data, dict) or "elements" not in data:
                    raise ValueError("Overpass response missing 'elements' array")
                return data
            except (httpx.HTTPError, ValueError) as exc:
                last_exc = exc

        if last_exc is not None:
            logger.warning(
                "overpass_degraded",
                extra={"error_type": type(last_exc).__name__},
            )
        return None

    async def _post_query(
        self,
        url: str,
        query: str,
        headers: dict[str, str],
    ) -> dict[str, Any]:
        timeout = httpx.Timeout(self._timeout_seconds)
        if self._external_client is not None:
            response = await self._external_client.post(
                url,
                data={"data": query},
                headers=headers,
                timeout=timeout,
            )
            response.raise_for_status()
            return response.json()

        async with httpx.AsyncClient(timeout=timeout) as client:
            response = await client.post(
                url,
                data={"data": query},
                headers=headers,
            )
            response.raise_for_status()
            return response.json()

    @staticmethod
    def _build_query(lat: float, lon: float, radius_m: float) -> str:
        d_lat = radius_m / _METERS_PER_DEGREE_LAT
        cos_lat = max(math.cos(math.radians(lat)), 1e-4)
        d_lon = radius_m / (_METERS_PER_DEGREE_LAT * cos_lat)
        south = max(-90.0, lat - d_lat)
        north = min(90.0, lat + d_lat)
        west = max(-180.0, lon - d_lon)
        east = min(180.0, lon + d_lon)
        bbox = f"{south:.6f},{west:.6f},{north:.6f},{east:.6f}"
        return (
            "[out:json][timeout:6];("
            f'node["name"]({bbox});'
            f'way["name"]({bbox});'
            ");out center 50;"
        )

    @staticmethod
    def _extract_named_features(
        payload: dict[str, Any],
    ) -> list[tuple[str, str, str, float, float]]:
        elements = payload.get("elements")
        if not isinstance(elements, list):
            return []

        results: list[tuple[str, str, str, float, float]] = []
        for elem in elements:
            if not isinstance(elem, dict):
                continue
            tags = elem.get("tags")
            if not isinstance(tags, dict):
                continue
            name = tags.get("name")
            if not isinstance(name, str) or not name.strip():
                continue

            lat, lon = OverpassClient._extract_coordinates(elem)
            if lat is None or lon is None:
                continue
            if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
                continue

            category = OverpassClient._classify_tags(tags)
            osm_id = f"{elem.get('type', 'elem')}/{elem.get('id', '0')}"
            results.append((osm_id, name.strip(), category, lat, lon))
        return results

    @staticmethod
    def _extract_coordinates(elem: dict[str, Any]) -> tuple[float | None, float | None]:
        if "lat" in elem and "lon" in elem:
            try:
                return float(elem["lat"]), float(elem["lon"])
            except (TypeError, ValueError):
                return None, None
        center = elem.get("center")
        if isinstance(center, dict) and "lat" in center and "lon" in center:
            try:
                return float(center["lat"]), float(center["lon"])
            except (TypeError, ValueError):
                return None, None
        return None, None

    @staticmethod
    def _classify_tags(tags: dict[str, Any]) -> str:
        for key in ("amenity", "shop", "tourism", "historic", "public_transport", "railway"):
            val = tags.get(key)
            if isinstance(val, str) and val.strip():
                return f"{key}:{val.strip()}"
        if "highway" in tags:
            return f"street:{tags['highway']}"
        if "building" in tags:
            b_val = tags["building"]
            return "building" if b_val == "yes" else f"building:{b_val}"
        return "poi"
