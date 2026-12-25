"""Async OpenStreetMap Overpass API client with failover, backoff, remark logging & deduplication."""

from __future__ import annotations

import asyncio
import logging
import math
from collections.abc import Awaitable, Callable
from typing import Any

import httpx

from app.clients.http_pool import use_async_http_client
from app.geo import OsmCandidate, filter_and_rank_view_cone
from app.schemas import CameraOrientation, GpsRaw

logger = logging.getLogger("maya_spatial_edge.overpass")

_FALLBACK_OVERPASS_MIRRORS: tuple[str, ...] = (
    "https://overpass-api.de/api/interpreter",
    "https://overpass.kumi.systems/api/interpreter",
)
_METERS_PER_DEGREE_LAT = 111_320.0
_OVERPASS_TIMEOUT_SECONDS = 15
_OVERPASS_MAXSIZE_BYTES = 16_777_216
_RETRYABLE_REMARK_TOKENS: tuple[str, ...] = (
    "runtime error",
    "timed out",
    "timeout",
    "out of memory",
    "maxsize",
    "too busy",
    "rate limit",
    "quota",
)


class OverpassClient:
    """Queries OpenStreetMap via Overpass with failover, remark logging & request deduplication."""

    def __init__(
        self,
        overpass_url: str,
        user_agent: str,
        timeout_seconds: float = 16.0,
        radius_m: float = 150.0,
        half_cone_deg: float = 65.0,
        http_client: httpx.AsyncClient | None = None,
        fallback_mirrors: tuple[str, ...] | None = None,
        backoff_base_seconds: float = 0.4,
        max_backoff_seconds: float = 2.0,
        sleep_fn: Callable[[float], Awaitable[None]] = asyncio.sleep,
    ) -> None:
        self._overpass_url = overpass_url
        self._user_agent = user_agent
        self._timeout_seconds = timeout_seconds
        self._radius_m = radius_m
        self._half_cone_deg = half_cone_deg
        self._external_client = http_client
        self._fallback_mirrors = fallback_mirrors
        self._backoff_base_seconds = backoff_base_seconds
        self._max_backoff_seconds = max_backoff_seconds
        self._sleep = sleep_fn
        self._inflight: dict[str, asyncio.Future[dict[str, Any] | None]] = {}

    async def fetch_forward_candidates(
        self,
        gps_raw: GpsRaw,
        orientation: CameraOrientation,
    ) -> list[OsmCandidate]:
        """
        Fetches named OSM streets, buildings, and POIs within `radius_m` (default 150m)
        and ranks candidates aligned with `orientation.azimuth_deg`.

        Deduplicates concurrent in-flight queries for the same rounded coordinate bbox and
        degrades gracefully to an empty list on network errors, timeouts, or 5xx responses.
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
        dedupe_key = self._dedupe_key(gps_raw.latitude, gps_raw.longitude, effective_radius)
        payload = await self._query_deduplicated(
            dedupe_key=dedupe_key,
            query=query,
            headers=headers,
        )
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

    async def _query_deduplicated(
        self,
        dedupe_key: str,
        query: str,
        headers: dict[str, str],
    ) -> dict[str, Any] | None:
        existing = self._inflight.get(dedupe_key)
        if existing is not None:
            logger.info("overpass_request_deduplicated", extra={"event": "overpass_dedup"})
            return await asyncio.shield(existing)

        loop = asyncio.get_running_loop()
        future: asyncio.Future[dict[str, Any] | None] = loop.create_future()
        self._inflight[dedupe_key] = future
        try:
            result = await self._query_with_fallback(query=query, headers=headers)
            if not future.done():
                future.set_result(result)
            return result
        except BaseException as exc:
            if not future.done():
                future.set_exception(exc)
            raise
        finally:
            if self._inflight.get(dedupe_key) is future:
                del self._inflight[dedupe_key]

    def _resolve_mirror_urls(self) -> list[str]:
        urls = [self._overpass_url]
        mirrors = (
            self._fallback_mirrors
            if self._fallback_mirrors is not None
            else (_FALLBACK_OVERPASS_MIRRORS if self._external_client is None else ())
        )
        for mirror in mirrors:
            if mirror and mirror not in urls:
                urls.append(mirror)
        return urls

    async def _query_with_fallback(
        self,
        query: str,
        headers: dict[str, str],
    ) -> dict[str, Any] | None:
        urls = self._resolve_mirror_urls()
        last_exc: Exception | None = None

        for idx, url in enumerate(urls):
            try:
                status_code, data = await self._post_query(url=url, query=query, headers=headers)
                if not isinstance(data, dict) or "elements" not in data:
                    raise ValueError("Overpass response missing 'elements' array")
                remark = data.get("remark")
                if isinstance(remark, str) and remark.strip():
                    clean_remark = remark.strip()
                    logger.warning(
                        "overpass_response_remark",
                        extra={
                            "event": "overpass_response_remark",
                            "status_code": status_code,
                            "error_type": clean_remark[:180],
                        },
                    )
                    elements = data.get("elements")
                    if (not isinstance(elements, list) or len(elements) == 0) or self._is_retryable_remark(clean_remark):
                        raise ValueError(f"Overpass runtime remark: {clean_remark}")
                return data
            except (httpx.HTTPError, ValueError) as exc:
                last_exc = exc
                if idx < len(urls) - 1 and self._backoff_base_seconds > 0.0:
                    delay_s = min(
                        self._backoff_base_seconds * (2 ** idx),
                        self._max_backoff_seconds,
                    )
                    await self._sleep(delay_s)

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
    ) -> tuple[int, dict[str, Any]]:
        timeout = httpx.Timeout(self._timeout_seconds)
        async with use_async_http_client(self._external_client, timeout) as client:
            response = await client.post(
                url,
                data={"data": query},
                headers=headers,
                timeout=timeout,
            )
            logger.info(
                "overpass_http_response",
                extra={"event": "overpass_http_response", "status_code": response.status_code},
            )
            response.raise_for_status()
            return response.status_code, response.json()

    @staticmethod
    def _is_retryable_remark(remark: str) -> bool:
        lower = remark.lower()
        return any(token in lower for token in _RETRYABLE_REMARK_TOKENS)

    @staticmethod
    def _dedupe_key(lat: float, lon: float, radius_m: float) -> str:
        return f"{round(lat, 4)}:{round(lon, 4)}:{int(round(radius_m))}"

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
            f"[out:json][timeout:{_OVERPASS_TIMEOUT_SECONDS}]"
            f"[maxsize:{_OVERPASS_MAXSIZE_BYTES}];("
            f'node["name"]({bbox});'
            f'way["name"]({bbox});'
            ");out center;"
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
