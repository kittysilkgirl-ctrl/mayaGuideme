"""Official google-genai structured spatial reconciliation client (photo & no-photo modes)."""

from __future__ import annotations

import asyncio
import base64
import json
import logging
from typing import Any

from google import genai
from google.genai import types

from app.geo import OsmCandidate
from app.schemas import SpatialReconcileRequest, SpatialReconcileResponse

logger = logging.getLogger("maya_spatial_edge.gemini")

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


class GeminiSpatialClient:
    """
    Wraps the official `google-genai` SDK with strict structured JSON output
    validated against `SpatialReconcileResponse`.

    Supports both Google AI Studio (`AIza*`) keys and Google Enterprise / Vertex AI
    Express Mode (`AQ.*`) keys automatically.
    """

    def __init__(
        self,
        api_key: str,
        model_name: str = "gemini-flash-latest",
        timeout_seconds: float = 15.0,
        genai_client: Any | None = None,
    ) -> None:
        self._api_key = api_key.strip()
        self._model_name = model_name
        self._timeout_seconds = timeout_seconds
        self._client = genai_client

    def _get_or_create_client(self) -> Any:
        if self._client is not None:
            return self._client
        if not self._api_key:
            raise RuntimeError("GEMINI_API_KEY is not configured")
        use_vertex = not self._api_key.startswith("AIza")
        self._client = genai.Client(
            vertexai=use_vertex,
            api_key=self._api_key,
        )
        return self._client

    async def reconcile(
        self,
        request: SpatialReconcileRequest,
        osm_candidates: list[OsmCandidate],
    ) -> SpatialReconcileResponse:
        """
        Executes grounded spatial reconciliation against Gemini using structured JSON output.
        Includes multimodal image bytes when `image_768_highpass_base64` is provided, or runs
        spatial/OSM-only reconciliation when `image_768_highpass_base64` is None.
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

        raw_text = await asyncio.wait_for(
            asyncio.to_thread(self._generate_sync, parts, config),
            timeout=self._timeout_seconds,
        )
        return self._parse_structured_response(raw_text)

    def _generate_sync(
        self,
        parts: list[Any],
        config: types.GenerateContentConfig,
    ) -> str:
        client = self._get_or_create_client()
        contents = [types.Content(role="user", parts=parts)]
        response = client.models.generate_content(
            model=self._model_name,
            contents=contents,
            config=config,
        )
        if getattr(response, "parsed", None) is not None:
            parsed_obj = response.parsed
            if isinstance(parsed_obj, SpatialReconcileResponse):
                return parsed_obj.model_dump_json()
        text = getattr(response, "text", None)
        if not text:
            raise ValueError("Gemini returned an empty structured response")
        return text

    @staticmethod
    def _parse_structured_response(raw_text: str) -> SpatialReconcileResponse:
        cleaned = raw_text.strip()
        if cleaned.startswith("```"):
            cleaned = cleaned.removeprefix("```json").removeprefix("```")
            if cleaned.endswith("```"):
                cleaned = cleaned[:-3]
            cleaned = cleaned.strip()
        data = json.loads(cleaned)
        return SpatialReconcileResponse.model_validate(data)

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
            "to triangulate `reconciled_location`, set `fallback_to_raw_gps` to false when grounded "
            "with confidence >= 0.5, and select up to 5 comparable_waypoints. "
            "If `mode` is `osm_and_telemetry_only` and `overpass_forward_cone_candidates` is non-empty, "
            "anchor `reconciled_location` near `gps_raw` snapped cleanly to the pedestrian network, "
            "set `fallback_to_raw_gps` to false with confidence_score between 0.65 and 0.85, and "
            "select up to 5 real comparable_waypoints along the forward view cone; set "
            "`fallback_to_raw_gps` to true only if `overpass_forward_cone_candidates` is empty. "
            "Return ONLY compact JSON matching the response schema with zero extra commentary."
        )
        return f"{instructions}\nINPUT_JSON={json.dumps(grounding_context, separators=(',', ':'))}"
