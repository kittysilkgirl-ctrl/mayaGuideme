"""Pytest suite for Overpass stall fixes: query bounds, remark failover, backoff & deduplication."""

from __future__ import annotations

import asyncio
import logging
from urllib.parse import parse_qs

import httpx
import pytest

from app.clients.overpass_client import OverpassClient
from app.schemas import CameraOrientation, GpsRaw


def _gps() -> GpsRaw:
    return GpsRaw(latitude=51.75200, longitude=-1.25770, accuracy_m=12.0)


def _orientation() -> CameraOrientation:
    return CameraOrientation(azimuth_deg=0.0, pitch_deg=0.0, roll_deg=0.0)


def _valid_overpass_json() -> dict[str, object]:
    return {
        "elements": [
            {
                "type": "node",
                "id": 101,
                "lat": 51.75250,
                "lon": -1.25770,
                "tags": {"name": "Radcliffe Camera", "tourism": "attraction"},
            }
        ]
    }


def test_overpass_query_uses_timeout_15_maxsize_16mb_out_center_and_explicit_user_agent() -> None:
    captured_headers: dict[str, str] = {}
    captured_query = ""

    def _handler(request: httpx.Request) -> httpx.Response:
        nonlocal captured_query
        captured_headers.update(dict(request.headers))
        form = parse_qs(request.content.decode("utf-8"))
        captured_query = form["data"][0]
        return httpx.Response(200, json=_valid_overpass_json())

    async def _run() -> None:
        client = OverpassClient(
            overpass_url="https://mirror1.example/api/interpreter",
            user_agent="MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)",
            http_client=httpx.AsyncClient(transport=httpx.MockTransport(_handler)),
        )
        candidates = await client.fetch_forward_candidates(_gps(), _orientation())
        assert len(candidates) == 1
        assert candidates[0].name == "Radcliffe Camera"

    asyncio.run(_run())
    assert captured_headers["user-agent"] == "MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)"
    assert captured_query.startswith("[out:json][timeout:15][maxsize:16777216];")
    assert captured_query.endswith("out center;")


def test_overpass_logs_status_and_remark_and_fails_over_with_exponential_backoff(
    caplog: pytest.LogCaptureFixture,
) -> None:
    urls_called: list[str] = []
    delays: list[float] = []

    def _handler(request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        urls_called.append(url)
        if url == "https://mirror1.example/api/interpreter":
            return httpx.Response(
                200,
                json={
                    "remark": "runtime error: Query timed out in around at line 1 after 16 seconds.",
                    "elements": [],
                },
            )
        if url == "https://mirror2.example/api/interpreter":
            return httpx.Response(429, text="Too Many Requests")
        return httpx.Response(200, json=_valid_overpass_json())

    async def _fake_sleep(seconds: float) -> None:
        delays.append(seconds)

    async def _run() -> None:
        client = OverpassClient(
            overpass_url="https://mirror1.example/api/interpreter",
            user_agent="MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)",
            http_client=httpx.AsyncClient(transport=httpx.MockTransport(_handler)),
            fallback_mirrors=(
                "https://mirror2.example/api/interpreter",
                "https://mirror3.example/api/interpreter",
            ),
            backoff_base_seconds=0.4,
            sleep_fn=_fake_sleep,
        )
        overpass_logger = logging.getLogger("maya_spatial_edge.overpass")
        overpass_logger.addHandler(caplog.handler)
        try:
            with caplog.at_level(logging.INFO, logger="maya_spatial_edge.overpass"):
                candidates = await client.fetch_forward_candidates(_gps(), _orientation())
        finally:
            overpass_logger.removeHandler(caplog.handler)
        assert len(candidates) == 1
        assert candidates[0].name == "Radcliffe Camera"

    asyncio.run(_run())
    assert urls_called == [
        "https://mirror1.example/api/interpreter",
        "https://mirror2.example/api/interpreter",
        "https://mirror3.example/api/interpreter",
    ]
    assert delays == [pytest.approx(0.4), pytest.approx(0.8)]
    assert any(r.getMessage() == "overpass_response_remark" for r in caplog.records)
    assert any(r.getMessage() == "overpass_http_response" for r in caplog.records)


def test_overpass_deduplicates_concurrent_inflight_requests() -> None:
    call_count = 0

    async def _handler(_request: httpx.Request) -> httpx.Response:
        nonlocal call_count
        call_count += 1
        await asyncio.sleep(0.05)
        return httpx.Response(200, json=_valid_overpass_json())

    async def _run() -> None:
        client = OverpassClient(
            overpass_url="https://mirror1.example/api/interpreter",
            user_agent="MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)",
            http_client=httpx.AsyncClient(transport=httpx.MockTransport(_handler)),
        )
        results = await asyncio.gather(
            client.fetch_forward_candidates(_gps(), _orientation()),
            client.fetch_forward_candidates(_gps(), _orientation()),
            client.fetch_forward_candidates(_gps(), _orientation()),
        )
        assert all(len(r) == 1 for r in results)

    asyncio.run(_run())
    assert call_count == 1
