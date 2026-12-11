"""Pytest unit suite covering schemas, 150m view-cone math, Overpass/Gemini mocks, and Bearer auth."""

from __future__ import annotations

import base64
from types import SimpleNamespace
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient

from app.clients.gemini_client import GeminiSpatialClient
from app.clients.overpass_client import OverpassClient
from app.config import Settings, get_settings
from app.geo import filter_and_rank_view_cone, haversine_distance_m, initial_bearing_deg
from app.main import build_reconciliation_service, create_app
from app.schemas import (
    ComparableWaypoint,
    ReconciledLocation,
    SpatialReconcileResponse,
)
from app.services.reconciliation_service import ReconciliationService

TEST_EDGE_KEY = "test-edge-bearer-secret-123"


def _sample_request_body(
    image_b64: str | None = None,
    with_target: bool = True,
) -> dict[str, Any]:
    return {
        "capture_epoch_ms": 1_733_880_000_000,
        "image_768_highpass_base64": image_b64,
        "gps_raw": {
            "latitude": 51.75200,
            "longitude": -1.25770,
            "accuracy_m": 12.5,
            "altitude_m": 64.0,
            "speed_mps": 1.2,
        },
        "camera_orientation": {
            "azimuth_deg": 0.0,  # Looking due North
            "pitch_deg": -3.0,
            "roll_deg": 0.5,
        },
        "network_link": {
            "transport_type": "WIFI",
            "signal_strength_dbm": -61,
        },
        "navigation_target": (
            {
                "latitude": 51.75400,
                "longitude": -1.25770,
                "label": "Broad Street",
            }
            if with_target
            else None
        ),
    }


def _sample_overpass_json() -> dict[str, Any]:
    return {
        "elements": [
            # ~55m due North (inside forward cone)
            {
                "type": "node",
                "id": 101,
                "lat": 51.75250,
                "lon": -1.25770,
                "tags": {"name": "Radcliffe Camera", "tourism": "attraction"},
            },
            # ~90m NNE (inside forward cone)
            {
                "type": "way",
                "id": 102,
                "center": {"lat": 51.75280, "lon": -1.25740},
                "tags": {"name": "Catte Street", "highway": "pedestrian"},
            },
            # ~95m due South (behind camera -> outside forward 65-deg half-cone!)
            {
                "type": "node",
                "id": 103,
                "lat": 51.75110,
                "lon": -1.25770,
                "tags": {"name": "Christ Church Meadow Gate", "tourism": "attraction"},
            },
            # ~350m away (outside 150m radius!)
            {
                "type": "node",
                "id": 104,
                "lat": 51.75520,
                "lon": -1.25770,
                "tags": {"name": "Far North Museum", "tourism": "museum"},
            },
        ]
    }


class _FakeGenAiModels:
    def __init__(self, responder):  # type: ignore[no-untyped-def]
        self._responder = responder
        self.calls: list[dict[str, Any]] = []

    def generate_content(self, *, model: str, contents: Any, config: Any) -> Any:
        self.calls.append({"model": model, "contents": contents, "config": config})
        return self._responder(contents)


class _FakeGenAiClient:
    def __init__(self, responder):  # type: ignore[no-untyped-def]
        self.models = _FakeGenAiModels(responder)


def test_healthz_returns_200_ok() -> None:
    app = create_app()
    client = TestClient(app)
    res = client.get("/healthz")
    assert res.status_code == 200
    assert res.json() == {"status": "ok"}


def test_auth_rejects_missing_or_invalid_bearer_token() -> None:
    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(
        EDGE_API_KEY=TEST_EDGE_KEY,
        GEMINI_API_KEY="AQ.FakeEnterpriseKey",
    )
    client = TestClient(app)

    missing = client.post("/v1/spatial/reconcile", json=_sample_request_body())
    wrong_scheme = client.post(
        "/v1/spatial/reconcile",
        headers={"Authorization": f"Basic {TEST_EDGE_KEY}"},
        json=_sample_request_body(),
    )
    wrong_key = client.post(
        "/v1/spatial/reconcile",
        headers={"Authorization": "Bearer wrong-secret"},
        json=_sample_request_body(),
    )

    assert missing.status_code == 401
    assert wrong_scheme.status_code == 401
    assert wrong_key.status_code == 401


