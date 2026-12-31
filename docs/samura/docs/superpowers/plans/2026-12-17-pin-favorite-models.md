# #44 Pin favorite models in the model picker — plan

Spec authority: issue text + #45 spec
(`docs/superpowers/specs/2026-12-16-model-picker-design.md`, section "A
model in Recent also stays in its group … the #44 pinning design may dedupe
later, not here"). Branch `feature/pin-models` from master, commits tagged
`(#44)`, CI-only builds.

## Design

- Persistence: `SessionRegistry.KEY_PINNED_MODELS = "sessions.pinnedModels.v1"`
  (JSON array, pin order, cap 20). `getPinnedModelIds()`,
  `setModelPinned(String id, boolean pinned)` (pin moves/appends to end;
  unpin removes; null/empty no-op). Loaded/saved/corrupt-cleared like the
  siblings. Backend getters/setters under `lock`; TermuxService
  passthroughs `getSamuraPinnedModelIds()` / `samuraSetModelPinned(id,
  boolean)` (null-backend → empty / false).
- Pure helper: `ModelPicker.pinned(history, options)` — pin order,
  deduped, filtered to present options (absent in this session → silently
  omitted here, pin kept). `ModelPicker.sections(options, recent, pinned)`
  gains a Pinned section FIRST (omitted when empty); Recent drops pinned
  values (a pinned model shows once — in Pinned).
- UI: `ModelPickerAdapter` row gains a trailing pin toggle (≥44dp,
  content description, mute "☆" unpinned / leaf "★" pinned); toggling
  rebuilds rows and never selects the model. Every model row in every mode
  (sections and search results) carries the affordance; pin state visible
  in search. Pinned section header uses the same quiet header style.

## Tasks

1. `ModelPicker` pinned + sections-with-pins + ModelPickerTest (ordering,
   dedupe vs Recent, absent-in-session omitted, no-pins → unchanged
   sections). Commit `feat: pinned section model helpers (#44)`.
2. SessionRegistry pinned persistence + tests. Commit
   `feat: persist pinned models (#44)`.
3. Backend + TermuxService passthroughs + backend test (pin/unpin
   round-trip through backend under lock). Commit
   `feat: pinned model backend surface (#44)`.
4. HomeActivity: pin affordance + Pinned section wiring. Commit
   `feat: pin affordance in model picker (#44)`.
5. Branch CI green, controller review, merge, close #44. On-device
   deferred to APK round.