"""Typed models, roles, events, and exceptions for the Abby Reef append-only audit ledger."""

from __future__ import annotations

from dataclasses import dataclass
from enum import StrEnum
from typing import Literal


class LedgerEventType(StrEnum):
    """Canonical audit lifecycle events recorded per spatial reconciliation request."""

    REQUEST_RECEIVED = "REQUEST_RECEIVED"
    SUBQUERY_RESULT = "SUBQUERY_RESULT"
    REQUEST_COMPLETED = "REQUEST_COMPLETED"


class LedgerRole(StrEnum):
    """Strict least-privilege database/client roles for the Abby Reef audit ledger."""

    ABBY_WRITER = "abby_writer"
    OPERATOR = "abby_operator"


class LedgerPermissionError(PermissionError):
    """Raised when a role attempts an operation outside its append-only or read-only grant."""


class LedgerFailClosedError(RuntimeError):
    """Raised when primary ledger persistence fails in fail-closed mode or WAL fallback fails."""

    def __init__(self, message: str, failure_code: str = "LEDGER_WRITE_FAILED") -> None:
        super().__init__(message)
        self.failure_code = failure_code


@dataclass(frozen=True)
class LedgerRecord:
    """Immutable hash-chained entry stored in the Abby Reef append-only audit ledger."""

    seq: int
    event_id: str
    correlation_id: str
    event_type: LedgerEventType
    timestamp_utc: str
    payload_json: str
    prev_hash: str
    entry_hash: str
    writer_role: str = LedgerRole.ABBY_WRITER.value
    stored_in_wal: bool = False


@dataclass(frozen=True)
class ChainVerificationDiagnostic:
    """Structured PASS/FAIL diagnostic produced by operator ledger verification."""

    status: Literal["PASS", "FAIL"]
    checked_count: int
    failure_seq: int | None = None
    failure_code: str | None = None
    detail: str = "Hash chain verified intact"
    wal_pending_count: int = 0

    def format_diagnostic(self) -> str:
        if self.status == "PASS":
            return (
                f"PASS: verified {self.checked_count} entries "
                f"(wal_pending={self.wal_pending_count})"
            )
        seq_part = f"seq={self.failure_seq}" if self.failure_seq is not None else "seq=unknown"
        code_part = self.failure_code or "INTEGRITY_FAILURE"
        return (
            f"FAIL [{code_part}] at {seq_part} "
            f"(checked={self.checked_count}, wal_pending={self.wal_pending_count}): {self.detail}"
        )
