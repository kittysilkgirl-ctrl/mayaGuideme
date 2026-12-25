"""Official google-genai spatial reconciliation client with BYOK routing & quota classification."""

from __future__ import annotations

import asyncio
import base64
import json
import logging
from collections.abc import Callable
from typing import Any

import httpx
from google import genai
from google.genai import types

from app.geo import OsmCandidate
from app.schemas import (
    GeminiSpatialDraft,
    QuotaScopeLiteral,
    SpatialReconcileQuotaErrorDto,
    SpatialReconcileRequest,
    SpatialReconcileResponse,
)

logger = logging.getLogger("maya_spatial_edge.gemini")

_GOOGLE_AI_STUDIO_BASE_URL = "https://generativelanguage.googleapis.com/"


def _strip_authorization_header(request: httpx.Request) -> None:
    """Strip any Authorization: Bearer header so AI Studio receives only x-goog-api-key."""
    request.headers.pop("authorization", None)


async def _async_strip_authorization_header(request: httpx.Request) -> None:
    """Async variant stripping any Authorization header on outbound AI Studio requests."""
    request.headers.pop("authorization", None)


class SpatialQuotaHttpError(Exception):
    """Typed quota, auth, or consent error mapped directly to SpatialReconcileQuotaErrorDto."""

    def __init__(self, http_status: int, dto: SpatialReconcileQuotaErrorDto) -> None:
        super().__init__(dto.error_code)
        self.http_status = http_status
        self.dto = dto


_DAILY_QUOTA_MARKERS = (
    "perday",
    "per_day",
    "requests per day",
    "per day",
    "daily",
    "-rpd",
)

_INVALID_KEY_MARKERS = (
    "api_key_invalid",
    "invalid_api_key",
    "api key not valid",
    "api key expired",
    "bad api key",
    "api keys are not supported",
    "api key not supported",
    "project/location or api key",
    "invalid authentication",
    "unauthenticated",
    "permission_denied",
)

_GEMINI_RESPONSE_SCHEMA = types.Schema(
    type=types.Type.OBJECT,
    required=[
        "reconciled_location",
        "confidence_score",
        "fallback_to_raw_gps",
        "comparable_waypoints",
    ],
    properties={
        "reconciled_location": types.Schema(
            type=types.Type.OBJECT,
            required=["latitude", "longitude", "accuracy_m"],
            properties={
                "latitude": types.Schema(type=types.Type.NUMBER),
                "longitude": types.Schema(type=types.Type.NUMBER),
                "accuracy_m": types.Schema(type=types.Type.NUMBER),
            },
        ),
        "street_address": types.Schema(
            type=types.Type.STRING,
            nullable=True,
        ),
        "confidence_score": types.Schema(type=types.Type.NUMBER),
        "fallback_to_raw_gps": types.Schema(type=types.Type.BOOLEAN),
        "comparable_waypoints": types.Schema(
            type=types.Type.ARRAY,
            items=types.Schema(
                type=types.Type.OBJECT,
                required=[
                    "name",
                    "category",
                    "latitude",
                    "longitude",
                    "distance_m",
                    "bearing_deg",
                ],
                properties={
                    "name": types.Schema(type=types.Type.STRING),
                    "category": types.Schema(type=types.Type.STRING),
                    "latitude": types.Schema(type=types.Type.NUMBER),
                    "longitude": types.Schema(type=types.Type.NUMBER),
                    "distance_m": types.Schema(type=types.Type.NUMBER),
                    "bearing_deg": types.Schema(type=types.Type.NUMBER),
                },
            ),
        ),
        "heading_to_destination_deg": types.Schema(
            type=types.Type.NUMBER,
            nullable=True,
        ),
        "distance_to_destination_m": types.Schema(
            type=types.Type.NUMBER,
            nullable=True,
        ),
    },
)


def _extract_error_status_and_blob(exc: Exception) -> tuple[int | None, str]:
    raw_code = getattr(exc, "code", None)
    if raw_code is None:
        raw_code = getattr(exc, "status_code", None)
    status_code = raw_code if isinstance(raw_code, int) else None

    parts_to_scan: list[str] = []
    for attr in ("response_json", "details", "message"):
        val = getattr(exc, attr, None)
        if val is None:
            continue
        try:
            parts_to_scan.append(json.dumps(val) if isinstance(val, (dict, list)) else str(val))
        except TypeError:
            parts_to_scan.append(str(val))
    parts_to_scan.append(type(exc).__name__)
    return status_code, " ".join(parts_to_scan).lower()


def _classify_byok_key_rejection(
    status_code: int | None,
    blob: str,
) -> SpatialQuotaHttpError | None:
    has_invalid_marker = any(marker in blob for marker in _INVALID_KEY_MARKERS)
    is_key_rejected = (
        status_code in (401, 403)
        or (status_code in (400, None) and has_invalid_marker)
    )
    if not is_key_rejected:
        return None
    return SpatialQuotaHttpError(
        http_status=401,
        dto=SpatialReconcileQuotaErrorDto(
            error_code="USER_BYOK_INVALID",
            exhausted_service="GEMINI_SPATIAL",
            exhausted_scope="USER_BYOK",
            retryable=False,
            resupply_window_hours=None,
        ),
    )