def test_150m_forward_view_cone_filtering_and_bearing_math() -> None:
    origin_lat, origin_lon = 51.75200, -1.25770
    north_dist = haversine_distance_m(origin_lat, origin_lon, 51.75250, -1.25770)
    north_bearing = initial_bearing_deg(origin_lat, origin_lon, 51.75250, -1.25770)
    assert 50.0 < north_dist < 60.0
    assert north_bearing < 1.0 or north_bearing > 359.0

    raw_features = [
        ("node/1", "Ahead Landmark", "poi", 51.75260, -1.25770),     # ~67m North (0 deg)
        ("node/2", "Behind Landmark", "poi", 51.75100, -1.25770),    # ~111m South (180 deg)
        ("node/3", "Too Far Ahead", "poi", 51.75450, -1.25770),      # ~278m North (> 150m)
        ("way/4", "Underfoot Street", "street", 51.75192, -1.25770), # ~9m South (underfoot)
    ]

    ranked = filter_and_rank_view_cone(
        origin_lat=origin_lat,
        origin_lon=origin_lon,
        azimuth_deg=0.0,
        raw_features=raw_features,
        radius_m=150.0,
        half_cone_deg=65.0,
    )
    names = [c.name for c in ranked]
    assert "Ahead Landmark" in names
    assert "Underfoot Street" in names
    assert "Behind Landmark" not in names
    assert "Too Far Ahead" not in names


def test_with_photo_reconcile_triangulates_and_grounds_waypoints() -> None:
    transport = httpx.MockTransport(
        lambda req: httpx.Response(200, json=_sample_overpass_json())
    )
    overpass = OverpassClient(
        overpass_url="https://overpass.example/api/interpreter",
        user_agent="test-agent",
        http_client=httpx.AsyncClient(transport=transport),
    )

    def _fake_gemini_responder(contents: Any) -> Any:
        # Confirm multimodal call includes text prompt + JPEG image part
        parts = contents[0].parts
        assert len(parts) == 2
        structured = SpatialReconcileResponse(
            reconciled_location=ReconciledLocation(
                latitude=51.75212,
                longitude=-1.25768,
                accuracy_m=4.5,
            ),
            confidence_score=0.91,
            fallback_to_raw_gps=False,
            comparable_waypoints=[
                ComparableWaypoint(
                    name="Radcliffe Camera",
                    category="tourism:attraction",
                    latitude=51.75250,
                    longitude=-1.25770,
                    distance_m=42.0,
                    bearing_deg=0.0,
                ),
                # Hallucinated POI should be stripped because it is absent from Overpass!
                ComparableWaypoint(
                    name="Invented Cafe",
                    category="amenity:cafe",
                    latitude=51.75220,
                    longitude=-1.25760,
                    distance_m=10.0,
                    bearing_deg=15.0,
                ),
            ],
            heading_to_destination_deg=None,
            distance_to_destination_m=None,
        )
        return SimpleNamespace(text=structured.model_dump_json(), parsed=structured)

    fake_genai = _FakeGenAiClient(_fake_gemini_responder)
    gemini = GeminiSpatialClient(api_key="AQ.TestKey", genai_client=fake_genai)
    service = ReconciliationService(overpass_client=overpass, gemini_client=gemini)

    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(EDGE_API_KEY=TEST_EDGE_KEY)
    app.dependency_overrides[build_reconciliation_service] = lambda: service
    client = TestClient(app)

    fake_jpeg_b64 = base64.b64encode(b"\xff\xd8\xff\xe0test-jpeg").decode("ascii")
    res = client.post(
        "/v1/spatial/reconcile",
        headers={"Authorization": f"Bearer {TEST_EDGE_KEY}"},
        json=_sample_request_body(image_b64=fake_jpeg_b64, with_target=True),
    )

    assert res.status_code == 200
    body = res.json()
    assert body["fallback_to_raw_gps"] is False
    assert body["confidence_score"] == pytest.approx(0.91)
    assert body["reconciled_location"]["latitude"] == pytest.approx(51.75212)
    # Only grounded Overpass waypoints survive; hallucinated POI was stripped
    wp_names = [w["name"] for w in body["comparable_waypoints"]]
    assert wp_names == ["Radcliffe Camera"]
    assert "Christ Church Meadow Gate" not in wp_names
    # Deterministic destination vector computed to Broad Street due North
    assert body["distance_to_destination_m"] > 180.0
    assert body["heading_to_destination_deg"] is not None


