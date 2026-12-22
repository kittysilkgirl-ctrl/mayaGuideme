"""Pytest BDD and unit suite for maya-spatial-edge mapped to pre-launch-free-keys-byok-and-release-branch.yaml."""

from __future__ import annotations

import base64
import io
import logging
from types import SimpleNamespace
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient
from google.genai import errors as genai_errors

from app.clients.gemini_client import GeminiSpatialClient
from app.clients.overpass_client import OverpassClient
from app.clients.what3words_client import What3WordsClient
from app.config import Settings, get_settings
from app.geo import filter_and_rank_view_cone, haversine_distance_m, initial_bearing_deg
from app.main import StructuredJsonFormatter, build_reconciliation_service, create_app
from app.schemas import (
    ComparableWaypoint,
    GeminiSpatialDraft,
    ReconciledLocation,
)
from app.services.rate_limiter import ChannelBucketLimits, SharedPoolRateLimiter
from app.services.reconciliation_service import ReconciliationService

STUB_SHARED_GEMINI_KEY = "stub-shared-gemini-free-tier-key"
STUB_SHARED_W3W_KEY = "stub-shared-w3w-free-tier-key"
STUB_USER_GEMINI_KEY = "stub-personal-user-gemini-byok"
STUB_USER_W3W_KEY = "stub-personal-user-w3w-byok"
DEFAULT_INSTALL_ID = "11111111-2222-4333-8444-555555555555"
DEFAULT_CORRELATION_ID = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"


def _required_headers(
    install_id: str = DEFAULT_INSTALL_ID,
    correlation_id: str = DEFAULT_CORRELATION_ID,
    consent_granted: str = "true",
    gemini_byok: str | None = None,
    w3w_byok: str | None = None,
) -> dict[str, str]:
    headers = {
        "X-Consent-Granted": consent_granted,
        "X-Correlation-ID": correlation_id,
        "X-Maya-Install-Id": install_id,
    }
    if gemini_byok is not None:
        headers["X-Gemini-Api-Key"] = gemini_byok
    if w3w_byok is not None:
        headers["X-What3Words-Api-Key"] = w3w_byok
    return headers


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
            "azimuth_deg": 0.0,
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
            {
                "type": "node",
                "id": 101,
                "lat": 51.75250,
                "lon": -1.25770,
                "tags": {"name": "Radcliffe Camera", "tourism": "attraction"},
            },
            {
                "type": "way",
                "id": 102,
                "center": {"lat": 51.75280, "lon": -1.25740},
                "tags": {"name": "Catte Street", "highway": "pedestrian"},
            },
            {
                "type": "node",
                "id": 103,
                "lat": 51.75110,
                "lon": -1.25770,
                "tags": {"name": "Christ Church Meadow Gate", "tourism": "attraction"},
            },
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


def _make_overpass_client(handler=None) -> OverpassClient:  # type: ignore[no-untyped-def]
    transport = httpx.MockTransport(
        handler or (lambda _req: httpx.Response(200, json=_sample_overpass_json()))
    )
    return OverpassClient(
        overpass_url="https://overpass.example/api/interpreter",
        user_agent="MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)",
        http_client=httpx.AsyncClient(transport=transport),
    )


