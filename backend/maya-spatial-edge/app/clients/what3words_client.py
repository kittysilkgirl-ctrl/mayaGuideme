"""Async what3words convert-to-3wa client with header-only key hygiene and quota classification."""

from __future__ import annotations

import logging
from dataclasses import dataclass

import httpx

from app.schemas import What3WordsErrorReasonLiteral

logger = logging.getLogger("maya_spatial_edge.what3words")


@dataclass(frozen=True)
class What3WordsResolutionResult:
    """Normalized outcome of a convert-to-3wa call without exposing any API key material."""

    words: str | None
    exhausted: bool = False
    error_reason: What3WordsErrorReasonLiteral | None = None


class What3WordsClient:
    """
    Resolves WGS84 coordinates to a `///word.word.word` 3-word address via HTTPS.

    Sends the API key exclusively in the `X-Api-Key` header (never in URLs or logs),
    mapping HTTP 402/429 (`QuotaExceeded`) to `QUOTA_EXCEEDED` and HTTP 401/403
    (`InvalidKey`) to `INVALID_KEY` for partial HTTP 200 degradation.
    """

    def __init__(
        self,
        endpoint_url: str = "https://api.what3words.com/v3/convert-to-3wa",
        timeout_seconds: float = 4.0,
        http_client: httpx.AsyncClient | None = None,
    ) -> None:
        self._endpoint_url = endpoint_url
        self._timeout_seconds = timeout_seconds
        self._external_client = http_client

    async def convert_to_3wa(
        self,
        latitude: float,
        longitude: float,
        api_key: str,
    ) -> What3WordsResolutionResult:
        """Resolves `(latitude, longitude)` using `api_key` ephemerally in memory."""
        trimmed_key = api_key.strip()
        if not trimmed_key:
            return What3WordsResolutionResult(
                words=None,
                exhausted=True,
                error_reason="QUOTA_EXCEEDED",
            )

        headers = {
            "X-Api-Key": trimmed_key,
            "Accept": "application/json",
        }
        params = {"coordinates": f"{latitude:.6f},{longitude:.6f}"}

        try:
            response = await self._send_get(params=params, headers=headers)
        except httpx.HTTPError as exc:
            logger.warning(
                "what3words_transport_degraded",
                extra={"error_type": type(exc).__name__},
            )
            return What3WordsResolutionResult(words=None, exhausted=False, error_reason=None)

        return self._classify_response(response)

    async def _send_get(
        self,
        params: dict[str, str],
        headers: dict[str, str],
    ) -> httpx.Response:
        timeout = httpx.Timeout(self._timeout_seconds)
        if self._external_client is not None:
            return await self._external_client.get(
                self._endpoint_url,
                params=params,
                headers=headers,
                timeout=timeout,
            )

        async with httpx.AsyncClient(timeout=timeout) as client:
            return await client.get(
                self._endpoint_url,
                params=params,
                headers=headers,
            )

    @staticmethod
    def _classify_response(response: httpx.Response) -> What3WordsResolutionResult:
        status_code = response.status_code
        payload = What3WordsClient._safe_json_dict(response)
        error_obj = payload.get("error") if isinstance(payload, dict) else None
        error_code = (
            str(error_obj.get("code", "")).strip()
            if isinstance(error_obj, dict)
            else ""
        )

        if status_code in (402, 429) or error_code == "QuotaExceeded":
            return What3WordsResolutionResult(
                words=None,
                exhausted=True,
                error_reason="QUOTA_EXCEEDED",
            )

        if status_code in (401, 403) or error_code in ("InvalidKey", "BadKey", "MissingKey"):
            return What3WordsResolutionResult(
                words=None,
                exhausted=True,
                error_reason="INVALID_KEY",
            )

        if 200 <= status_code < 300 and isinstance(payload, dict):
            raw_words = payload.get("words")
            if isinstance(raw_words, str) and raw_words.strip():
                cleaned = raw_words.strip().lstrip("/")
                return What3WordsResolutionResult(
                    words=f"///{cleaned}",
                    exhausted=False,
                    error_reason=None,
                )

        return What3WordsResolutionResult(words=None, exhausted=False, error_reason=None)

    @staticmethod
    def _safe_json_dict(response: httpx.Response) -> dict[str, object] | None:
        try:
            parsed = response.json()
            return parsed if isinstance(parsed, dict) else None
        except ValueError:
            return None
