"""FastAPI entrypoint for maya-spatial-edge with consent gate, 24h free-tier pools, and zero-secret logging."""

from __future__ import annotations

import json
import logging
import time
from typing import Annotated

from fastapi import Depends, FastAPI, Header, HTTPException, Request, status
from fastapi.responses import JSONResponse

from app.clients.gemini_client import GeminiSpatialClient, SpatialQuotaHttpError
from app.clients.overpass_client import OverpassClient
from app.clients.what3words_client import What3WordsClient
from app.config import Settings, get_settings
from app.schemas import (
    HealthResponse,
    ReadinessResponse,
    SpatialReconcileQuotaErrorDto,
    SpatialReconcileRequest,
    SpatialReconcileResponse,
)
from app.services.rate_limiter import ChannelBucketLimits, SharedPoolRateLimiter
from app.services.reconciliation_service import ReconcileCallContext, ReconciliationService


class StructuredJsonFormatter(logging.Formatter):
    """Emits single-line structured JSON logs safe for Cloud Run without ever logging API keys."""

    _EXTRA_KEYS = (
        "event",
        "path",
        "method",
        "status_code",
        "latency_ms",
        "correlation_id",
        "has_photo",
        "visual_frame_used",
        "reconciliation_mode",
        "waypoint_count",
        "fallback_to_raw_gps",
        "gemini_scope",
        "w3w_scope",
        "what3words_exhausted",
        "error_code",
        "error_type",
    )

    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, object] = {
            "severity": record.levelname,
            "logger": record.name,
            "message": record.getMessage(),
        }
        for key in self._EXTRA_KEYS:
            if hasattr(record, key):
                payload[key] = getattr(record, key)
        return json.dumps(payload, separators=(",", ":"))


def _configure_logging() -> logging.Logger:
    root_logger = logging.getLogger("maya_spatial_edge")
    if not root_logger.handlers:
        handler = logging.StreamHandler()
        handler.setFormatter(StructuredJsonFormatter())
        root_logger.addHandler(handler)
    root_logger.setLevel(logging.INFO)
    root_logger.propagate = False
    return root_logger


logger = _configure_logging()


def get_rate_limiter(request: Request) -> SharedPoolRateLimiter:
    """Returns the application-scoped thread-safe 24-hour shared-pool rate limiter."""
    limiter = getattr(request.app.state, "rate_limiter", None)
    if isinstance(limiter, SharedPoolRateLimiter):
        return limiter
    created = SharedPoolRateLimiter()
    request.app.state.rate_limiter = created
    return created


def build_reconciliation_service(
    settings: Settings = Depends(get_settings),
    rate_limiter: SharedPoolRateLimiter = Depends(get_rate_limiter),
) -> ReconciliationService:
    """Constructs the Stage-2 reconciliation pipeline from typed environment settings."""
    overpass = OverpassClient(
        overpass_url=settings.OVERPASS_URL,
        user_agent=settings.OVERPASS_USER_AGENT,
        timeout_seconds=settings.OVERPASS_TIMEOUT_SECONDS,
        radius_m=settings.SEARCH_RADIUS_M,
        half_cone_deg=settings.VIEW_CONE_HALF_ANGLE_DEG,
    )
    shared_gemini_key = (
        settings.GEMINI_API_KEY.strip() or settings.GEMINI_FREE_TIER_API_KEY.strip()
    )
    gemini = GeminiSpatialClient(
        api_key=shared_gemini_key,
        model_name=settings.GEMINI_MODEL,
        timeout_seconds=settings.GEMINI_TIMEOUT_SECONDS,
    )
    what3words = What3WordsClient(
        endpoint_url=settings.WHAT3WORDS_URL,
        timeout_seconds=settings.WHAT3WORDS_TIMEOUT_SECONDS,
    )
    return ReconciliationService(
        overpass_client=overpass,
        gemini_client=gemini,
        what3words_client=what3words,
        rate_limiter=rate_limiter,
        shared_gemini_api_key=shared_gemini_key,
        shared_what3words_api_key=settings.WHAT3WORDS_FREE_TIER_API_KEY,
        edge_free_tier_enabled=settings.EDGE_FREE_TIER_ENABLED,
        free_tier_window_seconds=settings.FREE_TIER_WINDOW_SECONDS,
        gemini_bucket_limits=ChannelBucketLimits(
            per_install=settings.GEMINI_SHARED_PER_INSTALL_24H,
            per_ip=settings.GEMINI_SHARED_PER_IP_24H,
            global_pool=settings.GEMINI_SHARED_GLOBAL_24H,
        ),
        w3w_bucket_limits=ChannelBucketLimits(
            per_install=settings.W3W_SHARED_PER_INSTALL_24H,
            per_ip=settings.W3W_SHARED_PER_IP_24H,
            global_pool=settings.W3W_SHARED_GLOBAL_24H,
        ),
        max_reconciled_drift_m=settings.MAX_RECONCILED_DRIFT_M,
    )


def _extract_client_ip(request: Request) -> str:
    forwarded_for = request.headers.get("x-forwarded-for")
    if forwarded_for:
        first_hop = forwarded_for.split(",")[0].strip()
        if first_hop:
            return first_hop
    if request.client and request.client.host:
        return request.client.host
    return "unknown-ip"


def _validate_required_headers(
    x_consent_granted: str | None,
    x_correlation_id: str | None,
    x_maya_install_id: str | None,
) -> tuple[str, str]:
    if x_consent_granted is None or x_consent_granted.strip() != "true":
        raise SpatialQuotaHttpError(
            http_status=status.HTTP_403_FORBIDDEN,
            dto=SpatialReconcileQuotaErrorDto(
                error_code="CONSENT_REQUIRED",
                exhausted_service=None,
                exhausted_scope=None,
                retryable=False,
                resupply_window_hours=None,
            ),
        )

    correlation_id = (x_correlation_id or "").strip()
    if not correlation_id:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail="Missing required header X-Correlation-ID",
        )

    install_id = (x_maya_install_id or "").strip()
    if not install_id:
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail="Missing required header X-Maya-Install-Id",
        )

    return correlation_id, install_id


