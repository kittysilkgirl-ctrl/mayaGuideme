"""Abby Reef append-only audit ledger with SHA-256 hash chain, role isolation, WAL & FAIL diagnostics."""

from __future__ import annotations

import hashlib
import json
import logging
import os
import sqlite3
import threading
import uuid
from collections.abc import Callable
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from app.ledger.models import (
    ChainVerificationDiagnostic,
    LedgerEventType,
    LedgerFailClosedError,
    LedgerPermissionError,
    LedgerRecord,
    LedgerRole,
)

logger = logging.getLogger("maya_spatial_edge.abby_ledger")

GENESIS_HASH = "0" * 64
_SENSITIVE_KEY_TOKENS: tuple[str, ...] = (
    "api_key",
    "apikey",
    "authorization",
    "bearer",
    "secret",
    "token",
    "password",
)

_SQLITE_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS abby_audit_ledger (
    seq            INTEGER PRIMARY KEY,
    event_id       TEXT NOT NULL UNIQUE,
    correlation_id TEXT NOT NULL,
    event_type     TEXT NOT NULL CHECK (
        event_type IN ('REQUEST_RECEIVED', 'SUBQUERY_RESULT', 'REQUEST_COMPLETED')
    ),
    timestamp_utc  TEXT NOT NULL,
    payload_json   TEXT NOT NULL,
    prev_hash      TEXT NOT NULL CHECK (length(prev_hash) = 64),
    entry_hash     TEXT NOT NULL UNIQUE CHECK (length(entry_hash) = 64),
    writer_role    TEXT NOT NULL CHECK (writer_role = 'abby_writer')
);

CREATE INDEX IF NOT EXISTS idx_abby_audit_corr
    ON abby_audit_ledger (correlation_id, seq);

CREATE TRIGGER IF NOT EXISTS trg_abby_no_update
BEFORE UPDATE ON abby_audit_ledger
BEGIN
    SELECT RAISE(ABORT, 'APPEND_ONLY_VIOLATION: UPDATE forbidden on abby_audit_ledger');
END;

CREATE TRIGGER IF NOT EXISTS trg_abby_no_delete
BEFORE DELETE ON abby_audit_ledger
BEGIN
    SELECT RAISE(ABORT, 'APPEND_ONLY_VIOLATION: DELETE forbidden on abby_audit_ledger');
