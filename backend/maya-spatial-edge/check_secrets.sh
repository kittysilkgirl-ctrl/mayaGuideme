#!/usr/bin/env bash
set -euo pipefail

# Read-only Secret Manager readiness verifier for maya-spatial-edge (europe-west2 / London).
# Inspects version metadata ONLY (never calls `gcloud secrets versions access`),
# printing strictly PRESENT or MISSING for GEMINI_FREE_TIER_API_KEY and WHAT3WORDS_FREE_TIER_API_KEY.

PROJECT_ID="${PROJECT_ID:-mayaguideme-codebabe}"
REGION="${REGION:-europe-west2}"
SERVICE_NAME="${SERVICE_NAME:-maya-spatial-edge}"
GEMINI_FREE_SECRET_NAME="${GEMINI_FREE_SECRET_NAME:-GEMINI_FREE_TIER_API_KEY}"
W3W_FREE_SECRET_NAME="${W3W_FREE_SECRET_NAME:-WHAT3WORDS_FREE_TIER_API_KEY}"

ALLOW_MISSING=false
for arg in "$@"; do
  case "${arg}" in
    --allow-missing)
      ALLOW_MISSING=true
      ;;
    *)
      echo "Usage: $0 [--allow-missing]" >&2
      exit 2
      ;;
  esac
done

if ! command -v gcloud >/dev/null 2>&1; then
  echo "ERROR: gcloud CLI is not installed in PATH." >&2
  exit 1
fi

check_secret_presence() {
  local secret_name="$1"
  local enabled_version=""
  enabled_version="$(
    gcloud secrets versions list "${secret_name}" \
      --project="${PROJECT_ID}" \
      --filter="state=ENABLED" \
      --limit=1 \
      --format="value(name)" 2>/dev/null || true
  )"
  if [[ -n "${enabled_version}" ]]; then
    echo "PRESENT"
  else
    echo "MISSING"
  fi
}

echo "Checking Secret Manager readiness (project=${PROJECT_ID}, region=${REGION}, service=${SERVICE_NAME})..."

GEMINI_STATE="$(check_secret_presence "${GEMINI_FREE_SECRET_NAME}")"
W3W_STATE="$(check_secret_presence "${W3W_FREE_SECRET_NAME}")"

echo "${GEMINI_FREE_SECRET_NAME}: ${GEMINI_STATE}"
echo "${W3W_FREE_SECRET_NAME}: ${W3W_STATE}"

if [[ "${GEMINI_STATE}" != "PRESENT" || "${W3W_STATE}" != "PRESENT" ]]; then
  if [[ "${ALLOW_MISSING}" == "true" ]]; then
    exit 0
  fi
  exit 1
fi
