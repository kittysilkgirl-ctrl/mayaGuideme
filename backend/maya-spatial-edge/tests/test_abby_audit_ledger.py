"""Pytest suite for Slice 2: Abby Reef append-only audit ledger (DEC-016)."""

from __future__ import annotations

import json
import sqlite3
from pathlib import Path
from types import SimpleNamespace
from typing import Any

import httpx
import pytest
from fastapi.testclient import TestClient

from app.clients.gemini_client import GeminiSpatialClient
from app.clients.overpass_client import OverpassClient
from app.config import Settings, get_settings
from app.ledger.audit_ledger import (
    GENESIS_HASH,
    AppendOnlyAuditLedger,
    compute_entry_hash,
)
from app.ledger.models import (
    LedgerEventType,
    LedgerFailClosedError,
    LedgerPermissionError,
)
from app.main import build_reconciliation_service, create_app
from app.schemas import ComparableWaypoint, GeminiSpatialDraft, ReconciledLocation
from app.services.reconciliation_service import ReconciliationService


def test_role_isolation_abby_writer_insert_only_and_operator_read_only(tmp_path: Path) -> None:
    ledger = AppendOnlyAuditLedger(db_path=tmp_path / "abby_ledger.sqlite3")
    writer = ledger.writer()
    operator = ledger.operator()

    # abby_writer can append, but CANNOT read, update, or delete
    rec = writer.append_event(
        correlation_id="corr-role-1",
        event_type=LedgerEventType.REQUEST_RECEIVED,
        payload={"transport": "5G", "api_key": "AIzaSecretShouldBeScrubbed12345678901"},
    )
    assert rec.seq == 1
    assert rec.prev_hash == GENESIS_HASH
    assert "AIzaSecret" not in rec.payload_json
    assert "[REDACTED]" in rec.payload_json

    with pytest.raises(LedgerPermissionError):
        writer.read_entries()
    with pytest.raises(LedgerPermissionError):
        writer.update_entry(1, {})
    with pytest.raises(LedgerPermissionError):
        writer.delete_entry(1)

    # abby_operator can read & verify, but CANNOT append, update, or delete
    entries = operator.read_entries(correlation_id="corr-role-1")
    assert len(entries) == 1
    assert entries[0].entry_hash == rec.entry_hash
    diag = operator.verify_chain()
    assert diag.status == "PASS"
    assert diag.checked_count == 1
    assert diag.format_diagnostic().startswith("PASS:")

    with pytest.raises(LedgerPermissionError):
        operator.append_event(
            correlation_id="corr-role-1",
            event_type=LedgerEventType.REQUEST_COMPLETED,
            payload={},
        )
    with pytest.raises(LedgerPermissionError):
        operator.update_entry(1, {})
    with pytest.raises(LedgerPermissionError):
        operator.delete_entry(1)


def test_sqlite_triggers_and_postgres_schema_enforce_append_only_immutability(tmp_path: Path) -> None:
    db_file = tmp_path / "abby_immutable.sqlite3"
    ledger = AppendOnlyAuditLedger(db_path=db_file)
    ledger.writer().append_event(
        correlation_id="corr-imm-1",
        event_type=LedgerEventType.REQUEST_RECEIVED,
        payload={"ok": True},
    )

    with sqlite3.connect(str(db_file)) as conn:
        with pytest.raises(sqlite3.IntegrityError, match="APPEND_ONLY_VIOLATION"):
            conn.execute("UPDATE abby_audit_ledger SET payload_json = '{}' WHERE seq = 1")
        with pytest.raises(sqlite3.IntegrityError, match="APPEND_ONLY_VIOLATION"):
            conn.execute("DELETE FROM abby_audit_ledger WHERE seq = 1")

    schema_sql = Path(__file__).resolve().parents[1] / "app" / "ledger" / "schema.sql"
    ddl = schema_sql.read_text(encoding="utf-8")
    assert "GRANT INSERT ON TABLE abby_audit_ledger TO abby_writer" in ddl
    assert "GRANT SELECT ON TABLE abby_audit_ledger TO abby_operator" in ddl
    assert "BEFORE UPDATE ON abby_audit_ledger" in ddl
    assert "BEFORE DELETE ON abby_audit_ledger" in ddl