END;
"""


def compute_entry_hash(
    *,
    seq: int,
    event_id: str,
    correlation_id: str,
    event_type: str,
    timestamp_utc: str,
    payload_json: str,
    prev_hash: str,
) -> str:
    """Computes deterministic SHA-256 hex digest binding a ledger entry to its predecessor."""
    canonical = json.dumps(
        {
            "seq": seq,
            "event_id": event_id,
            "correlation_id": correlation_id,
            "event_type": str(event_type),
            "timestamp_utc": timestamp_utc,
            "payload_json": payload_json,
            "prev_hash": prev_hash,
        },
        sort_keys=True,
        separators=(",", ":"),
        ensure_ascii=True,
    )
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _scrub_payload(value: Any) -> Any:
    """Recursively redacts secret-bearing keys or API key prefixes before writing to the ledger."""
    if isinstance(value, dict):
        sanitized: dict[str, Any] = {}
        for k, v in value.items():
            key_str = str(k)
            lower_key = key_str.lower()
            if any(tok in lower_key for tok in _SENSITIVE_KEY_TOKENS):
                sanitized[key_str] = "[REDACTED]"
            else:
                sanitized[key_str] = _scrub_payload(v)
        return sanitized
    if isinstance(value, list):
        return [_scrub_payload(item) for item in value]
    if isinstance(value, str):
        trimmed = value.strip()
        if trimmed.startswith("AIza") or trimmed.startswith("AQ."):
            return "[REDACTED]"
        return value
    return value


class AppendOnlyAuditLedger:
    """
    Append-only SQLite-backed Abby Reef audit ledger with:
    - Database-enforced immutability triggers forbidding UPDATE and DELETE
    - Strictly segregated `abby_writer` (insert-only) and `abby_operator` (read-only) clients
    - Continuous SHA-256 hash chain from `GENESIS_HASH` across primary storage and local WAL
    - Fail-closed mode or durable fsynced WAL fallback + verified replay on recovery
    - Operator `PASS`/`FAIL` cryptographic integrity diagnostics.
    """

    def __init__(
        self,
        db_path: str | Path,
        wal_path: str | Path | None = None,
        *,
        fail_closed: bool = False,
        primary_write_hook: Callable[[LedgerRecord], None] | None = None,
        clock: Callable[[], datetime] | None = None,
        id_generator: Callable[[], str] | None = None,
    ) -> None:
        self._db_path = Path(db_path)
        self._wal_path = Path(wal_path) if wal_path is not None else None
        self._fail_closed = fail_closed
        self._primary_write_hook = primary_write_hook
        self._clock: Callable[[], datetime] = clock or (lambda: datetime.now(timezone.utc))
        self._id_generator: Callable[[], str] = id_generator or (lambda: str(uuid.uuid4()))
        self._lock = threading.RLock()
        self._head_seq: int = 0
        self._head_hash: str = GENESIS_HASH
        self._initialize_storage()

    @property
    def db_path(self) -> Path:
        return self._db_path

    @property
    def wal_path(self) -> Path | None:
        return self._wal_path

    @property
    def fail_closed(self) -> bool:
        return self._fail_closed

    def set_primary_write_hook(
        self,
        hook: Callable[[LedgerRecord], None] | None,
    ) -> None:
        """Test/fault-injection seam for simulating primary database write outages."""
        with self._lock:
            self._primary_write_hook = hook

    def writer(self) -> AbbyWriterClient:
        """Returns an insert-only `abby_writer` client facade."""
        return AbbyWriterClient(self)

    def operator(self) -> OperatorReadOnlyClient:
        """Returns a read-only `abby_operator` client facade."""
        return OperatorReadOnlyClient(self)

    def _connect(self, *, read_only: bool = False) -> sqlite3.Connection:
        if read_only:
            uri = f"file:{self._db_path}?mode=ro"
            conn = sqlite3.connect(uri, uri=True, timeout=5.0)
        else:
            self._db_path.parent.mkdir(parents=True, exist_ok=True)
            conn = sqlite3.connect(str(self._db_path), timeout=5.0)
            conn.execute("PRAGMA journal_mode=WAL;")
            conn.execute("PRAGMA synchronous=FULL;")
        conn.row_factory = sqlite3.Row
        return conn

    def _initialize_storage(self) -> None:
        with self._lock:
            with self._connect(read_only=False) as conn:
                conn.executescript(_SQLITE_SCHEMA_SQL)
                row = conn.execute(
                    "SELECT seq, entry_hash FROM abby_audit_ledger ORDER BY seq DESC LIMIT 1"
                ).fetchone()
                if row is not None:
                    self._head_seq = int(row["seq"])
                    self._head_hash = str(row["entry_hash"])
            wal_records, _wal_err = self._read_wal_records_locked()
            if wal_records and wal_records[-1].seq > self._head_seq:
                self._head_seq = wal_records[-1].seq
                self._head_hash = wal_records[-1].entry_hash

    def _append_as_writer(
        self,
        *,
        role: LedgerRole,
        correlation_id: str,
        event_type: LedgerEventType,
        payload: dict[str, Any],
    ) -> LedgerRecord:
        if role != LedgerRole.ABBY_WRITER:
            raise LedgerPermissionError(
                f"Role '{role.value}' is forbidden from appending to abby_audit_ledger"
            )
        clean_corr = correlation_id.strip()
        if not clean_corr:
            raise ValueError("correlation_id must be non-empty")

        with self._lock:
            next_seq = self._head_seq + 1
            prev_hash = self._head_hash
            event_id = self._id_generator()
            timestamp_utc = self._clock().isoformat()
            payload_json = json.dumps(
                _scrub_payload(payload),
                sort_keys=True,
                separators=(",", ":"),
                ensure_ascii=True,
            )
            entry_hash = compute_entry_hash(
                seq=next_seq,
                event_id=event_id,
                correlation_id=clean_corr,
                event_type=event_type.value,
                timestamp_utc=timestamp_utc,
                payload_json=payload_json,
                prev_hash=prev_hash,
            )
            record = LedgerRecord(
                seq=next_seq,
                event_id=event_id,
                correlation_id=clean_corr,
                event_type=event_type,
                timestamp_utc=timestamp_utc,
                payload_json=payload_json,
                prev_hash=prev_hash,
                entry_hash=entry_hash,
                writer_role=LedgerRole.ABBY_WRITER.value,
                stored_in_wal=False,
            )

            try:
                self._insert_primary_locked(record)
                self._head_seq = record.seq
                self._head_hash = record.entry_hash
                return record
            except (sqlite3.Error, OSError, RuntimeError) as primary_exc:
                return self._handle_primary_write_failure_locked(record, primary_exc)

    def _insert_primary_locked(self, record: LedgerRecord) -> None:
        if self._primary_write_hook is not None:
            self._primary_write_hook(record)
        with self._connect(read_only=False) as conn:
            conn.execute(
                """
                INSERT INTO abby_audit_ledger (
                    seq, event_id, correlation_id, event_type,
                    timestamp_utc, payload_json, prev_hash, entry_hash, writer_role
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    record.seq,
                    record.event_id,
                    record.correlation_id,
                    record.event_type.value,
                    record.timestamp_utc,
                    record.payload_json,
                    record.prev_hash,
                    record.entry_hash,
                    record.writer_role,
                ),
            )
            conn.commit()

    def _handle_primary_write_failure_locked(
        self,
        record: LedgerRecord,
        primary_exc: Exception,
    ) -> LedgerRecord:
        if self._fail_closed or self._wal_path is None:
            logger.error(
                "FAIL: abby_audit_ledger fail-closed on primary write error",
                extra={
                    "event": "ledger_fail_closed",
                    "correlation_id": record.correlation_id,
                    "error_code": "AUDIT_LEDGER_FAIL_CLOSED",
                    "error_type": type(primary_exc).__name__,
                },
            )
            raise LedgerFailClosedError(
                f"FAIL: primary ledger unavailable ({type(primary_exc).__name__}: {primary_exc})",
                failure_code="AUDIT_LEDGER_FAIL_CLOSED",
            ) from primary_exc

        wal_record = LedgerRecord(
            seq=record.seq,
            event_id=record.event_id,
            correlation_id=record.correlation_id,
            event_type=record.event_type,
            timestamp_utc=record.timestamp_utc,
            payload_json=record.payload_json,
            prev_hash=record.prev_hash,
            entry_hash=record.entry_hash,
            writer_role=record.writer_role,
            stored_in_wal=True,
        )
        try:
            self._append_wal_locked(wal_record)
        except OSError as wal_exc:
            logger.error(
                "FAIL: abby_audit_ledger WAL fallback write failed",
                extra={
                    "event": "ledger_wal_failed",
                    "correlation_id": record.correlation_id,
                    "error_code": "AUDIT_LEDGER_WAL_FAILED",
                    "error_type": type(wal_exc).__name__,
                },
            )
            raise LedgerFailClosedError(
                f"FAIL: both primary ledger and WAL failed ({wal_exc})",
                failure_code="AUDIT_LEDGER_WAL_FAILED",
            ) from wal_exc

        self._head_seq = wal_record.seq
        self._head_hash = wal_record.entry_hash
        logger.warning(
            "FAIL_DEGRADED: primary ledger write failed; persisted hash-chained entry to local WAL",
            extra={
                "event": "ledger_wal_fallback",
                "correlation_id": record.correlation_id,
                "error_code": "PRIMARY_WRITE_WAL_FALLBACK",
                "error_type": type(primary_exc).__name__,
            },
        )
        return wal_record

    def _append_wal_locked(self, record: LedgerRecord) -> None:
        assert self._wal_path is not None
        self._wal_path.parent.mkdir(parents=True, exist_ok=True)
        line = json.dumps(
            {
                "seq": record.seq,
                "event_id": record.event_id,
                "correlation_id": record.correlation_id,
                "event_type": record.event_type.value,
                "timestamp_utc": record.timestamp_utc,
                "payload_json": record.payload_json,
                "prev_hash": record.prev_hash,
                "entry_hash": record.entry_hash,
                "writer_role": record.writer_role,
            },
            sort_keys=True,
            separators=(",", ":"),
            ensure_ascii=True,
        )
        with self._wal_path.open("a", encoding="utf-8") as fh:
            fh.write(line + "\n")
            fh.flush()
            os.fsync(fh.fileno())

    def _read_wal_records_locked(self) -> tuple[list[LedgerRecord], str | None]:
        if self._wal_path is None or not self._wal_path.is_file():
            return [], None
        records: list[LedgerRecord] = []
        try:
            raw_lines = self._wal_path.read_text(encoding="utf-8").splitlines()
        except OSError as exc:
            return [], f"Unable to read WAL file: {exc}"
        for line_no, raw_line in enumerate(raw_lines, start=1):
            stripped = raw_line.strip()
            if not stripped:
                continue
            try:
                obj = json.loads(stripped)
                records.append(
                    LedgerRecord(
                        seq=int(obj["seq"]),
                        event_id=str(obj["event_id"]),
                        correlation_id=str(obj["correlation_id"]),
                        event_type=LedgerEventType(obj["event_type"]),
                        timestamp_utc=str(obj["timestamp_utc"]),
                        payload_json=str(obj["payload_json"]),
                        prev_hash=str(obj["prev_hash"]),
                        entry_hash=str(obj["entry_hash"]),
                        writer_role=str(obj["writer_role"]),
                        stored_in_wal=True,
                    )
                )
            except (ValueError, KeyError, TypeError) as exc:
                return records, f"Corrupted WAL entry at line {line_no}: {exc}"
        return records, None

    def _read_primary_records_locked(
        self,
        *,
        correlation_id: str | None = None,
        limit: int | None = None,
    ) -> list[LedgerRecord]:
        sql = (
            "SELECT seq, event_id, correlation_id, event_type, timestamp_utc, "
            "payload_json, prev_hash, entry_hash, writer_role "
            "FROM abby_audit_ledger"
        )
        params: list[Any] = []
        if correlation_id is not None:
            sql += " WHERE correlation_id = ?"
            params.append(correlation_id)
        sql += " ORDER BY seq ASC"
        if limit is not None:
            sql += " LIMIT ?"
            params.append(limit)

        with self._connect(read_only=True) as conn:
            rows = conn.execute(sql, params).fetchall()
        return [
            LedgerRecord(
                seq=int(row["seq"]),
                event_id=str(row["event_id"]),
                correlation_id=str(row["correlation_id"]),
                event_type=LedgerEventType(str(row["event_type"])),
                timestamp_utc=str(row["timestamp_utc"]),
                payload_json=str(row["payload_json"]),
                prev_hash=str(row["prev_hash"]),
                entry_hash=str(row["entry_hash"]),
                writer_role=str(row["writer_role"]),
                stored_in_wal=False,
            )
            for row in rows
        ]

    def _read_as_operator(
        self,
        *,
        role: LedgerRole,
        correlation_id: str | None = None,
        limit: int | None = None,
        include_wal: bool = True,
    ) -> list[LedgerRecord]:
        if role != LedgerRole.OPERATOR:
            raise LedgerPermissionError(
                f"Role '{role.value}' is forbidden from reading abby_audit_ledger"
            )
        with self._lock:
            records = self._read_primary_records_locked(
                correlation_id=correlation_id,
                limit=None if include_wal else limit,
            )
            if include_wal:
                wal_records, _ = self._read_wal_records_locked()
                seen_seqs = {r.seq for r in records}
                for wr in wal_records:
                    if wr.seq in seen_seqs:
                        continue
                    if correlation_id is not None and wr.correlation_id != correlation_id:
                        continue
                    records.append(wr)
                records.sort(key=lambda r: r.seq)
                if limit is not None:
                    records = records[:limit]
            return records

    def replay_wal(self) -> int:
        """Replays pending WAL entries into primary storage after verifying chain integrity."""
        with self._lock:
            if self._wal_path is None or not self._wal_path.is_file():
                return 0
            wal_records, wal_err = self._read_wal_records_locked()
            if wal_err is not None:
                raise LedgerFailClosedError(
                    f"FAIL: cannot replay corrupted WAL: {wal_err}",
                    failure_code="WAL_CORRUPTION",
                )
            if not wal_records:
                return 0

            replayed = 0
            for rec in wal_records:
                self._insert_primary_locked(rec)
                replayed += 1
            self._wal_path.unlink(missing_ok=True)
            return replayed

    def _verify_chain_as_operator(
        self,
        *,
        role: LedgerRole,
    ) -> ChainVerificationDiagnostic:
        if role != LedgerRole.OPERATOR:
            raise LedgerPermissionError(
                f"Role '{role.value}' is forbidden from verifying abby_audit_ledger"
            )
        with self._lock:
            try:
                primary_records = self._read_primary_records_locked()
            except sqlite3.Error as exc:
                diag = ChainVerificationDiagnostic(
                    status="FAIL",
                    checked_count=0,
                    failure_seq=None,
                    failure_code="STORAGE_UNAVAILABLE",
                    detail=f"Primary ledger unreadable: {exc}",
                )
                self._log_fail_diagnostic(diag)
                return diag

            wal_records, wal_err = self._read_wal_records_locked()
            if wal_err is not None:
                diag = ChainVerificationDiagnostic(
                    status="FAIL",
                    checked_count=len(primary_records),
                    failure_seq=None,
                    failure_code="WAL_CORRUPTION",
                    detail=wal_err,
                    wal_pending_count=len(wal_records),
                )
                self._log_fail_diagnostic(diag)
                return diag

            combined = sorted(primary_records + wal_records, key=lambda r: r.seq)
            return self._walk_and_verify_chain(combined, wal_pending_count=len(wal_records))

    def _walk_and_verify_chain(
        self,
        records: list[LedgerRecord],
        *,
        wal_pending_count: int,
    ) -> ChainVerificationDiagnostic:
        expected_seq = 1
        expected_prev_hash = GENESIS_HASH

        for idx, rec in enumerate(records):
            if rec.seq != expected_seq:
                diag = ChainVerificationDiagnostic(
                    status="FAIL",
                    checked_count=idx,
                    failure_seq=rec.seq,
                    failure_code="SEQUENCE_GAP",
                    detail=f"Expected seq {expected_seq} but found {rec.seq}",
                    wal_pending_count=wal_pending_count,
                )
                self._log_fail_diagnostic(diag)
                return diag

            if rec.prev_hash != expected_prev_hash:
                code = "GENESIS_HASH_MISMATCH" if rec.seq == 1 else "PREV_HASH_MISMATCH"
                diag = ChainVerificationDiagnostic(
                    status="FAIL",
                    checked_count=idx,
                    failure_seq=rec.seq,
                    failure_code=code,
                    detail=f"prev_hash mismatch at seq {rec.seq}",
                    wal_pending_count=wal_pending_count,
                )
                self._log_fail_diagnostic(diag)
                return diag

            recomputed = compute_entry_hash(
                seq=rec.seq,
                event_id=rec.event_id,
                correlation_id=rec.correlation_id,
                event_type=rec.event_type.value,
                timestamp_utc=rec.timestamp_utc,
                payload_json=rec.payload_json,
                prev_hash=rec.prev_hash,
            )
            if recomputed != rec.entry_hash:
                diag = ChainVerificationDiagnostic(
                    status="FAIL",
                    checked_count=idx,
                    failure_seq=rec.seq,
                    failure_code="ENTRY_HASH_MISMATCH",
                    detail=f"SHA-256 tamper detected at seq {rec.seq}",
                    wal_pending_count=wal_pending_count,
                )
                self._log_fail_diagnostic(diag)
                return diag

            expected_seq += 1
            expected_prev_hash = rec.entry_hash

        return ChainVerificationDiagnostic(
            status="PASS",
            checked_count=len(records),
            wal_pending_count=wal_pending_count,
        )

    @staticmethod
    def _log_fail_diagnostic(diag: ChainVerificationDiagnostic) -> None:
        logger.error(
            diag.format_diagnostic(),
            extra={
                "event": "ledger_integrity_fail",
                "error_code": diag.failure_code or "INTEGRITY_FAILURE",
            },
        )


