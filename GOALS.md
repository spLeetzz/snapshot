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
| 1 | `feat/engine-fsm-solver` | `jam_01MB4EXWMDCWX79Q8EH91SFMYK` | [x] `0abbcdd` | [x] 6 fixes | [x] `8e2a3dc` | [x] Merged |
| 2 | `feat/engine-planner-edl` | `jam_01MB4EYEFHGW0TJC3T45KHX3A9` | [x] `5dcfcca` | [x] 4 fixes | [x] `80f041e` | [x] Merged |
| 3 | `feat/ml-litert-pipeline` | `jam_01MB4EYHY7MKX9YZPZ9P9PNQDJ` | [x] `8875ab8` | [x] 4 fixes | [x] `3436714` | [x] Merged |
| 4 | `feat/media-gl-shaders` | `jam_01MB4EYNEKFTTZK5DPFM21NA3J` | [x] `5039480` | [x] 5 fixes | [x] `bbf1f20` | [x] Merged |
| 5 | `feat/media-pass1-pass3` | `jam_01MB4EYRXNSVW62EB4CDWXWD03` | [x] `91a31e6` | [x] 6 fixes | [x] `2d0da1f` | [x] Merged |
| 6 | `feat/worker-and-ui` | `jam_01MB4EYWGH6T1KR2H25XFG8P6M` | [x] `0009684` | [x] 5 fixes | [x] `7e21321` | [x] Merged |

---

## Phase 2 — FFmpeg-Engineer Audit Findings Log (30/30 Fixed)
- [x] **Audit 1 (`engine-fsm-solver`):** Consistent `ACQUIRING` rollback, VFR `graceHoldUs` overshoot check, prune `states`/`keepMask` sync, `trackId < 0` + same-frame split guard, `>= 3` negative gallery filter, binary-search `nearestFrameIndex`, accurate `TARGET_LEFT_FRAME` ptsUs.
- [x] **Audit 2 (`engine-planner-edl`):** Non-strict aspect ratio invariant (no accidental pillarboxing), VFR cut-tail cap + short `mvhd` duration floor, `cx` clamp on 0 intruders + flank wall-bias centering.
- [x] **Audit 3 (`ml-litert-pipeline`):** Fixed inverted heapsort polarity in `OnlineAssocTracker.sortByConfidenceDesc`, per-class track matching (`classId`), EMA velocity smoothing + unmatched coast damping, zero-alloc `embedTripletFromRgba128x256` & `embedSingleFromRgba128x256`.
- [x] **Audit 4 (`media-gl-shaders`):** Fixed `INVERSE_REDACT` blur sampling UV (`srcUV`), inward 10 px horizontal edge feather, isotropic `vec2` redaction feather, destination-texel 1/8 Dual-Kawase downsample, exact `PcmSpliceEngine`-parity splice boundaries + short-segment fade clamping.
- [x] **Audit 5 (`media-pass1-pass3`):** Safe `KEY_FRAME_RATE` reader, `glReadPixels` while FBO bound, `Composition`-level `Effects`, omit `setAudioMimeType` on audio direct-copy + wire `VideoEncoderSettings` bitrate/GOP, dedicated `HandlerThread` for `SurfaceTexture`, process `size > 0` frames with `EOS`, API 31+ HDR->SDR Pass 1 decode.
- [x] **Audit 6 (`worker-and-ui`):** Wired live ExoPlayer `GlEffect` preview seam (`previewEffectFactory` + Source/Preview toggle + 9:16 stage aspect & overlay gating), `ThermalPacer` stride callback, smallest-area tap hit-test, live tracked crop overlay, Android 14+ `READ_MEDIA_VISUAL_USER_SELECTED`.

---

## Phase 3 — Integration Wiring, GitHub Push & CI Green
- [x] Merge all 6 audited branches into `main`
- [x] Wire concrete DI graph (`LiteRtFrameMlEngine` + `SnapshotApplication.onCreate()` -> Pass 1/2/3 + live `SnapshotGlEffect` preview + `ThermalPacer` stride control)
- [x] Pre-push static audit (`R.string.*` parity, `@OptIn(UnstableApi::class)`, `unitTests.isReturnDefaultValues = true`)
- [x] Hardened Pass 1 EGL/GPU thread affinity (`SnapshotPass1` pinned thread + `EglProxySurface.withEglCurrent`), ExoPlayer `setVideoEffects` pre-`prepare()` + `VideoMetadataProber` upright sizing, and `ThermalPacer` API 30 safety
- [x] Push `main` to `spLeetzz/snapshot` on GitHub and verify GitHub Actions CI (`test`, `testDebugUnitTest`, `assembleDebug`) passes 100% green (`52867725448`)
- [x] Remove 6 merged worktrees under `/home/aditya/Code/snapshot-wt/` and delete merged local/remote `feat/*` branches

---

## Phase 4 — Commercial-Safe LiteRT Models & On-Device ADB Verification
- [x] Replace AGPL/academic models with permissive commercial-safe alternatives (`YOLOv9-T` MIT + Intel Open Model Zoo `person-reidentification-retail-0287` Apache-2.0) and add `THIRD_PARTY_LICENSES.md`
- [x] Run `.github/workflows/export-models.yml` (`52874476318`) to export and verify `yolov9t_fp16.tflite` (`[1,480,480,3] -> [1,84,4725]`, `max_diff=0.003357`) and `reid_osnet_0287_fp16.tflite` (`[1,256,128,3] -> [1,256]`, `cos_sim=1.000000`, `max_diff=0.000003`, finite on zero crops)
- [x] Bundle verified commercial-safe `.tflite` models into `app/src/main/assets/` (uncompressed `noCompress` for zero-copy `FileChannel.map` in `ModelStore`)
- [ ] Build debug APK with bundled models via `Android CI` and test end-to-end Pass 1/2/3 + live preview + audio splice + MediaStore publish on Redmi Note 8 Pro via ADB

- [x] Export & bundle `yolov9t_320.tflite` (320x320 `[1, 2100, 84]` channels-last) + `reid_osnet_0287.tflite` with DRQ/FP32 parity benchmark (`52879765793`)
- [x] Ship Undo/Redo (`StudioEditHistory`), `BackHandler`, live GL preview provider, GPU failure cache, LUT pixel prep & adaptive 10/20 FPS Pass 1 (`9191f0a`)