def _default_gemini_draft(
    lat: float = 51.75212,
    lon: float = -1.25768,
    street_address: str | None = "Catte Street",
) -> GeminiSpatialDraft:
    return GeminiSpatialDraft(
        reconciled_location=ReconciledLocation(
            latitude=lat,
            longitude=lon,
            accuracy_m=4.5,
        ),
        street_address=street_address,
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


def _make_test_app_with_service(
    service: ReconciliationService,
    max_body_bytes: int = 262_144,
) -> TestClient:
    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(
        GEMINI_FREE_TIER_API_KEY=STUB_SHARED_GEMINI_KEY,
        WHAT3WORDS_FREE_TIER_API_KEY=STUB_SHARED_W3W_KEY,
        MAX_REQUEST_BODY_BYTES=max_body_bytes,
    )
    app.dependency_overrides[build_reconciliation_service] = lambda: service
    return TestClient(app)


# ==============================================================================
# Mandatory YAML BDD Test Matrix (Scenarios 1, 2, 4, 6, 10, 11)
# ==============================================================================


def test_shared_free_tier_happy_path_returns_200_and_healthy_quota_status() -> None:
    """
    Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 1
    (out-of-the-box-free-tier-reconcile-zero-apk-secrets).
    """
    # Given: server-side shared free-tier Gemini and what3words keys are active,
    # and the client sends zero Authorization or BYOK headers
    captured_w3w_headers: list[dict[str, str]] = []
    captured_w3w_urls: list[str] = []

    def _w3w_handler(req: httpx.Request) -> httpx.Response:
        captured_w3w_headers.append(dict(req.headers))
        captured_w3w_urls.append(str(req.url))
        return httpx.Response(200, json={"words": "filled.count.soap"})

    w3w_client = What3WordsClient(
        http_client=httpx.AsyncClient(transport=httpx.MockTransport(_w3w_handler))
    )
    draft = _default_gemini_draft()
    gemini = GeminiSpatialClient(
        api_key=STUB_SHARED_GEMINI_KEY,
        genai_client=_FakeGenAiClient(
            lambda _c: SimpleNamespace(text=draft.model_dump_json(), parsed=draft)
        ),
    )
    limiter = SharedPoolRateLimiter()
    service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=gemini,
        what3words_client=w3w_client,
        rate_limiter=limiter,
        shared_gemini_api_key=STUB_SHARED_GEMINI_KEY,
        shared_what3words_api_key=STUB_SHARED_W3W_KEY,
        edge_free_tier_enabled=True,
    )
    client = _make_test_app_with_service(service)

    # When: POST /v1/spatial/reconcile is invoked with X-Consent-Granted, X-Correlation-ID, X-Maya-Install-Id
    res = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(image_b64=None, with_target=True),
    )

    # Then: HTTP 200 is returned with reconciled coordinates, street_address, what3words, and healthy quota_status
    assert res.status_code == 200
    body = res.json()
    assert body["reconciled_location"]["latitude"] == pytest.approx(51.75212)
    assert body["reconciled_location"]["longitude"] == pytest.approx(-1.25768)
    assert body["street_address"] == "Catte Street"
    assert body["what3words"] == "///filled.count.soap"
    assert body["visual_frame_used"] is False
    assert body["reconciliation_mode"] == "GPS_AND_OSM_ONLY"
    assert body["quota_status"] == {
        "gemini_exhausted": False,
        "what3words_exhausted": False,
        "exhausted_scope": None,
        "what3words_error_reason": None,
        "resupply_window_hours": 24,
    }
    assert captured_w3w_headers[0]["x-api-key"] == STUB_SHARED_W3W_KEY
    assert STUB_SHARED_W3W_KEY not in captured_w3w_urls[0]
    assert limiter.used_counts("GEMINI_SPATIAL", DEFAULT_INSTALL_ID, "testclient") == (1, 1, 1)
    assert limiter.used_counts("WHAT3WORDS", DEFAULT_INSTALL_ID, "testclient") == (1, 1, 1)


@pytest.mark.parametrize(
    ("upstream_status", "upstream_json"),
    [
        (402, {"error": {"code": "QuotaExceeded", "message": "Plan limit reached"}}),
        (429, {"error": {"code": "QuotaExceeded", "message": "Too Many Requests"}}),
    ],
)
def test_w3w_402_or_429_returns_200_partial_degradation_with_what3words_exhausted_true(
    upstream_status: int,
    upstream_json: dict[str, Any],
) -> None:
    """
    Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 4
    (what3words-shared-quota-exceeded-first-transition-pops-once).
    """
    # Given: Gemini spatial succeeds, while shared what3words returns HTTP 402 or HTTP 429 QuotaExceeded
    w3w_client = What3WordsClient(
        http_client=httpx.AsyncClient(
            transport=httpx.MockTransport(
                lambda _req: httpx.Response(upstream_status, json=upstream_json)
            )
        )
    )
    draft = _default_gemini_draft()
    gemini = GeminiSpatialClient(
        api_key=STUB_SHARED_GEMINI_KEY,
        genai_client=_FakeGenAiClient(
            lambda _c: SimpleNamespace(text=draft.model_dump_json(), parsed=draft)
        ),
    )
    service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=gemini,
        what3words_client=w3w_client,
        rate_limiter=SharedPoolRateLimiter(),
        shared_gemini_api_key=STUB_SHARED_GEMINI_KEY,
        shared_what3words_api_key=STUB_SHARED_W3W_KEY,
    )
    client = _make_test_app_with_service(service)

    # When: the client posts a spatial reconciliation request
    res = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(image_b64=None, with_target=False),
    )

    # Then: HTTP 200 preserves verified Gemini+OSM coordinates with what3words=None and SHARED_FREE_TIER exhaustion
    assert res.status_code == 200
    body = res.json()
    assert body["fallback_to_raw_gps"] is False
    assert body["reconciled_location"]["latitude"] == pytest.approx(51.75212)
    assert body["street_address"] == "Catte Street"
    assert body["what3words"] is None
    assert body["quota_status"] == {
        "gemini_exhausted": False,
        "what3words_exhausted": True,
        "exhausted_scope": "SHARED_FREE_TIER",
        "what3words_error_reason": "QUOTA_EXCEEDED",
        "resupply_window_hours": 24,
    }


