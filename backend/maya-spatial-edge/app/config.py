"""Typed environment configuration for maya-spatial-edge (zero hardcoded secrets)."""

from __future__ import annotations

from functools import lru_cache

from pydantic import Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    """Runtime settings loaded strictly from environment variables or a local .env file."""

    model_config = SettingsConfigDict(
        env_file=".env",
        env_file_encoding="utf-8",
        case_sensitive=True,
        extra="ignore",
    )

    EDGE_API_KEY: str = Field(default="")
    GEMINI_API_KEY: str = Field(default="")
    GEMINI_MODEL: str = Field(default="gemini-flash-latest")
    OVERPASS_URL: str = Field(default="https://overpass.openstreetmap.fr/api/interpreter")
    OVERPASS_USER_AGENT: str = Field(
        default="maya-spatial-edge/0.1 (+https://codebabe.dev; pedestrian-assist)"
    )
    OVERPASS_TIMEOUT_SECONDS: float = Field(default=6.0, gt=0.5, le=20.0)
    GEMINI_TIMEOUT_SECONDS: float = Field(default=15.0, gt=1.0, le=30.0)
    SEARCH_RADIUS_M: float = Field(default=150.0, gt=10.0, le=500.0)
    VIEW_CONE_HALF_ANGLE_DEG: float = Field(default=65.0, gt=10.0, le=180.0)
    MAX_RECONCILED_DRIFT_M: float = Field(default=200.0, gt=10.0, le=1000.0)


@lru_cache(maxsize=1)
def get_settings() -> Settings:
    """Returns cached process-wide settings."""
    return Settings()
