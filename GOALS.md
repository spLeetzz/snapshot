# Snapshot — Engineering Goals & Swarm Checklist

> Persistent source of truth for architecture invariants, swarm task status, FFmpeg-engineer audits, and GitHub Actions CI verification.
> **Build policy:** Zero local Android SDK/JDK/Gradle installations on PC. All Android builds and unit tests run on **GitHub Actions** (`.github/workflows/android-ci.yml`).
> **Runtime decision:** Keep Kotlin + Jetpack Media3 + OpenGL ES 3.0 + LiteRT (VPU/GPU/NPU silicon handles all pixels; NDK C++20 NEON kernel reserved strictly if device profiling shows CPU proxy-prep/NMS > 3 ms/frame).

---

## Phase 0 — Environment & Foundation
- [x] Remove local Android SDK / JDK / Gradle toolchain from `/run/media/aditya/New Volume/android-dev`
- [x] Add `.github/workflows/android-ci.yml` (JDK 21 + Gradle 8.11.1 + unit tests + debug APK artifact)
- [x] Scaffold 6-module Android project (`/home/aditya/Code/snapshot`)
- [x] Write `ARCHITECTURE.md` (FFmpeg-engineer invariants: zero-copy OES, `ptsUs` VFR timebase, <200 MB RSS, audio sample-count master clock, atomic MediaStore publish, shift-left target generality)
- [x] Implement `:core-model` shared contracts (`Timebase`, `BoxPx`/`CropRectPx`, `DomainTypes`, `EdlPlan`, `Float16`, `TrackCacheCodec`, `EngineContracts`, `PipelineContracts`)
- [x] Create 6 isolated git worktrees under `/home/aditya/Code/snapshot-wt/`
- [x] Set up `GOALS.md` persistent checklist in repo

---

## Phase 1 — Parallel Capy Swarm Implementation & FFmpeg-Engineer Gatekeeper Audits
| # | Branch / Worktree | Capy Thread | Pass-1 Code | FFmpeg-Engineer Audit | Fixes Applied | Merged to `main` |
|---|---|---|---|---|---|---|
| 1 | `feat/engine-fsm-solver` | `jam_01MB4EXWMDCWX79Q8EH91SFMYK` | [x] `0abbcdd` | [x] 6 fixes flagged | [x] `8e2a3dc` | [x] Merged |
| 2 | `feat/engine-planner-edl` | `jam_01MB4EYEFHGW0TJC3T45KHX3A9` | [x] `5dcfcca` | [x] 4 fixes sent | [ ] In progress | [ ] |
| 3 | `feat/ml-litert-pipeline` | `jam_01MB4EYHY7MKX9YZPZ9P9PNQDJ` | [x] Committed | [x] 4 fixes prepared/sent | [ ] In progress | [ ] |
| 4 | `feat/media-gl-shaders` | `jam_01MB4EYNEKFTTZK5DPFM21NA3J` | [x] Committed | [x] 5 fixes sent | [ ] In progress | [ ] |
| 5 | `feat/media-pass1-pass3` | `jam_01MB4EYRXNSVW62EB4CDWXWD03` | [x] `91a31e6` | [x] 6 fixes sent | [ ] In progress | [ ] |
| 6 | `feat/worker-and-ui` | `jam_01MB4EYWGH6T1KR2H25XFG8P6M` | [x] `0009684` | [x] 5 fixes sent | [ ] In progress | [ ] |

---

## Phase 2 — FFmpeg-Engineer Audit Findings Log
- [x] **Audit 1 (`engine-fsm-solver`):** Fixed `ACQUIRING` rollback test/FSM sync, VFR `graceHoldUs` overshoot, prune `states`/`keepMask` sync, `trackId < 0` + same-frame split guard, `>= 3` negative gallery filter, binary-search `nearestFrameIndex`, accurate `TARGET_LEFT_FRAME` ptsUs -> **MERGED**.
- [ ] **Audit 2 (`engine-planner-edl`):** Fix non-strict accidental pillarboxing (`rateLimitWidthBidirectional`), VFR cut-tail overshoot + `mvhd` short-duration clamp, `cx` clamp on 0 intruders + wall-bias centering.
- [ ] **Audit 3 (`ml-litert-pipeline`):** Fix inverted heapsort polarity in `OnlineAssocTracker.sortByConfidenceDesc`, per-class track matching (`classId`), EMA velocity smoothing + coast damping, zero-alloc `embedTripletFromRgba128x256`.
- [ ] **Audit 4 (`media-gl-shaders`):** Fix `INVERSE_REDACT` blur sampling UV (`srcUV` not `uv`), inward horizontal edge feather (no 5px border smear), isotropic `vec2` redaction feather, destination-texel 1/8 Dual-Kawase downsample, exact `PcmSpliceEngine`-parity splice boundaries + short-segment fade clamping.
- [ ] **Audit 5 (`media-pass1-pass3`):** Fix non-existent `KEY_FRAME_RATE_FLOAT` (CI compile blocker), `glReadPixels` while FBO bound (not after unbinding to 0!), `Composition`-level `Effects` (not per-item!), drop `setAudioMimeType` on audio direct-copy + wire `targetBitrateBps`, dedicated `HandlerThread` for `SurfaceTexture`, process `size > 0` frames with `EOS`, API 31+ HDR->SDR Pass 1 decode.
- [ ] **Audit 6 (`worker-and-ui`):** Wire live ExoPlayer `GlEffect` preview seam (`previewEffectFactory` + Source/Preview toggle), wire `ThermalPacer` callback to Pass 1, smallest-area tap hit-test, live tracked crop overlay (instead of stale anchors), Android 14+ `READ_MEDIA_VISUAL_USER_SELECTED`.

---

## Phase 3 — Integration Wiring, GitHub Push & CI Green
- [ ] Verify diffs of Agents 2–6 fix commits and merge all 5 remaining branches into `main`
- [ ] Wire concrete DI graph in `SnapshotApplication.onCreate()` (`Pass1ProxyAnalyzer` + `LiteRtFrameMlEngine` + `EdlCompiler(TrackletSolver, PresenceStateMachine)` + `Pass3RenderPipeline(SnapshotGlEffect, SpliceFadeAudioProcessor)` + `previewEffectFactory`)
- [ ] Final full-repo static & API-signature audit (Media3 1.5.1, LiteRT 1.0.1, Compose BOM 2024.12.01, zero dead code)
- [ ] Push `main` to `spLeetzz/snapshot` on GitHub and iterate until GitHub Actions CI (`test`, `testDebugUnitTest`, `assembleDebug`) is 100% green with debug APK artifact
