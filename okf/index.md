---
okf_version: "0.1"
project: "mayaGuideme"
display_name: "Maya Guide Me"
status: "active-prototype"
updated_at: "2026-12-24T20:46:00Z"
source_remote: "gdrive:thinkpad-dev/mayaGuideme/src"
---

# Maya Guide Me — OKF v0.1 Knowledge Index

**Maya Guide Me** (`mayaGuideme`) is an offline-first Android navigation, landmark capture, and grounding guidance application written in **Kotlin** and **Jetpack Compose** using Clean Architecture and MVVM principles.

This `index.md` is the progressive-disclosure entry point for AI collaborators and orchestration pipelines (such as Project Iris and Android Studio agents). Load only the concept and requirement files required for your current task.

## Quick Orientation
- **Platform:** Android (Kotlin + Jetpack Compose + Material 3 + CameraX)
- **Pinned Map SDK:** OSMDroid (`org.osmdroid:osmdroid-android:6.1.20`) hosted in Compose via `AndroidView` with custom Canvas `'X'` marker (`#E91E63`)
- **Pinned Secure Storage:** Jetpack Preferences DataStore (`androidx.datastore:datastore-preferences:1.3.0`) + Google Tink (`com.google.crypto.tink:tink-android` AEAD backed by Android Keystore) — replaces deprecated `EncryptedSharedPreferences`
- **Entry Point:** `maya.ui.MainActivity`
- **Active Hardware Service:** `com.mayaguideme.service.camera.CameraCaptureService`
- **Sync Bridge:** `~/projects/mayaGuideme` <-> `gdrive:thinkpad-dev/mayaGuideme` via `rclone` + Git `post-commit` hook
- **Grounding Copy (`strings.xml`):** *"Take your time capturing your surroundings."*