def test_sha256_hash_chain_and_fail_diagnostics_on_tampering(tmp_path: Path) -> None:
    db_file = tmp_path / "abby_chain.sqlite3"
    ledger = AppendOnlyAuditLedger(db_path=db_file)
    writer = ledger.writer()
    operator = ledger.operator()

    r1 = writer.append_event(
        correlation_id="corr-chain",
        event_type=LedgerEventType.REQUEST_RECEIVED,
        payload={"step": 1},
    )
    r2 = writer.append_event(
        correlation_id="corr-chain",
        event_type=LedgerEventType.SUBQUERY_RESULT,
        payload={"subquery": "overpass", "candidate_count": 3},
    )
    r3 = writer.append_event(
        correlation_id="corr-chain",
        event_type=LedgerEventType.REQUEST_COMPLETED,
        payload={"status": "OK"},
    )

    assert r1.prev_hash == GENESIS_HASH
    assert r2.prev_hash == r1.entry_hash
    assert r3.prev_hash == r2.entry_hash
    assert r3.entry_hash == compute_entry_hash(
        seq=r3.seq,
        event_id=r3.event_id,
        correlation_id=r3.correlation_id,
        event_type=r3.event_type.value,
        timestamp_utc=r3.timestamp_utc,
        payload_json=r3.payload_json,
        prev_hash=r3.prev_hash,
    )
    assert operator.verify_chain().status == "PASS"

    # Simulate out-of-band disk tampering bypassing triggers
    with sqlite3.connect(str(db_file)) as conn:
        conn.execute("DROP TRIGGER trg_abby_no_update")
        conn.execute(
            "UPDATE abby_audit_ledger SET payload_json = '{\"tampered\":true}' WHERE seq = 2"
        )
        conn.commit()

    fail_diag = operator.verify_chain()
    assert fail_diag.status == "FAIL"
    assert fail_diag.failure_code == "ENTRY_HASH_MISMATCH"
    assert fail_diag.failure_seq == 2
    assert fail_diag.format_diagnostic().startswith("FAIL [ENTRY_HASH_MISMATCH]")


def test_fail_closed_mode_raises_and_returns_http_503_fail_envelope(tmp_path: Path) -> None:
    ledger = AppendOnlyAuditLedger(
        db_path=tmp_path / "abby_fc.sqlite3",
        fail_closed=True,
        primary_write_hook=lambda _rec: (_ for _ in ()).throw(sqlite3.OperationalError("disk full")),
    )
    writer = ledger.writer()

    with pytest.raises(LedgerFailClosedError) as exc_info:
        writer.append_event(
            correlation_id="corr-fc",
            event_type=LedgerEventType.REQUEST_RECEIVED,
            payload={},
        )
    assert exc_info.value.failure_code == "AUDIT_LEDGER_FAIL_CLOSED"

    # Wire into FastAPI endpoint -> HTTP 503 with FAIL status envelope
    service = _build_stub_service(audit_writer=writer)
    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(
        GEMINI_FREE_TIER_API_KEY="stub-gemini",
        WHAT3WORDS_FREE_TIER_API_KEY="stub-w3w",
    )
    app.dependency_overrides[build_reconciliation_service] = lambda: service
    client = TestClient(app)

    res = client.post(
        "/v1/spatial/reconcile",
        headers={
            "X-Consent-Granted": "true",
            "X-Correlation-ID": "corr-fc-http",
            "X-Maya-Install-Id": "install-fc-1",
        },
        json=_sample_payload(),
    )
    assert res.status_code == 503
    assert res.json()["status"] == "FAIL"
    assert res.json()["error_code"] == "AUDIT_LEDGER_FAIL_CLOSED"


def test_wal_fallback_preserves_hash_chain_replays_cleanly_and_detects_wal_corruption(
    tmp_path: Path,
) -> None:
    wal_file = tmp_path / "abby_ledger.wal.jsonl"
    ledger = AppendOnlyAuditLedger(
        db_path=tmp_path / "abby_wal.sqlite3",
        wal_path=wal_file,
        fail_closed=False,
    )
    writer = ledger.writer()
    operator = ledger.operator()

    # Record 1 commits to primary DB
    r1 = writer.append_event(
        correlation_id="corr-wal",
        event_type=LedgerEventType.REQUEST_RECEIVED,
        payload={"ok": True},
    )
    assert r1.stored_in_wal is False

    # Primary DB fails -> Records 2 & 3 fall back to durable WAL keeping continuous SHA-256 chain
    ledger.set_primary_write_hook(
        lambda _rec: (_ for _ in ()).throw(sqlite3.OperationalError("primary offline"))
    )
    r2 = writer.append_event(
        correlation_id="corr-wal",
        event_type=LedgerEventType.SUBQUERY_RESULT,
        payload={"subquery": "overpass", "status": "OK"},
    )
    r3 = writer.append_event(
        correlation_id="corr-wal",
        event_type=LedgerEventType.REQUEST_COMPLETED,
        payload={"status": "OK"},
    )
    assert r2.stored_in_wal is True
    assert r3.stored_in_wal is True
    assert r2.prev_hash == r1.entry_hash
    assert r3.prev_hash == r2.entry_hash
    assert wal_file.is_file()

    diag_during_outage = operator.verify_chain()
    assert diag_during_outage.status == "PASS"
    assert diag_during_outage.checked_count == 3
    assert diag_during_outage.wal_pending_count == 2

    # Primary DB recovers -> replay WAL into primary storage and verify chain
    ledger.set_primary_write_hook(None)
    replayed = ledger.replay_wal()
    assert replayed == 2
    assert not wal_file.exists()

    diag_after_replay = operator.verify_chain()
    assert diag_after_replay.status == "PASS"
    assert diag_after_replay.checked_count == 3
    assert diag_after_replay.wal_pending_count == 0
    assert len(operator.read_entries(include_wal=False)) == 3

    # Corrupted WAL file triggers FAIL diagnostic
    wal_file.write_text("{corrupt-json\n", encoding="utf-8")
    corrupt_diag = operator.verify_chain()
    assert corrupt_diag.status == "FAIL"
    assert corrupt_diag.failure_code == "WAL_CORRUPTION"
    assert corrupt_diag.format_diagnostic().startswith("FAIL [WAL_CORRUPTION]")


