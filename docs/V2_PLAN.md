# v2 plan (options, not built yet)

Recorded future features from the user (2026-12-23): image filters including
grayscale and pencil sketch (and more), and flip image.

## Option A: filters + flip first (small round)
- Grayscale, pencil-sketch, and a few more filters applied to the reference
  image under the overlay; flip horizontal/vertical.
- Decide: filter applies before or after analysis (after is safer: analysis
  keeps seeing the original), and whether saved results include the filter.
- Risk: low. Mostly bitmap work in the existing stage view.

## Option B: accuracy round
- Manual person selection for multi-person images (known v1 gap).
- Editable joints when the skeleton is wrong (parked since 2026-12-21).
- Kal2 occlusion uncertainty choice still open: keep initial high warning,
  shoulder/hip-proportion filter, or leave unchanged.
- Risk: medium. Needs deciding-case images and parity checks vs the HTML page.

## Option C: practice round
- Timer, stats, and the three practice modes deferred from v1 scope
  (gesture / construction boxes / full figure).
- Risk: medium-large. New screens; anti-slop check mode to be chosen per session.

## Cross-cutting
- Commercial use would require replacing/licensing the InstantHMR medium
  weights (SAM License, non-commercial).
- Keep CPU-only inference unless a provider is proven correct on-device;
  XNNPACK corrupted results and NNAPI was unusable on the test phone.
- CI only, no CD. Enable via docs/ci.yml copied to .github/workflows/ci.yml.

Recommended order: A (user-recorded features, smallest), then B, then C.