def test_no_photo_mode_reconciles_cleanly_with_null_image() -> None:
    transport = httpx.MockTransport(
        lambda req: httpx.Response(200, json=_sample_overpass_json())
    )
    overpass = OverpassClient(
        overpass_url="https://overpass.example/api/interpreter",
        user_agent="test-agent",
        http_client=httpx.AsyncClient(transport=transport),
    )

    def _fake_gemini_responder(contents: Any) -> Any:
        # Confirm no-photo mode sends ONLY the text part (zero image bytes)
        parts = contents[0].parts
        assert len(parts) == 1
        structured = SpatialReconcileResponse(
            reconciled_location=ReconciledLocation(
                latitude=51.75205,
                longitude=-1.25770,
                accuracy_m=9.0,
            ),
            confidence_score=0.76,
            fallback_to_raw_gps=False,
            comparable_waypoints=[
                ComparableWaypoint(
                    name="Radcliffe Camera",
                    category="tourism:attraction",
                    latitude=51.75250,
                    longitude=-1.25770,
                    distance_m=50.0,
                    bearing_deg=0.0,
                ),
                ComparableWaypoint(
                    name="Catte Street",
                    category="street:pedestrian",
                    latitude=51.75280,
                    longitude=-1.25740,
                    distance_m=85.0,
                    bearing_deg=14.0,
                ),
            ],
        )
        return SimpleNamespace(text=structured.model_dump_json(), parsed=structured)

    gemini = GeminiSpatialClient(
        api_key="AQ.TestKey",
        genai_client=_FakeGenAiClient(_fake_gemini_responder),
    )
    service = ReconciliationService(overpass_client=overpass, gemini_client=gemini)

    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(EDGE_API_KEY=TEST_EDGE_KEY)
    app.dependency_overrides[build_reconciliation_service] = lambda: service
    client = TestClient(app)

    res = client.post(
        "/v1/spatial/reconcile",
        headers={"Authorization": f"Bearer {TEST_EDGE_KEY}"},
        json=_sample_request_body(image_b64=None, with_target=False),
    )

    assert res.status_code == 200
    body = res.json()
    assert body["fallback_to_raw_gps"] is False
    assert [w["name"] for w in body["comparable_waypoints"]] == [
        "Radcliffe Camera",
        "Catte Street",
    ]
    assert body["heading_to_destination_deg"] is None
    assert body["distance_to_destination_m"] is None


def test_overpass_timeout_in_no_photo_mode_falls_back_to_raw_gps_gracefully() -> None:
    def _timeout_handler(req: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("Overpass timed out", request=req)

    overpass = OverpassClient(
        overpass_url="https://overpass.example/api/interpreter",
        user_agent="test-agent",
        http_client=httpx.AsyncClient(transport=httpx.MockTransport(_timeout_handler)),
    )
    # Gemini should not even need to fail the request when Overpass times out in no-photo mode
    gemini = GeminiSpatialClient(
        api_key="AQ.TestKey",
        genai_client=_FakeGenAiClient(lambda _: (_ for _ in ()).throw(RuntimeError("boom"))),
    )
    service = ReconciliationService(overpass_client=overpass, gemini_client=gemini)

    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(EDGE_API_KEY=TEST_EDGE_KEY)
    app.dependency_overrides[build_reconciliation_service] = lambda: service
    client = TestClient(app)

    res = client.post(
        "/v1/spatial/reconcile",
        headers={"Authorization": f"Bearer {TEST_EDGE_KEY}"},
        json=_sample_request_body(image_b64=None, with_target=True),
    )

    assert res.status_code == 200
    body = res.json()
    assert body["fallback_to_raw_gps"] is True
    assert body["reconciled_location"]["latitude"] == pytest.approx(51.75200)
    assert body["reconciled_location"]["longitude"] == pytest.approx(-1.25770)
    assert body["comparable_waypoints"] == []
    assert body["distance_to_destination_m"] is not None


def test_gemini_error_or_wild_drift_clamps_safely_to_raw_gps() -> None:
    transport = httpx.MockTransport(
        lambda req: httpx.Response(200, json=_sample_overpass_json())
    )
    overpass = OverpassClient(
        overpass_url="https://overpass.example/api/interpreter",
        user_agent="test-agent",
        http_client=httpx.AsyncClient(transport=transport),
    )

    def _drifted_gemini_responder(_contents: Any) -> Any:
        # Attempt to hallucinate coordinates 50km away in London
        drifted = SpatialReconcileResponse(
            reconciled_location=ReconciledLocation(
                latitude=51.50740,
                longitude=-0.12780,
                accuracy_m=3.0,
            ),
            confidence_score=0.95,
            fallback_to_raw_gps=False,
            comparable_waypoints=[],
        )
        return SimpleNamespace(text=drifted.model_dump_json(), parsed=drifted)

    gemini = GeminiSpatialClient(
        api_key="AQ.TestKey",
        genai_client=_FakeGenAiClient(_drifted_gemini_responder),
    )
    service = ReconciliationService(overpass_client=overpass, gemini_client=gemini)

    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(EDGE_API_KEY=TEST_EDGE_KEY)
    app.dependency_overrides[build_reconciliation_service] = lambda: service
    client = TestClient(app)

    fake_jpeg_b64 = base64.b64encode(b"\xff\xd8\xff\xe0photo").decode("ascii")
    res = client.post(
        "/v1/spatial/reconcile",
        headers={"Authorization": f"Bearer {TEST_EDGE_KEY}"},
        json=_sample_request_body(image_b64=fake_jpeg_b64, with_target=False),
    )

    assert res.status_code == 200
    body = res.json()
    assert body["fallback_to_raw_gps"] is True
    assert body["reconciled_location"]["latitude"] == pytest.approx(51.75200)
    assert body["reconciled_location"]["longitude"] == pytest.approx(-1.25770)
    # Still preserves real Overpass forward-cone waypoints!
    assert len(body["comparable_waypoints"]) == 2