def create_app() -> FastAPI:
    """Creates and configures the FastAPI application."""
    application = FastAPI(
        title="maya-spatial-edge",
        version="0.1.0",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )
    application.state.rate_limiter = SharedPoolRateLimiter()

    @application.exception_handler(SpatialQuotaHttpError)
    async def handle_quota_http_error(
        _request: Request,
        exc: SpatialQuotaHttpError,
    ) -> JSONResponse:
        logger.warning(
            "spatial_quota_or_consent_rejected",
            extra={
                "event": "spatial_quota_or_consent_rejected",
                "status_code": exc.http_status,
                "error_code": exc.dto.error_code,
            },
        )
        return JSONResponse(
            status_code=exc.http_status,
            content=exc.dto.model_dump(),
        )

    @application.middleware("http")
    async def enforce_body_size_and_log(request: Request, call_next):  # type: ignore[no-untyped-def]
        started = time.perf_counter()
        settings_provider = application.dependency_overrides.get(get_settings, get_settings)
        active_settings: Settings = settings_provider()
        max_bytes = active_settings.MAX_REQUEST_BODY_BYTES

        if request.method in ("POST", "PUT", "PATCH"):
            content_length = request.headers.get("content-length")
            if content_length is not None:
                try:
                    if int(content_length) > max_bytes:
                        return JSONResponse(
                            status_code=status.HTTP_413_CONTENT_TOO_LARGE,
                            content={"detail": f"Request body exceeds {max_bytes} bytes"},
                        )
                except ValueError:
                    return JSONResponse(
                        status_code=status.HTTP_400_BAD_REQUEST,
                        content={"detail": "Malformed Content-Length header"},
                    )

            raw_body = await request.body()
            if len(raw_body) > max_bytes:
                return JSONResponse(
                    status_code=status.HTTP_413_CONTENT_TOO_LARGE,
                    content={"detail": f"Request body exceeds {max_bytes} bytes"},
                )

        response = await call_next(request)
        elapsed_ms = round((time.perf_counter() - started) * 1000.0, 2)
        logger.info(
            "http_request",
            extra={
                "event": "http_request",
                "method": request.method,
                "path": request.url.path,
                "status_code": response.status_code,
                "latency_ms": elapsed_ms,
            },
        )
        return response

    @application.get("/healthz", response_model=HealthResponse)
    @application.get("/health", response_model=HealthResponse)
    async def healthz() -> HealthResponse:
        return HealthResponse(status="ok")

    @application.get("/health/readiness", response_model=ReadinessResponse)
    async def readiness(
        settings: Settings = Depends(get_settings),
    ) -> ReadinessResponse:
        gemini_present = bool(
            settings.GEMINI_API_KEY.strip() or settings.GEMINI_FREE_TIER_API_KEY.strip()
        )
        w3w_present = bool(settings.WHAT3WORDS_FREE_TIER_API_KEY.strip())
        all_ready = settings.EDGE_FREE_TIER_ENABLED and gemini_present and w3w_present
        return ReadinessResponse(
            status="ready" if all_ready else "degraded",
            edge_free_tier_enabled=settings.EDGE_FREE_TIER_ENABLED,
            gemini_free_tier_secret="PRESENT" if gemini_present else "MISSING",
            what3words_free_tier_secret="PRESENT" if w3w_present else "MISSING",
        )

    @application.post(
        "/v1/spatial/reconcile",
        response_model=SpatialReconcileResponse,
    )
    async def reconcile_spatial(
        request: Request,
        payload: SpatialReconcileRequest,
        x_consent_granted: Annotated[str | None, Header()] = None,
        x_correlation_id: Annotated[str | None, Header()] = None,
        x_maya_install_id: Annotated[str | None, Header()] = None,
        x_gemini_api_key: Annotated[str | None, Header()] = None,
        x_what3words_api_key: Annotated[str | None, Header()] = None,
        service: ReconciliationService = Depends(build_reconciliation_service),
    ) -> SpatialReconcileResponse:
        correlation_id, install_id = _validate_required_headers(
            x_consent_granted=x_consent_granted,
            x_correlation_id=x_correlation_id,
            x_maya_install_id=x_maya_install_id,
        )
        user_gemini = (x_gemini_api_key or "").strip() or None
        user_w3w = (x_what3words_api_key or "").strip() or None

        call_ctx = ReconcileCallContext(
            install_id=install_id,
            client_ip=_extract_client_ip(request),
            user_gemini_api_key=user_gemini,
            user_what3words_api_key=user_w3w,
        )
        has_photo = payload.image_768_highpass_base64 is not None
        response = await service.reconcile(payload, context=call_ctx)
        logger.info(
            "spatial_reconciled",
            extra={
                "event": "spatial_reconciled",
                "correlation_id": correlation_id,
                "has_photo": has_photo,
                "visual_frame_used": response.visual_frame_used,
                "reconciliation_mode": response.reconciliation_mode,
                "waypoint_count": len(response.comparable_waypoints),
                "fallback_to_raw_gps": response.fallback_to_raw_gps,
                "gemini_scope": "USER_BYOK" if user_gemini else "SHARED_FREE_TIER",
                "w3w_scope": "USER_BYOK" if user_w3w else "SHARED_FREE_TIER",
                "what3words_exhausted": response.quota_status.what3words_exhausted,
            },
        )
        return response

    return application


app = create_app()
