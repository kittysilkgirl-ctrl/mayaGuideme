"""Tests verifying IoC seams, shared httpx.AsyncClient pooling, and deterministic ledger clocks."""

from __future__ import annotations

from datetime import datetime, timezone
from pathlib import Path
from types import SimpleNamespace

import httpx
import pytest
from fastapi.testclient import TestClient

from app.clients.http_pool import use_async_http_client
from app.config import Settings
from app.ledger.audit_ledger import AppendOnlyAuditLedger
from app.ledger.models import LedgerEventType
from app.main import _get_or_create_clients, create_app


@pytest.mark.anyio
async def test_use_async_http_client_reuses_injected_client_without_closing() -> None:
    async with httpx.AsyncClient() as shared:
        async with use_async_http_client(shared, httpx.Timeout(5.0)) as yielded:
            assert yielded is shared
        assert not shared.is_closed


@pytest.mark.anyio
async def test_use_async_http_client_creates_and_closes_ephemeral_client_when_none() -> None:
    captured: httpx.AsyncClient | None = None
    async with use_async_http_client(None, httpx.Timeout(5.0)) as ephemeral:
        captured = ephemeral
        assert not ephemeral.is_closed
    assert captured is not None
    assert captured.is_closed


def test_fastapi_lifespan_shares_httpx_client_and_reuses_singleton_clients() -> None:
    app = create_app()
    settings = Settings()
    with TestClient(app) as client:
        resp = client.get("/health")
        assert resp.status_code == 200
        assert isinstance(app.state.http_client, httpx.AsyncClient)

        fake_request = SimpleNamespace(app=app)
        first = _get_or_create_clients(fake_request, settings)  # type: ignore[arg-type]
        second = _get_or_create_clients(fake_request, settings)  # type: ignore[arg-type]
        assert first is second
        overpass, _gemini, w3w = first
        assert overpass._external_client is app.state.http_client
        assert w3w._external_client is app.state.http_client


def test_audit_ledger_uses_injected_clock_and_id_generator(tmp_path: Path) -> None:
    fixed_time = datetime(2026, 12, 25, 12, 0, 0, tzinfo=timezone.utc)
    ledger = AppendOnlyAuditLedger(
        db_path=tmp_path / "ledger.db",
        clock=lambda: fixed_time,
        id_generator=lambda: "fixed-event-id-1",
    )
    record = ledger.writer().append_event(
        correlation_id="corr-1",
        event_type=LedgerEventType.REQUEST_RECEIVED,
        payload={"has_photo": False},
    )
    assert record.event_id == "fixed-event-id-1"
    assert record.timestamp_utc == "2026-12-25T12:00:00+00:00"
    assert ledger.operator().verify_chain().status == "PASS"
