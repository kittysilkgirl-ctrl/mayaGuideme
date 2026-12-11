"""FastAPI entrypoint for maya-spatial-edge with Bearer auth and sanitized JSON logging."""

from __future__ import annotations

import hmac
import json
import logging
import time
from typing import Annotated

from fastapi import Depends, FastAPI, Header, HTTPException, Request, status

from app.clients.gemini_client import GeminiSpatialClient
from app.clients.overpass_client import OverpassClient
from app.config import Settings, get_settings
from app.schemas import HealthResponse, SpatialReconcileRequest, SpatialReconcileResponse
from app.services.reconciliation_service import ReconciliationService


class StructuredJsonFormatter(logging.Formatter):
    """Emits single-line structured JSON logs safe for Google Cloud Run Log Explorer."""

    _EXTRA_KEYS = (
        "event",
        "path",
        "method",
        "status_code",
        "latency_ms",
        "has_photo",
        "waypoint_count",
        "fallback_to_raw_gps",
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


def verify_bearer_token(
    authorization: Annotated[str | None, Header()] = None,
    settings: Settings = Depends(get_settings),
) -> None:
    """Enforces constant-time `Authorization: Bearer <EDGE_API_KEY>` verification."""
    expected_key = settings.EDGE_API_KEY.strip()
    if not expected_key:
        logger.error("edge_api_key_unconfigured", extra={"event": "auth_misconfigured"})
        raise HTTPException(
            status_code=status.HTTP_503_SERVICE_UNAVAILABLE,
            detail="Service authentication key is not configured",
        )

    if not authorization:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Missing Authorization Bearer token",
            headers={"WWW-Authenticate": "Bearer"},
        )

    scheme, _, token = authorization.partition(" ")
    if scheme.lower() != "bearer" or not token.strip():
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Malformed Authorization Bearer header",
            headers={"WWW-Authenticate": "Bearer"},
        )

    if not hmac.compare_digest(token.strip().encode("utf-8"), expected_key.encode("utf-8")):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid Bearer token",
            headers={"WWW-Authenticate": "Bearer"},
        )


def build_reconciliation_service(
    settings: Settings = Depends(get_settings),
) -> ReconciliationService:
    """Constructs the stateless Stage-2 reconciliation pipeline from typed settings."""
    overpass = OverpassClient(
        overpass_url=settings.OVERPASS_URL,
        user_agent=settings.OVERPASS_USER_AGENT,
        timeout_seconds=settings.OVERPASS_TIMEOUT_SECONDS,
        radius_m=settings.SEARCH_RADIUS_M,
        half_cone_deg=settings.VIEW_CONE_HALF_ANGLE_DEG,
    )
    gemini = GeminiSpatialClient(
        api_key=settings.GEMINI_API_KEY,
        model_name=settings.GEMINI_MODEL,
        timeout_seconds=settings.GEMINI_TIMEOUT_SECONDS,
    )
    return ReconciliationService(
        overpass_client=overpass,
        gemini_client=gemini,
        max_reconciled_drift_m=settings.MAX_RECONCILED_DRIFT_M,
    )


def create_app() -> FastAPI:
    """Creates and configures the FastAPI application."""
    application = FastAPI(
        title="maya-spatial-edge",
        version="0.1.0",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )

    @application.middleware("http")
    async def log_requests(request: Request, call_next):  # type: ignore[no-untyped-def]
        started = time.perf_counter()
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

    @application.post(
        "/v1/spatial/reconcile",
        response_model=SpatialReconcileResponse,
        dependencies=[Depends(verify_bearer_token)],
    )
    async def reconcile_spatial(
        payload: SpatialReconcileRequest,
        service: ReconciliationService = Depends(build_reconciliation_service),
    ) -> SpatialReconcileResponse:
        has_photo = payload.image_768_highpass_base64 is not None
        response = await service.reconcile(payload)
        logger.info(
            "spatial_reconciled",
            extra={
                "event": "spatial_reconciled",
                "has_photo": has_photo,
                "waypoint_count": len(response.comparable_waypoints),
                "fallback_to_raw_gps": response.fallback_to_raw_gps,
            },
        )
        return response

    return application


app = create_app()
