"""Typed environment configuration for maya-spatial-edge (zero hardcoded secrets)."""

from __future__ import annotations

from functools import lru_cache

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Runtime settings loaded strictly from environment variables / Secret Manager."""

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        case_sensitive=True,
        extra="ignore",
    )

    GEMINI_API_KEY: str = Field(default="")
    GEMINI_FREE_TIER_API_KEY: str = Field(default="")
    WHAT3WORDS_FREE_TIER_API_KEY: str = Field(default="")
    EDGE_FREE_TIER_ENABLED: bool = Field(default=True)
    MAX_REQUEST_BODY_BYTES: int = Field(default=262_144, ge=1024, le=1_048_576)

    FREE_TIER_WINDOW_SECONDS: int = Field(default=86_400, ge=60)
    GEMINI_SHARED_PER_INSTALL_24H: int = Field(default=25, ge=1)
    GEMINI_SHARED_PER_IP_24H: int = Field(default=60, ge=1)
    GEMINI_SHARED_GLOBAL_24H: int = Field(default=1_000, ge=1)
    W3W_SHARED_PER_INSTALL_24H: int = Field(default=25, ge=1)
    W3W_SHARED_PER_IP_24H: int = Field(default=60, ge=1)
    W3W_SHARED_GLOBAL_24H: int = Field(default=1_000, ge=1)

    GEMINI_MODEL: str = Field(default="gemini-flash-latest")
    GEMINI_TIMEOUT_SECONDS: float = Field(default=15.0, gt=1.0, le=30.0)

    WHAT3WORDS_URL: str = Field(default="https://api.what3words.com/v3/convert-to-3wa")
    WHAT3WORDS_TIMEOUT_SECONDS: float = Field(default=4.0, gt=0.5, le=15.0)

    OVERPASS_URL: str = Field(default="https://overpass.openstreetmap.fr/api/interpreter")
    OVERPASS_USER_AGENT: str = Field(
        default="MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)"
    )
    OVERPASS_TIMEOUT_SECONDS: float = Field(default=16.0, gt=0.5, le=25.0)
    SEARCH_RADIUS_M: float = Field(default=150.0, gt=10.0, le=500.0)
    VIEW_CONE_HALF_ANGLE_DEG: float = Field(default=65.0, gt=10.0, le=180.0)
    MAX_RECONCILED_DRIFT_M: float = Field(default=200.0, gt=10.0, le=1000.0)

    ABBY_LEDGER_ENABLED: bool = Field(default=False)
    ABBY_LEDGER_DB_PATH: str = Field(default="")
    ABBY_LEDGER_WAL_PATH: str = Field(default="")
    ABBY_LEDGER_FAIL_CLOSED: bool = Field(default=False)


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    """Returns cached process-wide settings."""
    return Settings()