def test_gemini_per_day_429_returns_429_shared_quota_exhausted_24h() -> None:
    """
    Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 6
    (gemini-shared-quota-exceeded-first-transition-pops-once-and-anchors-gps).
    """
    # Given: upstream Google Gemini raises HTTP 429 with a PerDay quota violation
    per_day_429_json = {
        "error": {
            "code": 429,
            "message": "Resource has been exhausted (e.g. check quota).",
            "status": "RESOURCE_EXHAUSTED",
            "details": [
                {
                    "@type": "type.googleapis.com/google.rpc.QuotaFailure",
                    "violations": [
                        {
                            "quotaMetric": "generativelanguage.googleapis.com/generate_content_free_tier_requests",
                            "quotaId": "GenerateRequestsPerDayPerProjectPerModel-FreeTier",
                        }
                    ],
                }
            ],
        }
    }

    def _raise_per_day(_contents: Any) -> Any:
        raise genai_errors.ClientError(429, per_day_429_json)

    gemini = GeminiSpatialClient(
        api_key=STUB_SHARED_GEMINI_KEY,
        genai_client=_FakeGenAiClient(_raise_per_day),
    )
    service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=gemini,
        what3words_client=What3WordsClient(
            http_client=httpx.AsyncClient(
                transport=httpx.MockTransport(
                    lambda _r: httpx.Response(200, json={"words": "filled.count.soap"})
                )
            )
        ),
        rate_limiter=SharedPoolRateLimiter(),
        shared_gemini_api_key=STUB_SHARED_GEMINI_KEY,
        shared_what3words_api_key=STUB_SHARED_W3W_KEY,
    )
    client = _make_test_app_with_service(service)

    # When: the client triggers POST /v1/spatial/reconcile on the shared free tier
    res = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(),
    )

    # Then: HTTP 429 returns exact SpatialReconcileQuotaErrorDto with SHARED_QUOTA_EXHAUSTED and 24h window
    assert res.status_code == 429
    assert res.json() == {
        "error_code": "SHARED_QUOTA_EXHAUSTED",
        "exhausted_service": "GEMINI_SPATIAL",
        "exhausted_scope": "SHARED_FREE_TIER",
        "retryable": False,
        "resupply_window_hours": 24,
    }


