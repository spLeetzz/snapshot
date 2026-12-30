# Snapshot — Engineering Architecture & Non-Negotiable Invariants

Snapshot is an offline, distractor-proof visual-lock and zero-copy hardware video processing engine for Android (Kotlin + Jetpack Media3 + LiteRT + OpenGL ES 3.0).

## Non-Negotiable FFmpeg-Grade Invariants

1. **Zero-Copy Pixel Plane (DMA-BUF / `GL_TEXTURE_EXTERNAL_OES` only):**
   - Full-resolution decoded frames NEVER cross GPU -> CPU -> GPU during Pass 1 or Pass 3.
   - Pass 1 downscales on GPU via `SurfaceTexture.getTransformMatrix()` directly into a compact `480x480` proxy buffer for LiteRT.
   - Pass 3 decodes directly into Media3 `GlEffect` (`SnapshotGlEffect`) and encodes directly from the EGL encoder `Surface`.
2. **Microsecond Timebase (`Long ptsUs`, 1/1,000,000 s) Everywhere — NEVER `frameIndex / fps`:**
   - Android cameras record VFR (variable frame rate). Every detection, tracklet, Kalman prediction `dt`, Gaussian smoothing kernel, rate limit, presence FSM transition, and EDL cut boundary MUST operate strictly on `ptsUs: Long`.
   - Output video PTS MUST be strictly monotonic (`rebasedPtsUs > lastPtsUs`).
3. **Bounded Memory Ceiling (< 200 MB Peak RSS):**
   - Max 2-3 frames in flight; backpressure stalls upstream when downstream is busy.
   - Zero per-frame heap allocations inside GL render loops, AudioProcessor sample loops, and NMS hot paths (pre-allocate primitive arrays / DirectByteBuffers).
   - Pass 1 ML models (`YoloDetector`, `OsNetEmbedder`) MUST be explicitly `.close()`d before Pass 3 `Transformer` starts.
4. **Master Clock = Audio Sample Count on Cut Exports:**
   - When cuts exist (`AbsentPolicy.TRIM_AV`), audio drives output duration (`outPtsUs = samplesWritten * 1_000_000L / sampleRate`).
   - Every audio cut boundary gets a **3 ms raised-cosine fade-out / fade-in** (`round(0.003 * sampleRate)` samples per channel) to eliminate DC clicks/pops.
   - When no cuts exist (`SNAP_WIDE_KEEP_AUDIO` / `HOLD_FALLBACK_KEEP_AUDIO`), audio MUST be remuxed verbatim without re-encoding (`-c:a copy` / Media3 audio transmux).
5. **Immutable Disk Checkpoint Between Pass 1 and Pass 2/3:**
   - Pass 1 streams compact binary `TrackCache` (`SNPT` v1, ~60 bytes/frame) to app cache.
   - Changing margin, strict solo, safe-zone, or absent policy re-runs Pass 2 (`EdlCompiler`) in `< 10 ms` with zero re-decoding or ML re-runs.
6. **Classic Mobile Video Pitfalls — Mandatory Handling:**
   - Always apply `SurfaceTexture.getTransformMatrix()` (strips hardware stride padding `1088 -> 1080` and applies `tkhd` rotation).
   - Output muxer orientation hint MUST always be `0` (upright baked into pixels).
   - HDR 10-bit HLG/PQ inputs MUST tone-map cleanly to SDR BT.709 (Media3 `HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL` + explicit BT.709 output color info).
   - Atomic export: render to `cacheDir/part_<jobId>.mp4`, finalize `moov`, publish atomically via `MediaStore` (`IS_PENDING = 1 -> 0`), then delete temp file.
7. **Shift-Left Generality (Not Hardcoded to People):**
   - `TargetSpec` supports any COCO class (`classId: Int? = null` for class-agnostic / tap-anything) and `TrackingMode.LOCK_FOLLOW` or `TrackingMode.INVERSE_REDACT` (blur/pixelate target instead of cropping to it).
8. **Strict Singleton / Zero Dead Code / Zero Bloat:**
   - Use renowned libraries: Jetpack Media3 (`Transformer`, `ExoPlayer`, `GlEffect`), LiteRT (`litert`, `litert-gpu`), AndroidX `WorkManager`, Jetpack Compose Material 3.
   - No unused files, no placeholder stubs, no generic purple UI themes.
9. **CI-Only Android Builds (GitHub Actions — Zero Local Android Installs):**
   - NEVER install Android SDK, JDK, Gradle, or emulators on the developer's PC, and NEVER sideload/install onto the user's phone automatically.
   - All Gradle builds, unit tests, and debug APK compilation run exclusively in `.github/workflows/android-ci.yml` on GitHub Actions. Agents must commit on a feature branch, open a PR, and verify via GitHub Actions checks.

## Module Dependency Graph

```
:core-model   (Pure Kotlin JVM — immutable types, PtsUs, binary TrackCacheCodec, EdlPlan, interfaces)
     ▲
     ├── :core-engine  (Pure Kotlin JVM — PresenceStateMachine, TrackletSolver, TrajectoryPlanner, EdlCompiler, PcmSpliceEngine)
     ├── :core-ml      (Android — LiteRT YoloDetector, OsNetEmbedder, OnlineAssocTracker, ModelStore)
     ├── :core-media   (Android — Pass1ProxyAnalyzer, SnapshotGlEffect/GLSL, SpliceFadeAudioProcessor, Pass3RenderPipeline, AtomicMediaStorePublisher)
     ├── :core-worker  (Android — Serial FIFO WorkManager queue, ForegroundService, ThermalPacer, JobStore)
     └── :app          (Android Compose M3 — Share-sheet entry, 3-tap canvas, ExoPlayer live preview, QA anomaly chips, queue UI)
```