def _classify_rate_limit_error(
    scope: QuotaScopeLiteral,
    blob: str,
) -> SpatialQuotaHttpError:
    is_daily = any(marker in blob for marker in _DAILY_QUOTA_MARKERS)
    if is_daily:
        error_code = (
            "USER_BYOK_QUOTA_EXHAUSTED"
            if scope == "USER_BYOK"
            else "SHARED_QUOTA_EXHAUSTED"
        )
        return SpatialQuotaHttpError(
            http_status=429,
            dto=SpatialReconcileQuotaErrorDto(
                error_code=error_code,
                exhausted_service="GEMINI_SPATIAL",
                exhausted_scope=scope,
                retryable=False,
                resupply_window_hours=24,
            ),
        )
    return SpatialQuotaHttpError(
        http_status=429,
        dto=SpatialReconcileQuotaErrorDto(
            error_code="TRANSIENT_RATE_BURST",
            exhausted_service="GEMINI_SPATIAL",
            exhausted_scope=scope,
            retryable=True,
            resupply_window_hours=None,
        ),
    )


def classify_gemini_upstream_error(
    exc: Exception,
    scope: QuotaScopeLiteral,
) -> SpatialQuotaHttpError | None:
    """
    Classifies upstream google-genai errors into SpatialReconcileQuotaErrorDto without logging keys:
    - Personal BYOK 401/403 or 400 API_KEY_INVALID -> HTTP 401 USER_BYOK_INVALID
    - HTTP 429 with PerDay / daily quota violation -> HTTP 429 SHARED_QUOTA_EXHAUSTED or USER_BYOK_QUOTA_EXHAUSTED (24h)
    - HTTP 429 with PerMinute / short burst violation -> HTTP 429 TRANSIENT_RATE_BURST (retryable=True, window=None)
    - Any other transient upstream failure -> None (caller falls back to grounded raw GPS).
    """
    status_code, blob = _extract_error_status_and_blob(exc)

    if scope == "USER_BYOK":
        byok_error = _classify_byok_key_rejection(status_code, blob)
        if byok_error is not None:
            return byok_error

    if status_code == 429 or "resource_exhausted" in blob:
        return _classify_rate_limit_error(scope, blob)

    return None


