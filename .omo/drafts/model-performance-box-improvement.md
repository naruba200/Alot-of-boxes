---
slug: model-performance-box-improvement
status: drafting
intent: clear
review_required: true
plan_path: .omo/plans/model-performance-box-improvement.md
plan_sha256: null
review_round_id: null
review_round_limit: 5
pending-action: write and review .omo/plans/model-performance-box-improvement.md
review:
  plan_reviewer:
    status: pending
    workspace_root: null
    runtime_home: null
    target: .omo/plans/model-performance-box-improvement.md
    round_id: null
    plan_sha256: null
    launch_id: null
    session: null
    result: null
approach: Explore repo, adopt defaults for reversible choices, and surface the owner-decisions at the approval gate.
---

# Draft: model-performance-box-improvement

## Affected user and ideal state
<!-- Who this output touches (a customer, another programmer, a program or agent consuming it - often more than one) and how each uses it today and will use it after. -->
<!-- IS-n | property of the ideal state: nothing snags, feels odd, regresses, or degrades for them | reason -->
<!-- GAP-n | difference between IS-n and today | reason | closed by todo(s) -->

**Affected user:** the app user (developer doing drawing practice with the Hộp Dựng Hình app) - they pick a reference image, the app runs the ONNX pose pipeline, draws skeleton + ribcage + pelvis boxes, applies drawing-reference filters, and can edit boxes. They experience: (a) analysis time and stability, (b) how well the auto-created boxes match the body, (c) ability to correct boxes by hand.

| Row | Statement | Reason |
| --- | --- | --- |
| IS-1 | The app produces a valid 3D pose (70 joints) from an input image, with non-degenerate ribcage and pelvis boxes. | Nothing snags: the user sees a usable skeleton and boxes; invalid output breaks the workflow. |
| IS-2 | The auto-created ribcage and pelvis boxes reflect the body geometry (torso, shoulders, hips, acromia) and are editable. | Boxes should match the real person; edits must keep working. |
| IS-3 | Model inference completes in a time the user perceives as fast, and repeated analyses reuse loaded sessions without reload cost. | User wants responsiveness; session reload per crop was the main slowdown. |
| IS-4 | All filters and features continue to work; no regressions in filter application, flip ensemble, or saved/shared results. | User depends on filters and export. |

| GAP-1 | Model runs only on CPU EP (XNNPACK removed, NNAPI rejected) -> slow and occasionally corrupted results on devices. | GAP: slower analysis, potential wrong boxes. |
| GAP-2 | Box dimensions are derived from vertex extents and heuristics, not from body geometry; accuracy degrades for some poses. | GAP: boxes may not fit the person. |
| GAP-3 | The plan must not change UI/filter behavior or add external dependencies (models/APKs are not in repo). | Must not: scope boundary. |

## Components (topology ledger)
<!-- Lock the SHAPE before depth. One row per top-level component that can succeed or fail independently. -->
<!-- id | outcome (one line) | status: active|deferred | evidence path -->

## Open assumptions (announced defaults)
<!-- Record any default you adopt instead of asking, so the user can veto it at the gate. -->
<!-- assumption | adopted default | rationale | reversible? -->

| Assumption | Adopted default | Rationale | Reversible? |
| --- | --- | --- | --- |
| Exec. provider stays CPU EP until proven otherwise (NNAPI/XNNPACK not viable per README) | Keep CPU EP only, tune intra-op threads (2-4) | NNAPI 29s compile + non-finite, XNNPACK corrupted; quantized model assets not in repo, so not pursued unless user provides new models. | Yes: can re‑evaluate if a new model or device driver emerges. |
| Box algorithm stays the current heuristic + auto‑improve; no OBB/depth‑aware change unless user explicitly asks. | Keeps existing box logic unchanged; avoids breaking existing saved boxes and edits. | Yes: can introduce as a separate feature after the core model‑performance fix. |
| Filters and flip‑ensemble remain as‑is. | No change to drawing‑reference filters or flip merge. | User explicitly asked about model & boxes, not filters. | Yes: can add later. |

## Findings (cited - path:lines)

## Decisions (with rationale)

## Scope IN

## Scope OUT (Must NOT have)

## Open questions

## Approval gate
status: awaiting-approval
<!-- When exploration is exhausted and unknowns are answered, set status: awaiting-approval. -->
<!-- That durable record is the loop guard: on a later turn read it and resume at the gate instead of re-running exploration. -->