def test_reconcile_endpoint_records_full_lifecycle_events_into_audit_ledger(tmp_path: Path) -> None:
    ledger = AppendOnlyAuditLedger(
        db_path=tmp_path / "abby_e2e.sqlite3",
        wal_path=tmp_path / "abby_e2e.wal.jsonl",
    )
    service = _build_stub_service(audit_writer=ledger.writer())
    app = create_app()
    app.dependency_overrides[get_settings] = lambda: Settings(
        GEMINI_FREE_TIER_API_KEY="stub-gemini",
        WHAT3WORDS_FREE_TIER_API_KEY="stub-w3w",
    )
    app.dependency_overrides[build_reconciliation_service] = lambda: service
    client = TestClient(app)

    res = client.post(
        "/v1/spatial/reconcile",
        headers={
            "X-Consent-Granted": "true",
            "X-Correlation-ID": "corr-e2e-42",
            "X-Maya-Install-Id": "install-e2e-1",
        },
        json=_sample_payload(),
    )
    assert res.status_code == 200

    operator = ledger.operator()
    entries = operator.read_entries(correlation_id="corr-e2e-42")
    event_types = [e.event_type for e in entries]
    assert event_types[0] == LedgerEventType.REQUEST_RECEIVED
    assert event_types[-1] == LedgerEventType.REQUEST_COMPLETED
    subqueries = [
        json.loads(e.payload_json)["subquery"]
        for e in entries
        if e.event_type == LedgerEventType.SUBQUERY_RESULT
    ]
    assert subqueries == ["overpass", "gemini", "what3words"]
    assert operator.verify_chain().status == "PASS"


def _sample_payload() -> dict[str, Any]:
    return {
        "capture_epoch_ms": 1_733_880_000_000,
        "image_768_highpass_base64": None,
        "gps_raw": {
            "latitude": 51.75200,
            "longitude": -1.25770,
            "accuracy_m": 12.0,
        },
        "camera_orientation": {
            "azimuth_deg": 0.0,
            "pitch_deg": 0.0,
            "roll_deg": 0.0,
        },
        "network_link": {"transport_type": "WIFI", "signal_strength_dbm": -60},
        "navigation_target": None,
    }


def _build_stub_service(audit_writer: Any) -> ReconciliationService:
    overpass_transport = httpx.MockTransport(
        lambda _req: httpx.Response(
            200,
            json={
                "elements": [
                    {
                        "type": "node",
                        "id": 101,
                        "lat": 51.75250,
                        "lon": -1.25770,
                        "tags": {"name": "Radcliffe Camera", "tourism": "attraction"},
                    }
                ]
            },
        )
    )
    overpass = OverpassClient(
        overpass_url="https://overpass.example/api/interpreter",
        user_agent="MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)",
        http_client=httpx.AsyncClient(transport=overpass_transport),
    )
    draft = GeminiSpatialDraft(
        reconciled_location=ReconciledLocation(latitude=51.75205, longitude=-1.25770, accuracy_m=5.0),
        street_address="Catte Street",
        confidence_score=0.9,
        fallback_to_raw_gps=False,
        comparable_waypoints=[
            ComparableWaypoint(
                name="Radcliffe Camera",
                category="tourism:attraction",
                latitude=51.75250,
                longitude=-1.25770,
                distance_m=42.0,
                bearing_deg=0.0,
            )
        ],
    )
    fake_genai = SimpleNamespace(
        models=SimpleNamespace(
            generate_content=lambda **_kw: SimpleNamespace(
                text=draft.model_dump_json(),
                parsed=draft,
            )
        )
    )
    gemini = GeminiSpatialClient(api_key="stub-gemini", genai_client=fake_genai)
    return ReconciliationService(
        overpass_client=overpass,
        gemini_client=gemini,
        audit_writer=audit_writer,
    )