def test_gemini_per_minute_429_returns_transient_rate_burst_without_24h_exhaustion() -> None:
    """
    Requirement: pre-launch-free-keys-byok-and-release-branch / Scenario 10
    (transient-rpm-burst-does-not-latch-24h-channel-outage).
    """
    # Given: upstream Google Gemini raises HTTP 429 for a short PerMinute RPM burst rather than PerDay
    per_minute_429_json = {
        "error": {
            "code": 429,
            "message": "Quota exceeded for quota metric 'Requests per minute'.",
            "status": "RESOURCE_EXHAUSTED",
            "details": [
                {
                    "@type": "type.googleapis.com/google.rpc.QuotaFailure",
                    "violations": [
                        {
                            "quotaMetric": "generativelanguage.googleapis.com/generate_content_free_tier_requests",
                            "quotaId": "GenerateRequestsPerMinutePerProjectPerModel-FreeTier",
                        }
                    ],
                }
            ],
        }
    }

    def _raise_per_minute(_contents: Any) -> Any:
        raise genai_errors.ClientError(429, per_minute_429_json)

    gemini = GeminiSpatialClient(
        api_key=STUB_SHARED_GEMINI_KEY,
        genai_client=_FakeGenAiClient(_raise_per_minute),
    )
    service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=gemini,
        rate_limiter=SharedPoolRateLimiter(),
        shared_gemini_api_key=STUB_SHARED_GEMINI_KEY,
        shared_what3words_api_key=STUB_SHARED_W3W_KEY,
    )
    client = _make_test_app_with_service(service)

    # When: maya-spatial-edge classifies the upstream PerMinute burst
    res = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(),
    )

    # Then: HTTP 429 returns TRANSIENT_RATE_BURST with retryable=True and resupply_window_hours=None
    assert res.status_code == 429
    assert res.json() == {
        "error_code": "TRANSIENT_RATE_BURST",
        "exhausted_service": "GEMINI_SPATIAL",
        "exhausted_scope": "SHARED_FREE_TIER",
        "retryable": True,
        "resupply_window_hours": None,
    }


