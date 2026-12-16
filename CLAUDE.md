# Sculpzy

Android app (Galaxy S25 Ultra, SM8750): photo → 3D model, fully on-device (ONNX Runtime + QNN NPU).
Package id is still `com.triposr.mobile`.

## Rules
- On branch `sculpzy-model-swap` (the separate Sculpzy Lab app, competing models only): read `docs/SCULPZY_LAB.md` first; it holds everything about that work.
- Start by reading `docs/HANDOFF.md` (current state, plan, lessons); update it after each milestone.
- Every build has an `apk-N` git tag (restore points); list milestone builds in HANDOFF section 7.
- Answer the user in Hebrew.
- Only commercially permissive licenses (MIT/Apache/BSD/OFL). No non-commercial code or weights.
- Never claim something works without a real test (CI run, screenshot, or the user's device report).
- Work on branch `ccr-755aee2e-0wbwnj`; no PR unless asked. No model names in commits.
- After every app change: wait for CI "Build Sculpzy Android APK" and send the user the APK link.

## Layout
- `android/` app (Compose UI in `ui/`, `Services.kt` = downloads, updater, `RemoteConfig`, `Region`).
- `convert/` model conversion (own TripoSG code in `sg_model.py`); `legal_pages.py` builds `docs/*.html`.
- `docs/` legal texts, `PLAY_RELEASE.md` (store checklist), `ROADMAP.md`, `LEGAL.md`; `docs/future/` holds future tasks (one file each, index in its README).
- No local Gradle (offline): CI compiles. `ui-screenshots.yml` renders screens for review.

## Repositories
- This repo (`Makeo3D`) holds the code and is **private** (since 15.11.2026). Each build publishes itself to makeo3d-public (secret `PUBLIC_REPO_TOKEN`). Check builds through git: the `apk-N` tag on the commit, and the `qa-results` / `ui-screenshots` branches (commit message names the sha); logs through the GitHub tools, not the public API.
- `makeo3d-public` holds model releases, app builds, `config.json` (`min_build` switches old builds off), and the legal pages (Pages from `docs/`).
- Copy new model releases with its "Copy a release" workflow.
- Edit legal texts in `android/app/src/main/assets/legal/`, run `convert/legal_pages.py`, copy the html files to makeo3d-public `docs/`. Bump `Settings.TERMS_VERSION` on material changes.
