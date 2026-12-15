---
okf_version: "0.1"
artifact: "decision-log"
project: "mayaGuideme"
priority: "critical"
updated_at: "2026-12-15T22:38:00Z"
---

# Project & Code Decision Log (Mandatory)

## Logged Decisions

### DEC-002 — Approve Pre-Launch Free-Tier Keys, BYOK Overrides, One-Time 24h Quota Pop-Ups & Release Branch Spec
- **Date:** `2026-12-15`
- **Who:** `SK & AI (Gemini) — Approved by SK`
- **Code / Artifact Touched:** `.okf/requirements/pre-launch-free-keys-byok-and-release-branch.yaml`, `.okf/manifest.json`
- **Decision:** Lock the BDD/Gherkin-in-YAML pre-launch specification requiring zero embedded developer or production secrets in the release APK, server-side shared free-tier Gemini and what3words keys on `POST /v1/spatial/reconcile`, encrypted user BYOK overrides, edge-triggered one-time-per-state-change 24-hour quota pop-up warnings (`QuotaClock` DI seam + Tink DataStore persistence), and `release/0.1.0` branch isolation.
- **Why:** Prevents public APK credential scraping and automated Google `AIza` key revocation, protects billing isolation at £0.00, avoids spamming users on every routing request during a 24-hour free-key outage, and gives AG deterministic seams for 1:1 pytest and JUnit BDD tests.