def test_byok_headers_override_shared_keys_and_map_401_429_to_user_byok_scope() -> None:
    """
    Requirement: pre-launch-free-keys-byok-and-release-branch / Scenarios 2 & 11
    (user-saves-personal-byok-keys-and-resets-channel-latch,
     personal-byok-invalid-or-exceeded-warns-once-with-user-scope).
    """
    # Given: a structured log sink, a 1-call shared limiter, and key-inspecting Gemini/w3w fakes
    log_stream = io.StringIO()
    edge_logger = logging.getLogger("maya_spatial_edge")
    capture_handler = logging.StreamHandler(log_stream)
    capture_handler.setFormatter(StructuredJsonFormatter())
    edge_logger.addHandler(capture_handler)

    observed_gemini_keys: list[str] = []
    observed_w3w_keys: list[str] = []
    gemini_mode = {"state": "ok"}
    w3w_mode = {"state": "ok"}

    def _gemini_factory(api_key: str) -> Any:
        observed_gemini_keys.append(api_key)

        def _respond(_contents: Any) -> Any:
            if gemini_mode["state"] == "invalid":
                raise genai_errors.ClientError(
                    400,
                    {
                        "error": {
                            "code": 400,
                            "message": "API key not valid. Please pass a valid API key.",
                            "status": "INVALID_ARGUMENT",
                            "details": [{"reason": "API_KEY_INVALID"}],
                        }
                    },
                )
            if gemini_mode["state"] == "per_day_429":
                raise genai_errors.ClientError(
                    429,
                    {
                        "error": {
                            "code": 429,
                            "status": "RESOURCE_EXHAUSTED",
                            "details": [{"quotaId": "GenerateRequestsPerDayPerProject"}],
                        }
                    },
                )
            draft = _default_gemini_draft()
            return SimpleNamespace(text=draft.model_dump_json(), parsed=draft)

        return _FakeGenAiClient(_respond)

    def _w3w_handler(req: httpx.Request) -> httpx.Response:
        observed_w3w_keys.append(req.headers["x-api-key"])
        if w3w_mode["state"] == "invalid":
            return httpx.Response(401, json={"error": {"code": "InvalidKey"}})
        if w3w_mode["state"] == "quota":
            return httpx.Response(402, json={"error": {"code": "QuotaExceeded"}})
        return httpx.Response(200, json={"words": "index.home.raft"})

    try:
        limiter = SharedPoolRateLimiter(
            gemini_limits=ChannelBucketLimits(1, 1, 1),
            w3w_limits=ChannelBucketLimits(1, 1, 1),
        )
        service = ReconciliationService(
            overpass_client=_make_overpass_client(),
            gemini_client=GeminiSpatialClient(
                api_key=STUB_SHARED_GEMINI_KEY,
                client_factory=_gemini_factory,
            ),
            what3words_client=What3WordsClient(
                http_client=httpx.AsyncClient(transport=httpx.MockTransport(_w3w_handler))
            ),
            rate_limiter=limiter,
            shared_gemini_api_key=STUB_SHARED_GEMINI_KEY,
            shared_what3words_api_key=STUB_SHARED_W3W_KEY,
            edge_free_tier_enabled=False,  # Even with shared free tier disabled, BYOK must work!
            gemini_bucket_limits=ChannelBucketLimits(1, 1, 1),
            w3w_bucket_limits=ChannelBucketLimits(1, 1, 1),
        )
        client = _make_test_app_with_service(service)

        # When (1): Personal BYOK headers are sent
        ok_res = client.post(
            "/v1/spatial/reconcile",
            headers=_required_headers(
                gemini_byok=f"  {STUB_USER_GEMINI_KEY}  ",
                w3w_byok=f"  {STUB_USER_W3W_KEY}  ",
            ),
            json=_sample_request_body(image_b64=None, with_target=False),
        )

        # Then (1): User keys override shared keys, zero shared buckets are decremented, and HTTP 200 succeeds
        assert ok_res.status_code == 200
        assert observed_gemini_keys == [STUB_USER_GEMINI_KEY]
        assert observed_w3w_keys == [STUB_USER_W3W_KEY]
        assert ok_res.json()["what3words"] == "///index.home.raft"
        assert limiter.used_counts("GEMINI_SPATIAL", DEFAULT_INSTALL_ID, "testclient") == (0, 0, 0)
        assert limiter.used_counts("WHAT3WORDS", DEFAULT_INSTALL_ID, "testclient") == (0, 0, 0)

        # When (2): Personal what3words key is rejected with HTTP 401
        w3w_mode["state"] = "invalid"
        w3w_bad_res = client.post(
            "/v1/spatial/reconcile",
            headers=_required_headers(
                gemini_byok=STUB_USER_GEMINI_KEY,
                w3w_byok=STUB_USER_W3W_KEY,
            ),
            json=_sample_request_body(image_b64=None, with_target=False),
        )

        # Then (2): HTTP 200 degrades partially with USER_BYOK + INVALID_KEY
        assert w3w_bad_res.status_code == 200
        assert w3w_bad_res.json()["what3words"] is None
        assert w3w_bad_res.json()["quota_status"] == {
            "gemini_exhausted": False,
            "what3words_exhausted": True,
            "exhausted_scope": "USER_BYOK",
            "what3words_error_reason": "INVALID_KEY",
            "resupply_window_hours": 24,
        }

        # When (3): Personal Gemini key is invalid -> HTTP 401 USER_BYOK_INVALID
        w3w_mode["state"] = "ok"
        gemini_mode["state"] = "invalid"
        gem_401 = client.post(
            "/v1/spatial/reconcile",
            headers=_required_headers(gemini_byok=STUB_USER_GEMINI_KEY),
            json=_sample_request_body(),
        )
        assert gem_401.status_code == 401
        assert gem_401.json() == {
            "error_code": "USER_BYOK_INVALID",
            "exhausted_service": "GEMINI_SPATIAL",
            "exhausted_scope": "USER_BYOK",
            "retryable": False,
            "resupply_window_hours": None,
        }

        # When (4): Personal Gemini key hits PerDay quota -> HTTP 429 USER_BYOK_QUOTA_EXHAUSTED
        gemini_mode["state"] = "per_day_429"
        gem_429 = client.post(
            "/v1/spatial/reconcile",
            headers=_required_headers(gemini_byok=STUB_USER_GEMINI_KEY),
            json=_sample_request_body(),
        )
        assert gem_429.status_code == 429
        assert gem_429.json() == {
            "error_code": "USER_BYOK_QUOTA_EXHAUSTED",
            "exhausted_service": "GEMINI_SPATIAL",
            "exhausted_scope": "USER_BYOK",
            "retryable": False,
            "resupply_window_hours": 24,
        }

        # When (5): Personal AI Studio AQ. key sent as BYOK Gemini header -> treated as opaque trimmed string,
        # routed to generativelanguage.googleapis.com with x-goog-api-key only (no Vertex auto-route or early 401)
        aq_key = "AQ.stub-personal-ai-studio-key-not-real"
        gemini_mode["state"] = "ok"
        aq_200 = client.post(
            "/v1/spatial/reconcile",
            headers=_required_headers(gemini_byok=f"  {aq_key}  "),
            json=_sample_request_body(image_b64=None, with_target=False),
        )
        assert aq_200.status_code == 200
        assert observed_gemini_keys[-1] == aq_key

        # Verify zero BYOK or shared secrets ever leaked into structured JSON logs
        logged_output = log_stream.getvalue()
        assert STUB_USER_GEMINI_KEY not in logged_output
        assert STUB_USER_W3W_KEY not in logged_output
        assert STUB_SHARED_GEMINI_KEY not in logged_output
        assert STUB_SHARED_W3W_KEY not in logged_output
        assert aq_key not in logged_output
    finally:
        edge_logger.removeHandler(capture_handler)


