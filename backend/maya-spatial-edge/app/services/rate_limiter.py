"""Thread-safe 24-hour rolling Per-Install, Per-IP, and Global shared-pool rate limiter."""

from __future__ import annotations

import threading
import time
from collections import deque
from collections.abc import Callable
from dataclasses import dataclass

from app.schemas import ExhaustedServiceLiteral


@dataclass(frozen=True)
class ChannelBucketLimits:
    """24-hour shared-pool caps for a single upstream service channel."""

    per_install: int
    per_ip: int
    global_pool: int


class _ChannelBuckets:
    """In-memory rolling timestamp deques for one service channel."""

    def __init__(self) -> None:
        self.by_install: dict[str, deque[float]] = {}
        self.by_ip: dict[str, deque[float]] = {}
        self.global_deque: deque[float] = deque()


class SharedPoolRateLimiter:
    """
    Thread-safe rolling 24-hour shared free-tier rate limiter.

    Evaluates Per-Install, Per-IP, and Global buckets atomically under a lock so
    rejected requests never consume capacity from sibling buckets, and personal
    BYOK requests bypass this limiter completely.
    """

    def __init__(
        self,
        window_seconds: int = 86_400,
        gemini_limits: ChannelBucketLimits = ChannelBucketLimits(25, 60, 1_000),
        w3w_limits: ChannelBucketLimits = ChannelBucketLimits(25, 60, 1_000),
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._window_seconds = float(window_seconds)
        self._limits: dict[ExhaustedServiceLiteral, ChannelBucketLimits] = {
            "GEMINI_SPATIAL": gemini_limits,
            "WHAT3WORDS": w3w_limits,
        }
        self._channels: dict[ExhaustedServiceLiteral, _ChannelBuckets] = {
            "GEMINI_SPATIAL": _ChannelBuckets(),
            "WHAT3WORDS": _ChannelBuckets(),
        }
        self._clock = clock
        self._lock = threading.Lock()

    def try_acquire(
        self,
        channel: ExhaustedServiceLiteral,
        install_id: str,
        client_ip: str,
        limits_override: ChannelBucketLimits | None = None,
        window_seconds_override: int | None = None,
    ) -> bool:
        """
        Attempts to reserve 1 unit from the shared 24-hour pool for `channel`.
        Returns True when allowed, or False if Per-Install, Per-IP, or Global cap is reached.
        """
        norm_install = install_id.strip() or "unknown-install"
        norm_ip = client_ip.strip() or "unknown-ip"
        effective_window = (
            float(window_seconds_override)
            if window_seconds_override is not None
            else self._window_seconds
        )

        with self._lock:
            now = self._clock()
            cutoff = now - effective_window
            buckets = self._channels[channel]
            limits = limits_override if limits_override is not None else self._limits[channel]

            self._prune_deque(buckets.global_deque, cutoff)
            install_dq = self._get_pruned_key_deque(buckets.by_install, norm_install, cutoff)
            ip_dq = self._get_pruned_key_deque(buckets.by_ip, norm_ip, cutoff)

            if (
                len(install_dq) >= limits.per_install
                or len(ip_dq) >= limits.per_ip
                or len(buckets.global_deque) >= limits.global_pool
            ):
                return False

            install_dq.append(now)
            ip_dq.append(now)
            buckets.global_deque.append(now)
            buckets.by_install[norm_install] = install_dq
            buckets.by_ip[norm_ip] = ip_dq
            return True

    def used_counts(
        self,
        channel: ExhaustedServiceLiteral,
        install_id: str,
        client_ip: str,
    ) -> tuple[int, int, int]:
        """Returns (per_install_used, per_ip_used, global_used) for deterministic inspection."""
        with self._lock:
            now = self._clock()
            cutoff = now - self._window_seconds
            buckets = self._channels[channel]
            self._prune_deque(buckets.global_deque, cutoff)
            inst_dq = self._get_pruned_key_deque(buckets.by_install, install_id.strip(), cutoff)
            ip_dq = self._get_pruned_key_deque(buckets.by_ip, client_ip.strip(), cutoff)
            return len(inst_dq), len(ip_dq), len(buckets.global_deque)

    @staticmethod
    def _prune_deque(dq: deque[float], cutoff: float) -> None:
        while dq and dq[0] <= cutoff:
            dq.popleft()

    @classmethod
    def _get_pruned_key_deque(
        cls,
        mapping: dict[str, deque[float]],
        key: str,
        cutoff: float,
    ) -> deque[float]:
        dq = mapping.get(key)
        if dq is None:
            return deque()
        cls._prune_deque(dq, cutoff)
        if not dq:
            mapping.pop(key, None)
        return dq
