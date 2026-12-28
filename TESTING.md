# Testing & Verification Guide

This project currently has no Android SDK or Kotlin compiler in this environment, so tests cannot be run here. Run them on your development machine with Android Studio or Gradle.

## Prerequisites

- Android Studio (Giraffe or later) or Gradle 8.x+
- Java 17 or 21
- An Android device or emulator (API 26+) for instrumentation tests
- Model files in `app/src/main/assets/models/` (see README.md) for pipeline tests

## 1. Run Unit Tests (no device needed)

These tests exercise pure math/logic — no Android, no ONNX, no bitmaps:

```
./gradlew :app:testDebugUnitTest
```

Tests are in:
- `app/src/test/java/com/naruba200/pose_speed_probe/BoxesMathTest.kt`
  - `smoothstep()` boundaries, midpoint, steepness
  - `percentile()` single element, empty, linear, interpolation
  - `Vec3` add/sub/mul/dot/cross/len/unit, zero-vector fallback
  - `clamp()` bounds and non-finite fallback
- `app/src/test/java/com/naruba200/pose_speed_probe/PipelineLogicTest.kt`
  - `iou()` identical, disjoint, partial overlap, containment
  - `guardMetrics()` torso/shoulder/hip ratios, core-inside count, corners inside/outside
  - `guardScore()` detection score weighting, tiny-box penalty, center-distance penalty

## 2. Build the APK (debug)

```
./gradlew :app:assembleDebug
```

This will fail if model files are missing (they are not in the repo). The build itself should succeed; runtime requires the ONNX models.

## 3. Before You Commit

Run this checklist:

```
# 1. Unit tests pass
./gradlew :app:testDebugUnitTest

# 2. Debug build compiles
./gradlew :app:assembleDebug

# 3. Lint (if configured)
./gradlew :app:lintDebug
```

## 4. Manual Verification of Optimizations

### Conditional flipped ensemble (speed)
- Load an easy, front-facing portrait. Analysis should be faster than before.
- Log `flipMerged` in the result: should be `false` for confident poses (`origUnc < 0.22`).
- Load a side-profile or ambiguous pose: `flipMerged` may be `true` (ensemble still runs).

### Variant pruning (speed)
- Check `runCount` in the result. For confident detections it should be 1 (just tight). For uncertain poses it may be 3–7.
- Compare against previous behavior: fewer `Pipeline` logs per image on easy cases.

### INT8 model support (speed)
- Quantize your ONNX models offline (see ONNX Runtime quantization docs).
- Place them as `models/rtmdet_nano_person_quantized.onnx`, etc.
- The app auto-detects `_quantized.onnx` variants and falls back to FP32.
- Expect ~2–4× inference speed on ARM CPUs with NEON dot-product.

### Person selection UI (accuracy — multi-person images)
- Load a photo with 2+ people. A "Chọn người" (Pick person) screen should appear showing thumbnail crops with confidence scores.
- Tapping a person runs full analysis on that person only.
- Tapping "Dùng người lớn nhất (tự động)" picks the highest-confidence detection automatically.
- Single-person images skip this screen and go straight to analysis.

### Iterative refinement pass (accuracy)
- Load an image where the detector box cuts off the head or feet.
- After the first analysis, a second `analyzeEnsemble` runs with an expanded `hintBox` that includes head/hands/feet.
- Check that the second result's boxes better cover the full body.
- `runCount` will be higher (two passes) but accuracy improves on cropped poses.

### Improved collapsed-torso guard (accuracy)
- Test with legs-pointing-at-camera poses (selfies, lying down).
- The ribcage box should no longer collapse onto the pelvis/tail when torso is implausibly short (< 10% of short image edge).

### Auto-improve tune (accuracy)
- On uncertain detections, boxes should be pulled more strongly toward the physical prior (shoulder width, torso length, etc.).
- Check that extreme box aspect ratios are reduced on low-confidence results.

### Anatomical constraints on manual box editing (accuracy)
- Drag a box's pitch (độ ngửa) beyond ±85° or lean (độ nghiêng) beyond ±45°.
- A toast warning appears: "Góc vượt quá giới hạn giải phẫu…"
- The angle is clamped but still applied — artists can exaggerate if desired.
- Same warnings appear when using the angle sliders in the parts panel.

### Pose estimator stub (framework only)
- `PoseEstimator.estimateJoints()` returns `null` until a 2D pose ONNX model is added.
- When you add a model (e.g. MoveNet), implement `estimateJoints()` in `Pipeline.kt` to return initial 2D joints that guide the InstantHMR crop.

## 5. Known Limitations

- **No Android SDK in this environment**: Cannot compile Kotlin or run instrumentation tests. Verify on your machine.
- **Model files excluded**: `rtmdet_nano_person.onnx`, `instanthmr-medium-fit2.onnx`, `mhr-body.onnx` are not in the repo. The app will not run without them.
- **INT8 quantization is offline**: You must quantize models yourself with ONNX Runtime tools; the app only auto-detects them.
- **CPU-only**: No GPU/NNAPI/XNNPACK (correctly avoided due to corruption on Dimensity 1050).
