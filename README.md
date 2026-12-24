# Hộp Dựng Hình (Alot of Boxes)

Android app (pure Kotlin, no Flutter) that attaches a skeleton plus ribcage and
pelvis construction boxes to a reference image for drawing practice.

Version 2.0.0. Pick an image, use the bundled sample, or share an image/post
from another app (for example X); the app finds the person and draws the
skeleton and boxes automatically. Each part can be shown/hidden, recoloured,
and adjusted for line width and opacity. Boxes are edited in 3D: move, resize,
rotate (yaw) and tilt (pitch) with separate handles, plus 360-degree sliders.
Results can be saved in-app, shared, and deleted (one/many/all). Default
colours and line settings live on the home screen.

New in v2: drawing-reference filters (original, grayscale, pencil sketch,
contrast, background blur that follows the skeleton), horizontal/vertical
flip of the whole scene (pixels, joints, boxes and manual edits), a
proportion grid, editable joints, and saving results to the device gallery.
Filters run on the analysis bitmap after pose estimation, so coordinates
never move when a filter changes.

## Models are not in this repository

Model weights, APKs, keystores and private images are intentionally excluded.
To build a runnable app, place these files in `app/src/main/assets/models/`:

- `rtmdet_nano_person.onnx` (person detector)
- `instanthmr-medium-fit2.onnx` (InstantHMR fit)
- `mhr-body.onnx` (body/joints)

and a sample image at `app/src/main/assets/sample.jpg`. Launcher icon PNGs
(`app/src/main/res/mipmap-*/ic_launcher.png` and the
`drawable-nodpi/ic_launcher_foreground.png` adaptive-icon foreground) are
also not committed because this snapshot push is text-only; the adaptive
icon XML, its background colour, and a vector foreground stand-in
(`res/drawable/ic_launcher_foreground.xml`) are committed so the project
still builds. Android Studio can regenerate the PNGs, or drop in your own.
The Gradle wrapper jar is likewise excluded; run `gradle wrapper` once, or
open the project in Android Studio. Signing uses the standard Android debug
config; no keystore or passwords are in this repository.

## Licence note

InstantHMR medium weights are non-commercial under the SAM License. This
project is for personal/learning use; a commercial release would need a model
change or permission from the rights holders. RTMDet is Apache-2.0. ONNX
Runtime is MIT.

## Notes from device testing

- Pure Kotlin: the Flutter builds crashed during ONNX Runtime `run()` on the
  test phone (Motorola Edge 2022, Dimensity 1050); Kotlin did not.
- CPU execution provider only: XNNPACK silently corrupted InstantHMR results
  on that phone, and NNAPI was unusable for the fit model (very slow session
  creation, invalid output).
- Sessions are kept alive and preloaded; recreating them per crop was the
  main reason analysis felt slower than the HTML prototype.

## CI

`docs/ci.yml` is a paste-ready GitHub Actions workflow (CI only, no CD).
Copy it to `.github/workflows/ci.yml` in the GitHub web UI to enable it.