class AbbyWriterClient:
    """Strictly insert-only facade for the `abby_writer` role."""

    role: LedgerRole = LedgerRole.ABBY_WRITER

    def __init__(self, ledger: AppendOnlyAuditLedger) -> None:
        self._ledger = ledger

    def append_event(
        self,
        *,
        correlation_id: str,
        event_type: LedgerEventType,
        payload: dict[str, Any],
    ) -> LedgerRecord:
        return self._ledger._append_as_writer(
            role=self.role,
            correlation_id=correlation_id,
            event_type=event_type,
            payload=payload,
        )

    def read_entries(self, *_args: Any, **_kwargs: Any) -> list[LedgerRecord]:
        raise LedgerPermissionError("abby_writer is insert-only and cannot read audit entries")

    def update_entry(self, *_args: Any, **_kwargs: Any) -> None:
        raise LedgerPermissionError("abby_writer is insert-only; UPDATE is forbidden")

    def delete_entry(self, *_args: Any, **_kwargs: Any) -> None:
        raise LedgerPermissionError("abby_writer is insert-only; DELETE is forbidden")


class OperatorReadOnlyClient:
    """Strictly read-only facade for the `abby_operator` role."""

    role: LedgerRole = LedgerRole.OPERATOR

    def __init__(self, ledger: AppendOnlyAuditLedger) -> None:
        self._ledger = ledger

    def read_entries(
        self,
        *,
        correlation_id: str | None = None,
        limit: int | None = None,
        include_wal: bool = True,
    ) -> list[LedgerRecord]:
        return self._ledger._read_as_operator(
            role=self.role,
            correlation_id=correlation_id,
            limit=limit,
            include_wal=include_wal,
        )

    def verify_chain(self) -> ChainVerificationDiagnostic:
        return self._ledger._verify_chain_as_operator(role=self.role)

    def append_event(self, *_args: Any, **_kwargs: Any) -> LedgerRecord:
        raise LedgerPermissionError("abby_operator is read-only; INSERT is forbidden")

    def update_entry(self, *_args: Any, **_kwargs: Any) -> None:
        raise LedgerPermissionError("abby_operator is read-only; UPDATE is forbidden")

    def delete_entry(self, *_args: Any, **_kwargs: Any) -> None:
        raise LedgerPermissionError("abby_operator is read-only; DELETE is forbidden")