def test_aq_key_sdk_client_routes_to_ai_studio_and_strips_authorization_bearer() -> None:
    """
    Verifies GeminiSpatialClient._create_sdk_client treats an AQ. key as an opaque trimmed string,
    routes to generativelanguage.googleapis.com (vertexai=False), sets x-goog-api-key, and strips
    any Authorization: Bearer header from the outbound httpx request.
    """
    aq_key = "AQ.stub-ai-studio-auth-key-789"
    sdk_client = GeminiSpatialClient._create_sdk_client(f"  {aq_key}  ")
    api_client = sdk_client._api_client

    assert api_client.vertexai is False
    assert api_client.api_key == aq_key
    assert api_client._http_options.base_url == "https://generativelanguage.googleapis.com/"
    assert api_client._http_options.headers["x-goog-api-key"] == aq_key

    outbound_req = api_client._httpx_client.build_request(
        method="POST",
        url="https://generativelanguage.googleapis.com/v1beta/models/gemini-flash-latest:generateContent",
        headers={
            **api_client._http_options.headers,
            "Authorization": "Bearer stale-token-must-be-stripped",
        },
        json={"contents": []},
    )
    for hook in api_client._httpx_client.event_hooks["request"]:
        hook(outbound_req)

    assert outbound_req.headers.get("x-goog-api-key") == aq_key
    assert "authorization" not in {k.lower() for k in outbound_req.headers.keys()}


# ==============================================================================
# Additional Guardrail & Spatial Regression Tests
# ==============================================================================


def test_healthz_returns_200_ok() -> None:
    client = TestClient(create_app())
    for path in ("/health", "/healthz"):
        res = client.get(path)
        assert res.status_code == 200
        assert res.json() == {"status": "ok"}


def test_health_readiness_reports_present_or_missing_without_leaking_secrets() -> None:
    """
    Requirement: rc3-thumbnail-and-warmup-polish / Scenario 4
    (backend-health-and-secret-manager-readiness-check).
    """
    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(
        GEMINI_FREE_TIER_API_KEY=STUB_SHARED_GEMINI_KEY,
        WHAT3WORDS_FREE_TIER_API_KEY=STUB_SHARED_W3W_KEY,
        EDGE_FREE_TIER_ENABLED=True,
    )
    ready_client = TestClient(app)
    ready_res = ready_client.get("/health/readiness")
    assert ready_res.status_code == 200
    assert ready_res.json() == {
        "status": "ready",
        "edge_free_tier_enabled": True,
        "gemini_free_tier_secret": "PRESENT",
        "what3words_free_tier_secret": "PRESENT",
    }
    assert STUB_SHARED_GEMINI_KEY not in ready_res.text
    assert STUB_SHARED_W3W_KEY not in ready_res.text

    app.dependency_overrides[get_settings] = lambda: Settings(
        GEMINI_FREE_TIER_API_KEY="   ",
        WHAT3WORDS_FREE_TIER_API_KEY=STUB_SHARED_W3W_KEY,
        EDGE_FREE_TIER_ENABLED=True,
    )
    degraded_res = ready_client.get("/health/readiness")
    assert degraded_res.status_code == 200
    assert degraded_res.json() == {
        "status": "degraded",
        "edge_free_tier_enabled": True,
        "gemini_free_tier_secret": "MISSING",
        "what3words_free_tier_secret": "PRESENT",
    }
    assert STUB_SHARED_W3W_KEY not in degraded_res.text


