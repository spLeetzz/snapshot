# Snapshot — Engineering Goals & Swarm Checklist

> Persistent source of truth for architecture invariants, swarm task status, FFmpeg-engineer audits, and GitHub Actions CI verification.
> **Build policy:** Zero local Android SDK/JDK/Gradle installations on PC. All Android builds and unit tests run on **GitHub Actions** (`.github/workflows/android-ci.yml`).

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

## Phase 1 — Parallel Capy Swarm Implementation (Free DeepSeek V4.1 Flash via CDP)
| # | Branch / Worktree | Capy Thread | Agent Status | Engineer Audit | Merged to `main` |
|---|---|---|---|---|---|
| 1 | `feat/engine-fsm-solver` | `jam_01MB4EXWMDCWX79Q8EH91SFMYK` | [ ] Working | [ ] Pending | [ ] |
| 2 | `feat/engine-planner-edl` | `jam_01MB4EYEFHGW0TJC3T45KHX3A9` | [ ] Working | [ ] Pending | [ ] |
| 3 | `feat/ml-litert-pipeline` | `jam_01MB4EYHY7MKX9YZPZ9P9PNQDJ` | [ ] Working | [ ] Pending | [ ] |
| 4 | `feat/media-gl-shaders` | `jam_01MB4EYNEKFTTZK5DPFM21NA3J` | [ ] Working | [ ] Pending | [ ] |
| 5 | `feat/media-pass1-pass3` | `jam_01MB4EYRXNSVW62EB4CDWXWD03` | [ ] Working | [ ] Pending | [ ] |
| 6 | `feat/worker-and-ui` | `jam_01MB4EYWGH6T1KR2H25XFG8P6M` | [ ] Working | [ ] Pending | [ ] |

---

## Phase 2 — FFmpeg-Engineer Gatekeeper Audit (Every Line Reviewed Before Merge)
- [ ] **Audit 1 (`engine-fsm-solver`):** Strictly `ptsUs`-driven FSM transitions, trailing `GRACE_HOLD` rollback, tracklet splitting, `box_containment` partial-box rejection, 75th-percentile FP16 Re-ID, class-agnostic support
- [ ] **Audit 2 (`engine-planner-edl`):** VFR time-domain Gaussian smoothing, shift-first Strict Solo + 8% deadband + bidirectional rate-limit & `_envelopeWiden`, monotonic `outputPtsUs`, 3 ms raised-cosine `PcmSpliceEngine` zero-alloc hot loop
- [ ] **Audit 3 (`ml-litert-pipeline`):** Memory-mapped `.tflite` loading, GPU delegate + CPU fallback, explicit `.close()` releasing native buffers, zero per-frame allocs in `YoloDetector`/`OsNetEmbedder`, VFR `dtSec` Kalman `OnlineAssocTracker`
- [ ] **Audit 4 (`media-gl-shaders`):** Bounded `texturePoolCapacity = 2`, 1/8-res Dual-Kawase FBO reuse, Catmull-Rom cubic sampling, 10 px horizontal edge feather, `INVERSE_REDACT` mode, zero-alloc `SpliceFadeAudioProcessor`
- [ ] **Audit 5 (`media-pass1-pass3`):** `SurfaceTexture.getTransformMatrix()` stride/rotation handling, HDR->SDR OpenGL tone-mapping, direct audio copy when `canDirectCopyAudio == true`, `ModelStore.close()` before Pass 3, atomic `IS_PENDING` MediaStore publish
- [ ] **Audit 6 (`worker-and-ui`):** Serial FIFO `UniqueWork` (1 VPU pipeline at a time), `FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING`, thermal pacing, clean Material 3 Google-styled UI (no purple), 3-tap flow + `ACTION_SEND` share-sheet entry + QA anomaly chips

---

## Phase 3 — Integration Wiring, GitHub Push & CI Green
- [ ] Merge all 6 audited branches into `main`
- [ ] Wire concrete DI graph (`SnapshotApp` -> `Pass1ProxyAnalyzer` + `EdlCompiler(TrackletSolver, PresenceStateMachine)` + `Pass3RenderPipeline(SnapshotGlEffect, SpliceFadeAudioProcessor)` + `SnapshotWorkQueue`)
- [ ] Final full-repo audit (imports, Media3 1.5.1 / LiteRT 1.0.1 API signatures, zero dead code, permissions)
- [ ] Push `main` to `spLeetzz/snapshot` on GitHub (once repo is created) and verify GitHub Actions CI (`test`, `testDebugUnitTest`, `assembleDebug`) passes 100% green
- [ ] Fix any CI compile/test issues until debug APK artifact builds cleanly