class GeminiSpatialClient:
    """
    Wraps the official `google-genai` SDK with structured JSON output and ephemeral
    per-request BYOK override support (zero key persistence or logging).
    """

    def __init__(
        self,
        api_key: str,
        model_name: str = "gemini-flash-latest",
        timeout_seconds: float = 15.0,
        genai_client: Any | None = None,
        client_factory: Callable[[str], Any] | None = None,
    ) -> None:
        self._api_key = api_key.strip()
        self._model_name = model_name
        self._timeout_seconds = timeout_seconds
        self._shared_client = genai_client
        self._client_factory = client_factory

    @property
    def configured_api_key(self) -> str:
        """Returns the configured server-side shared free-tier key (empty if unset)."""
        return self._api_key

    def _resolve_client_for_call(self, api_key_override: str | None) -> Any:
        override = (api_key_override or "").strip()
        if override:
            if self._client_factory is not None:
                return self._client_factory(override)
            return self._create_sdk_client(override)

        if self._shared_client is not None:
            return self._shared_client
        if not self._api_key:
            raise RuntimeError("GEMINI_API_KEY is not configured")
        if self._client_factory is not None:
            self._shared_client = self._client_factory(self._api_key)
        else:
            self._shared_client = self._create_sdk_client(self._api_key)
        return self._shared_client

    @staticmethod
    def _create_sdk_client(raw_key: str) -> Any:
        trimmed_key = raw_key.strip()
        return genai.Client(
            vertexai=False,
            api_key=trimmed_key,
            http_options=types.HttpOptions(
                base_url=_GOOGLE_AI_STUDIO_BASE_URL,
                api_version="v1beta",
                client_args={"event_hooks": {"request": [_strip_authorization_header]}},
                async_client_args={
                    "event_hooks": {"request": [_async_strip_authorization_header]}
                },
            ),
        )

    async def reconcile(
        self,
        request: SpatialReconcileRequest,
        osm_candidates: list[OsmCandidate],
        api_key_override: str | None = None,
        scope: QuotaScopeLiteral = "SHARED_FREE_TIER",
    ) -> GeminiSpatialDraft:
        """
        Executes grounded spatial reconciliation against Gemini using structured JSON output.
        Raises SpatialQuotaHttpError on classified 401/429 quota/key responses.
        """
        prompt_text = self._build_grounding_prompt(request, osm_candidates)
        parts: list[Any] = [types.Part.from_text(text=prompt_text)]

        if request.image_768_highpass_base64 is not None:
            image_bytes = base64.b64decode(request.image_768_highpass_base64, validate=False)
            mime = "image/png" if image_bytes.startswith(b"\x89PNG") else "image/jpeg"
            parts.append(
                types.Part.from_bytes(
                    data=image_bytes,
                    mime_type=mime,
                )
            )

        config = types.GenerateContentConfig(
            temperature=0.1,
            response_mime_type="application/json",
            response_schema=_GEMINI_RESPONSE_SCHEMA,
            thinking_config=types.ThinkingConfig(thinking_budget=0),
        )

        try:
            raw_text = await asyncio.wait_for(
                asyncio.to_thread(self._generate_sync, parts, config, api_key_override),
                timeout=self._timeout_seconds,
            )
        except Exception as exc:
            classified = classify_gemini_upstream_error(exc=exc, scope=scope)
            if classified is not None:
                raise classified from exc
            raise

        return self._parse_structured_response(raw_text)

    def _generate_sync(
        self,
        parts: list[Any],
        config: types.GenerateContentConfig,
        api_key_override: str | None,
    ) -> str:
        client = self._resolve_client_for_call(api_key_override)
        contents = [types.Content(role="user", parts=parts)]
        response = client.models.generate_content(
            model=self._model_name,
            contents=contents,
            config=config,
        )
        parsed_obj = getattr(response, "parsed", None)
        if isinstance(parsed_obj, (GeminiSpatialDraft, SpatialReconcileResponse)):
            return parsed_obj.model_dump_json()
        text = getattr(response, "text", None)
        if not text:
            raise ValueError("Gemini returned an empty structured response")
        return text

    @staticmethod
    def _parse_structured_response(raw_text: str) -> GeminiSpatialDraft:
        cleaned = raw_text.strip()
        if cleaned.startswith("```"):
            cleaned = cleaned.removeprefix("```json").removeprefix("```")
            if cleaned.endswith("```"):
                cleaned = cleaned[:-3]
            cleaned = cleaned.strip()
        data = json.loads(cleaned)
        return GeminiSpatialDraft.model_validate(data)

    @staticmethod
    def _build_grounding_prompt(
        request: SpatialReconcileRequest,
        osm_candidates: list[OsmCandidate],
    ) -> str:
        has_photo = request.image_768_highpass_base64 is not None
        candidate_payload = [
            {
                "name": c.name,
                "category": c.category,
                "latitude": c.latitude,
                "longitude": c.longitude,
                "distance_m": c.distance_m,
                "bearing_deg": c.bearing_deg,
            }
            for c in osm_candidates[:15]
        ]
        grounding_context = {
            "mode": "visual_plus_osm" if has_photo else "osm_and_telemetry_only",
            "gps_raw": request.gps_raw.model_dump(),
            "camera_orientation": request.camera_orientation.model_dump(),
            "network_link": request.network_link.model_dump(),
            "navigation_target": (
                request.navigation_target.model_dump()
                if request.navigation_target is not None
                else None
            ),
            "overpass_forward_cone_candidates": candidate_payload,
        }
        instructions = (
            "You are a precision pedestrian spatial reconciliation engine. "
            "Ground all outputs strictly on `gps_raw`, `camera_orientation`, and "
            "`overpass_forward_cone_candidates`. Never invent streets or POIs absent from "
            "`overpass_forward_cone_candidates`. "
            "If `mode` is `visual_plus_osm`, cross-check visible signage/architecture in the "
            "attached 768px high-pass grayscale frame against `overpass_forward_cone_candidates` "
            "to triangulate `reconciled_location`, set `street_address` to the grounded street/landmark "
            "name when present, set `fallback_to_raw_gps` to false when grounded with confidence >= 0.5, "
            "and select up to 5 comparable_waypoints; if the frame depicts an indoor room/interior or "
            "contains no recognizable outdoor street, building, or landmark features matching "
            "`overpass_forward_cone_candidates`, you MUST set `fallback_to_raw_gps` to true and "
            "`confidence_score` <= 0.35 instead of guessing from GPS alone. "
            "If `mode` is `osm_and_telemetry_only` and `overpass_forward_cone_candidates` is non-empty, "
            "anchor `reconciled_location` near `gps_raw` snapped cleanly to the pedestrian network, "
            "set `street_address` from grounded OSM candidates, set `fallback_to_raw_gps` to false with "
            "confidence_score between 0.65 and 0.85, and select up to 5 real comparable_waypoints along "
            "the forward view cone; set `fallback_to_raw_gps` to true only if "
            "`overpass_forward_cone_candidates` is empty. "
            "Return ONLY compact JSON matching the response schema with zero extra commentary."
        )
        return f"{instructions}\nINPUT_JSON={json.dumps(grounding_context, separators=(',', ':'))}"