def test_consent_header_body_cap_and_shared_24h_bucket_guardrails() -> None:
    # Given: a 1-request per-install shared bucket and 262144-byte body limit
    draft = _default_gemini_draft()
    limiter = SharedPoolRateLimiter()
    service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=GeminiSpatialClient(
            api_key=STUB_SHARED_GEMINI_KEY,
            genai_client=_FakeGenAiClient(
                lambda _c: SimpleNamespace(text=draft.model_dump_json(), parsed=draft)
            ),
        ),
        what3words_client=What3WordsClient(
            http_client=httpx.AsyncClient(
                transport=httpx.MockTransport(
                    lambda _r: httpx.Response(200, json={"words": "filled.count.soap"})
                )
            )
        ),
        rate_limiter=limiter,
        shared_gemini_api_key=STUB_SHARED_GEMINI_KEY,
        shared_what3words_api_key=STUB_SHARED_W3W_KEY,
        gemini_bucket_limits=ChannelBucketLimits(per_install=1, per_ip=5, global_pool=10),
    )
    client = _make_test_app_with_service(service, max_body_bytes=262_144)

    # Missing or false X-Consent-Granted -> HTTP 403 CONSENT_REQUIRED
    no_consent = client.post(
        "/v1/spatial/reconcile",
        headers={"X-Correlation-ID": DEFAULT_CORRELATION_ID, "X-Maya-Install-Id": DEFAULT_INSTALL_ID},
        json=_sample_request_body(),
    )
    false_consent = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(consent_granted="false"),
        json=_sample_request_body(),
    )
    assert no_consent.status_code == 403
    assert false_consent.status_code == 403
    assert no_consent.json() == {
        "error_code": "CONSENT_REQUIRED",
        "exhausted_service": None,
        "exhausted_scope": None,
        "retryable": False,
        "resupply_window_hours": None,
    }

    # Oversized payload (> 262144 bytes) -> HTTP 413
    oversized_b64 = "A" * 270_000
    too_large = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(image_b64=oversized_b64),
    )
    assert too_large.status_code == 413

    # 1st call within 24h install budget succeeds; 2nd call from same install_id returns 429 SHARED_QUOTA_EXHAUSTED
    first_ok = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(),
    )
    second_exhausted = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(),
    )
    assert first_ok.status_code == 200
    assert second_exhausted.status_code == 429
    assert second_exhausted.json()["error_code"] == "SHARED_QUOTA_EXHAUSTED"


def test_150m_forward_view_cone_filtering_and_bearing_math() -> None:
    origin_lat, origin_lon = 51.75200, -1.25770
    north_dist = haversine_distance_m(origin_lat, origin_lon, 51.75250, -1.25770)
    north_bearing = initial_bearing_deg(origin_lat, origin_lon, 51.75250, -1.25770)
    assert 50.0 < north_dist < 60.0
    assert north_bearing < 1.0 or north_bearing > 359.0

    raw_features = [
        ("node/1", "Ahead Landmark", "poi", 51.75260, -1.25770),
        ("node/2", "Behind Landmark", "poi", 51.75100, -1.25770),
        ("node/3", "Too Far Ahead", "poi", 51.75450, -1.25770),
        ("way/4", "Underfoot Street", "street", 51.75192, -1.25770),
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
    def _fake_gemini_responder(contents: Any) -> Any:
        parts = contents[0].parts
        assert len(parts) == 2
        structured = GeminiSpatialDraft(
            reconciled_location=ReconciledLocation(
                latitude=51.75212,
                longitude=-1.25768,
                accuracy_m=4.5,
            ),
            street_address="Catte Street",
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
                ComparableWaypoint(
                    name="Invented Cafe",
                    category="amenity:cafe",
                    latitude=51.75220,
                    longitude=-1.25760,
                    distance_m=10.0,
                    bearing_deg=15.0,
                ),
            ],
        )
        return SimpleNamespace(text=structured.model_dump_json(), parsed=structured)

    gemini = GeminiSpatialClient(
        api_key=STUB_SHARED_GEMINI_KEY,
        genai_client=_FakeGenAiClient(_fake_gemini_responder),
    )
    service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=gemini,
    )
    client = _make_test_app_with_service(service)

    fake_jpeg_b64 = base64.b64encode(b"\xff\xd8\xff\xe0test-jpeg").decode("ascii")
    res = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(image_b64=fake_jpeg_b64, with_target=True),
    )

    assert res.status_code == 200
    body = res.json()
    assert body["fallback_to_raw_gps"] is False
    assert body["visual_frame_used"] is True
    assert body["reconciliation_mode"] == "VISUAL_AND_OSM"
    assert body["confidence_score"] == pytest.approx(0.91)
    assert [w["name"] for w in body["comparable_waypoints"]] == ["Radcliffe Camera"]
    assert body["distance_to_destination_m"] > 180.0
    assert body["heading_to_destination_deg"] is not None


