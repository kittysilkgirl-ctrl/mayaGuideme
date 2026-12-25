"""DRY async HTTP client context manager sharing an injected httpx.AsyncClient when provided."""

from __future__ import annotations

from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

import httpx


@asynccontextmanager
async def use_async_http_client(
    external_client: httpx.AsyncClient | None,
    timeout: httpx.Timeout,
) -> AsyncIterator[httpx.AsyncClient]:
    """Yields the injected shared `httpx.AsyncClient` or creates an ephemeral one when unset."""
    if external_client is not None:
        yield external_client
        return
    async with httpx.AsyncClient(timeout=timeout) as client:
        yield client
