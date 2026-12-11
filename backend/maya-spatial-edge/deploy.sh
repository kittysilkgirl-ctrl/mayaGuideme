#!/usr/bin/env bash
set -euo pipefail

# Deploy stateless maya-spatial-edge to Google Cloud Run (europe-west2 / London)
# Expects Google Secret Manager secrets: GEMINI_API_KEY and EDGE_API_KEY

SERVICE_NAME="${SERVICE_NAME:-maya-spatial-edge}"
REGION="${REGION:-europe-west2}"
PROJECT_ID="${PROJECT_ID:-$(gcloud config get-value project 2>/dev/null)}"
GEMINI_MODEL="${GEMINI_MODEL:-gemini-flash-latest}"
GEMINI_SECRET_NAME="${GEMINI_SECRET_NAME:-GEMINI_API_KEY}"
EDGE_SECRET_NAME="${EDGE_SECRET_NAME:-EDGE_API_KEY}"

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
  --set-env-vars "GEMINI_MODEL=${GEMINI_MODEL}" \
  --set-secrets "GEMINI_API_KEY=${GEMINI_SECRET_NAME}:latest,EDGE_API_KEY=${EDGE_SECRET_NAME}:latest"

SERVICE_URL="$(gcloud run services describe "${SERVICE_NAME}" \
  --project "${PROJECT_ID}" \
  --region "${REGION}" \
  --format 'value(status.url)')"

echo "Deployed ${SERVICE_NAME} -> ${SERVICE_URL}"