def test_indoor_non_landmark_photo_sets_raw_gps_fallback_and_visual_frame_used_false() -> None:
    """
    Requirement: rc4-gold-honesty-and-opsec-hardening / Scenario 5
    (indoor-non-landmark-photo-remains-raw-gps-fallback-without-invented-streets).
    """
    indoor_draft = GeminiSpatialDraft(
        reconciled_location=ReconciledLocation(
            latitude=51.75200,
            longitude=-1.25770,
            accuracy_m=28.0,
        ),
        street_address="Invented Indoor Street",
        confidence_score=0.22,
        fallback_to_raw_gps=True,
        comparable_waypoints=[],
    )
    gemini = GeminiSpatialClient(
        api_key=STUB_SHARED_GEMINI_KEY,
        genai_client=_FakeGenAiClient(
            lambda _c: SimpleNamespace(
                text=indoor_draft.model_dump_json(),
                parsed=indoor_draft,
            )
        ),
    )
    service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=gemini,
    )
    client = _make_test_app_with_service(service)

    fake_indoor_jpeg = base64.b64encode(b"\xff\xd8\xff\xe0indoor-wall").decode("ascii")
    res = client.post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(image_b64=fake_indoor_jpeg, with_target=False),
    )

    assert res.status_code == 200
    body = res.json()
    assert body["fallback_to_raw_gps"] is True
    assert body["visual_frame_used"] is False
    assert body["reconciliation_mode"] == "RAW_GPS_FALLBACK"
    assert body["street_address"] is None


def test_overpass_timeout_and_wild_drift_clamp_safely_to_raw_gps() -> None:
    def _timeout_handler(req: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("Overpass timed out", request=req)

    timeout_service = ReconciliationService(
        overpass_client=_make_overpass_client(_timeout_handler),
        gemini_client=GeminiSpatialClient(
            api_key=STUB_SHARED_GEMINI_KEY,
            genai_client=_FakeGenAiClient(
                lambda _: (_ for _ in ()).throw(RuntimeError("boom"))
            ),
        ),
    )
    timeout_res = _make_test_app_with_service(timeout_service).post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(image_b64=None, with_target=True),
    )
    assert timeout_res.status_code == 200
    assert timeout_res.json()["fallback_to_raw_gps"] is True
    assert timeout_res.json()["visual_frame_used"] is False
    assert timeout_res.json()["reconciliation_mode"] == "RAW_GPS_FALLBACK"

    drifted = GeminiSpatialDraft(
        reconciled_location=ReconciledLocation(
            latitude=51.50740,
            longitude=-0.12780,
            accuracy_m=3.0,
        ),
        confidence_score=0.95,
        fallback_to_raw_gps=False,
        comparable_waypoints=[],
    )
    drift_service = ReconciliationService(
        overpass_client=_make_overpass_client(),
        gemini_client=GeminiSpatialClient(
            api_key=STUB_SHARED_GEMINI_KEY,
            genai_client=_FakeGenAiClient(
                lambda _c: SimpleNamespace(text=drifted.model_dump_json(), parsed=drifted)
            ),
        ),
    )
    fake_jpeg_b64 = base64.b64encode(b"\xff\xd8\xff\xe0photo").decode("ascii")
    drift_res = _make_test_app_with_service(drift_service).post(
        "/v1/spatial/reconcile",
        headers=_required_headers(),
        json=_sample_request_body(image_b64=fake_jpeg_b64, with_target=False),
    )
    assert drift_res.status_code == 200
    assert drift_res.json()["fallback_to_raw_gps"] is True
    assert drift_res.json()["visual_frame_used"] is False
    assert drift_res.json()["reconciliation_mode"] == "RAW_GPS_FALLBACK"
    assert len(drift_res.json()["comparable_waypoints"]) == 2