## Concept Map (Progressive Disclosure)
| Concept File | Scope | When to Load |
| :--- | :--- | :--- |
| `.okf/manifest.json` | Machine-readable inventory, file paths, module graph, and sync metadata | Cold-start ingestion by Project Iris, Android Studio, or automated indexers |
| `.okf/concepts/architecture.md` | Package structure, Clean Architecture/MVVM target state, and current vs. planned boundaries | Before creating new packages, services, repositories, or ViewModels |
| `.okf/concepts/camera-pipeline.md` | `CameraCaptureService`, `RawCaptureFrame`, CameraX lifecycle, rotation/memory handling, and planned 768px preprocessing | Any work on camera capture, image preprocessing, or landmark snapshots |
| `.okf/concepts/ui-and-permissions.md` | `MainActivity`, Compose state management, runtime `CAMERA` permission flow, floating preview card, and `FormFactorPreviews` | Any UI layout, state hoisting, or Compose preview work |
| `.okf/concepts/manifest-and-capabilities.md` | `AndroidManifest.xml` permissions (GPS, Camera, Foreground Services) and hardware feature flags | Any change involving Android permissions, background services, or device compatibility |
| `.okf/concepts/coding-rules.md` | Strict pacing rules from `gemini-code-guidence.md` (single-step builds, C#/WPF/Prism analogies, auto-fix boundaries) | **Always load before writing or modifying code** |

## Approved Requirements Map (Build & Execution Order)
| Requirement File | Scope | When to Load |
| :--- | :--- | :--- |
| `.okf/requirements/non-functional-requirements.yaml` | Cross-cutting Clean Architecture/MVVM/UDF rules, Maya brand colour palette, OSMDroid map contract, DataStore + Tink Keystore security & Auto Backup exclusions, panic-alert consent gate & UI-lock exemption, and self-healing standards | **Always load before writing or modifying code** |
| `.okf/requirements/first-run-consent-and-api-keys.yaml` | Mandatory first-run telemetry consent gate and optional BYOK Gemini / what3words API key setup backed by DataStore + Tink | First-run onboarding, consent persistence, or BYOK settings work |
| `.okf/requirements/app-launch-initial-state.yaml` | Post-consent launch sequence: BYOK check, neutral OSMDroid map with hidden empty readouts, and automatic live camera capture prompt | Launch screen state, initial map state, or startup permission gating |
| `.okf/requirements/camerax-and-location-update.yaml` | `Find Me` capture flow, `100.dp x 100.dp` grayscale thumbnail (replacing prototype `140.dp x 180.dp` Card), 768px Rec. 709 high-pass grayscale pipeline, atomic GPS+image dispatch, API 29+ guarded `CellInfoNr`, OSMDroid `'X'` marker, and HTTP 429 quota dialog | Core location capture, image preprocessing, map update, or quota handling |
| `.okf/requirements/edge-service-contract.yaml` | `POST /v1/resolve-location` headers and strict JSON schemas (`ResolveLocationRequest`, `ResolveLocationResponse`, `ResolveLocationError`) | Edge client networking, DTOs, or Cloud Run `maya-spatial-edge` service |
| `.okf/requirements/emergency-contact-settings.yaml` | **Superseded by `maya-send-me` (`DEC-007`).** Previously specified Material 3 modal dialog to configure trusted contact via Contact Picker or manual entry | Historical reference only |
| `.okf/requirements/send-a-friend-panic-alert.yaml` | **Superseded by `maya-send-me` (`DEC-007`).** Previously specified consent-gated silent `SEND_SMS` emergency dispatch | Historical reference only |
| `.okf/requirements/pre-launch-free-keys-byok-and-release-branch.yaml` | Zero-secret APK release gate, managed `maya-spatial-edge` free-tier pool, encrypted BYOK overrides, and 24-hour edge-triggered quota latches on `release/0.1.0` | Pre-launch release branch, quota warning latches, or `POST /v1/spatial/reconcile` headers |
| `.okf/requirements/rc2-gold-review-hardening.yaml` | `0.1.0-rc2` Gold-review hardening: calm sequential `OnboardingStep` (`ConsentRequired -> PermissionRequest -> Ready`), BYOK in Settings/429 only, accurate privacy/managed-edge/`Take your time` copy, default-hidden exact coordinates, and full reconciled grounding result surface vs honest `Local GPS fallback` | First-run onboarding order, privacy/copy disclosures, coordinate visibility, or reconciled result display |
| `.okf/requirements/rc3-thumbnail-and-warmup-polish.yaml` | `0.1.0-rc3` UX & latency polish: dedicated top-right `?`/`⚙` header row with non-overlapping persistent `100.dp` grayscale thumbnail, silent consent/online-gated `GET /health` Cloud Run pre-warm (`--min-instances 0`), and non-secret Secret Manager readiness check | Top overlay layout, capture thumbnail lifecycle, Cloud Run cold-start pre-warm, or Secret Manager readiness verification |
| `.okf/project-notes.md` | Plain-Markdown summary notes for first-run BYOK keys and mandatory telemetry consent | Quick onboarding/consent reference |

### RC4 Gold Honesty & OPSEC Additions (`0.1.0-rc4`)
- `.okf/requirements/rc4-gold-honesty-and-opsec-hardening.yaml` — Unified `lat/lon` + `what3words` hidden-by-default location-text toggle (`Show exact location text` / `Hide exact location text`) with auto-rehide, accuracy-gated `what3words` thresholds (`<=10m`, `>10..25m`, `>25m`) + drift hysteresis, geodesic OSMDroid uncertainty circle, masked `FLAG_SECURE` BYOK dialog without plaintext reveal, and server-attested `visual_frame_used` + `reconciliation_mode`.
- `.okf/concepts/gold-privacy-and-evidence-matrix.md` — Bullet-list code-traced evidence mapping every user-facing privacy, storage, log-allowlist, backup-exclusion, and BYOK TLS routing claim to exact files and tests.

### Top-Right SMS, MMS & Email Share HUD (`DEC-009` / Spec `DEC-005`)
- `.okf/requirements/share-location-sms.yaml` — Consent-gated `48.dp` top-right **SMS** HUD button: zero-permission Phone Contact Picker (API 37+ `ContactsPickerSessionContract.ACTION_PICK_CONTACTS` or API < 37 `Intent.ACTION_PICK`), `ShareRecipientConfirmDialog` with dialable phone validation, `BuildLocationSharePayloadUseCase` (`<= 4000ms` GPS timeout), and text-only `smsto:` handoff with zero camera capture or temp writes.
- `.okf/requirements/share-location-mms.yaml` — Consent-gated `48.dp` top-right **MMS** HUD button: zero-permission Phone Contact Picker, `ShareRecipientConfirmDialog`, 768px carrier-budgeted `<= 300 KB` combined B&W high-pass front-camera & `MapView` snapshots (`PixelCopy` with `Canvas` fallback) in `cacheDir/share_temp/`, and `FileProvider` + `ClipData` `ACTION_SEND_MULTIPLE` handoff.
- `.okf/requirements/share-location-email.yaml` — Consent-gated `48.dp` top-right **Email** HUD button: zero-permission Email Contact Picker, `ShareRecipientConfirmDialog` with email pattern validation, 1080px (`< 2160px`) Q88 B&W high-pass front-camera & `MapView` snapshots in `cacheDir/share_temp/`, and email-scoped `ACTION_SEND_MULTIPLE` handoff.
- **Superseded Requirements:** `.okf/requirements/maya-send-me.yaml`, `.okf/requirements/send-a-friend-panic-alert.yaml`, and `.okf/requirements/emergency-contact-settings.yaml` are marked `status: "superseded"` (retaining default-visible `showExactCoordinates = true` on the passive HUD).

### Map Safe-Area Centering, Accuracy Bounding Box & Encrypted Local Notes (`DEC-011`, `DEC-012`)
- `.okf/requirements/map-usability-and-accuracy-bounding-box.yaml` (`approved`) — Dynamic `onGloballyPositioned` safe-area vertical map centering (`offsetY`) below the top overlay without overriding manual user panning, plus a true geodesic `2R × 2R` `±accuracy` bounding box (`>= 2.0 m`) with a 1px hairline border and subtle dimmed outer scrim.
- `.okf/requirements/local-notes-and-encrypted-media-storage.yaml` (`approved`) — 100% on-device encrypted note-taking (`filesDir/encrypted_notes/`, Tink AEAD) and `StreamingAead` (`AES256_GCM_HKDF_4KB`) local media blobs (`filesDir/encrypted_media/<mediaId>.enc`) with backup/transfer exclusions and surgical corruption isolation.

### Emergency Services (Police & A&E) Overlay Resilience & Local Caching (`DEC-013` / Spec `DEC-007`, `DEC-014` / Spec `DEC-008`)
- `.okf/requirements/emergency-services-overlay-resilience-and-caching.yaml` (`approved`) — Ordered Overpass mirror failover (`overpass-api.de -> overpass.kumi.systems -> maps.mail.ru/osm/tools/overpass`) with bounded backoff & 18s budget, explicit `MayaGuideMe/0.1.0 (+https://maya.codebabe.dev)` User-Agent, `nwr` + `out center tags;` queries (`10 km -> 20 km` category fallback), Tink AES-256 encrypted local spatial POI cache (`24h` fresh / `7d` stale, Auto Backup excluded), and `1.5 s` debounced auto-refresh on validated Wi-Fi -> 5G network transitions.
- `.okf/requirements/emergency-poi-detail-sheet-resolution-and-101-fallback.yaml` (`approved`) — Per-field emergency POI detail sheet resolution (`addressState` & `phoneState`), deterministic `deriveLookupProgressText` header copy clearing immediately on completion, strict `2,500 ms` secondary enrichment timeout, `999`/`112`/`911` non-emergency slot rejection, UK Police `101` & NHS `111` fallbacks with jurisdiction guard, `poiId`-keyed Job cancellation, and zero-`CALL_PHONE` `ACTION_DIAL` handoff with `ActivityNotFoundException` fallback.

## Current Milestone Snapshot (2026-11-24)
- **Implemented:** CameraX `ImageCapture` service (`CameraCaptureService`), upright bitmap rotation with safe `ImageProxy` closing, `MainActivity` Compose UI with runtime `CAMERA` permission handling, `"Location"` trigger button, and prototype top-end floating landmark preview `Card` (`140.dp x 180.dp`, to be replaced by `100.dp x 100.dp` grayscale thumbnail).
- **Configured in Manifest (Not Yet Wired):** `INTERNET`, `ACCESS_FINE_LOCATION`, `ACCESS_COARSE_LOCATION`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_LOCATION`, `FOREGROUND_SERVICE_CAMERA`.
- **Missing Manifest & Resource Prerequisites for Approved Requirements:**
  - `<uses-permission android:name="android.permission.SEND_SMS" />` (silent panic SMS).
  - `<queries>` block (Android 11+ / API 30+ package visibility): `ACTION_SENDTO` (`mailto:`), `ACTION_SEND_MULTIPLE` (`image/*`), and `<package android:name="com.whatsapp" />`.
  - `<provider>` for `androidx.core.content.FileProvider` (`${applicationId}.fileprovider`) with `res/xml/file_paths.xml` scoped to `cache-path` for ephemeral panic photos.
  - Exclusions in `res/xml/backup_rules.xml` and `res/xml/data_extraction_rules.xml` for encrypted DataStore and Tink keyset files so Android Auto Backup never causes `AEADBadTagException` on restore.
- **Pinned Gradle Dependencies (Not Yet Wired):** `androidx.datastore:datastore-preferences:1.3.0`, `com.google.crypto.tink:tink-android`, `org.osmdroid:osmdroid-android:6.1.20`, Google Play Services Location (`play-services-location`).
- **Next Planned Layers (Iteration 1):** Define `ConsentAndKeyStore` domain interface + in-memory fake, build mandatory first-run consent dialog + optional BYOK setup, then wire concrete DataStore + Tink Keystore adapter behind the interface.
