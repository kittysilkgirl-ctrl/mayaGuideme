#!/usr/bin/env bash
set -euo pipefail

# Deploy stateless maya-spatial-edge to Google Cloud Run (europe-west2 / London)
# Expects Google Secret Manager secrets: GEMINI_FREE_TIER_API_KEY and WHAT3WORDS_FREE_TIER_API_KEY
# Static APK Bearer auth (EDGE_API_KEY) is removed per DEC-003.

SERVICE_NAME="${SERVICE_NAME:-maya-spatial-edge}"
REGION="${REGION:-europe-west2}"
PROJECT_ID="${PROJECT_ID:-$(gcloud config get-value project 2>/dev/null)}"
GEMINI_MODEL="${GEMINI_MODEL:-gemini-flash-latest}"
GEMINI_FREE_SECRET_NAME="${GEMINI_FREE_SECRET_NAME:-GEMINI_FREE_TIER_API_KEY}"
W3W_FREE_SECRET_NAME="${W3W_FREE_SECRET_NAME:-WHAT3WORDS_FREE_TIER_API_KEY}"
EDGE_FREE_TIER_ENABLED="${EDGE_FREE_TIER_ENABLED:-true}"

if [[ -z "${PROJECT_ID}" ]]; then
  echo "ERROR: PROJECT_ID is not set and gcloud has no active project configured." >&2
  exit 1
fi

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"

echo "Deploying ${SERVICE_NAME} to Cloud Run (${REGION}) in project ${PROJECT_ID}..."

gcloud run deploy "${SERVICE_NAME}" \
  --quiet \
  --project "${PROJECT_ID}" \
  --region "${REGION}" \
  --source "${SCRIPT_DIR}" \
  --platform managed \
  --allow-unauthenticated \
  --ingress all \
  --min-instances 0 \
  --max-instances 5 \
  --memory 512Mi \
  --cpu 1 \
  --timeout 30s \
  --concurrency 40 \
  --set-env-vars "GEMINI_MODEL=${GEMINI_MODEL},EDGE_FREE_TIER_ENABLED=${EDGE_FREE_TIER_ENABLED},MAX_REQUEST_BODY_BYTES=262144,OVERPASS_USER_AGENT=MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)" \
  --set-secrets "GEMINI_FREE_TIER_API_KEY=${GEMINI_FREE_SECRET_NAME}:latest,WHAT3WORDS_FREE_TIER_API_KEY=${W3W_FREE_SECRET_NAME}:latest"

SERVICE_URL="$(gcloud run services describe "${SERVICE_NAME}" \
  --project "${PROJECT_ID}" \
  --region "${REGION}" \
  --format 'value(status.url)')"

echo "Deployed ${SERVICE_NAME} -> ${SERVICE_URL}"
