# #45 Model picker: providers, search, and recent models — plan

Spec: `docs/superpowers/specs/2026-12-16-model-picker-design.md` (approved
direction: Recent last-used, flat search, no pinning). Ticket:
dunecache/samura#45. Branch `feature/model-picker` from master, commits
tagged `(#45)`, CI-only builds.

## Global constraints

- Picker organization only: selection semantics, the confirmed-only switch
  path, the #42 mid-prompt ignore (tap dismisses only), the stale-session
  guard, and the effort picker sheet stay byte-identical.
- Recent = last-used: updated ONLY on agent-confirmed MANUAL switches
  (`setConfigOption` success, `model` id). The internal #36 apply-on-create
  path, failures, and session loads must NOT reorder it. Re-tapping the
  current row issues no switch → no record.
- Persistence: `SessionRegistry` next to rememberedModel — `KEY_RECENT_MODELS
  = "sessions.recentModels.v1"`, JSON array most-recent-first, dedupe-to-front,
  storage cap 8, display cap 5, corrupt → empty, null/empty record = no-op.
- Search: case-insensitive substring on label OR value + AND-of-whitespace
  tokens over label+value; blank query → sections restored; no match → one
  mute "No models match “<query>”" row (never a blank sheet).
- Sections: `Recent` (omitted when empty) then one section per provider in
  agent first-appearance order; agent order within a group; provider =
  substring before the first `/` (no slash → whole id).
- ~387 models stay lazy-bound: RecyclerView with two view types
  (HEADER / ROW); filtering rebuilds a flat list (trivial cost), no eager
  inflation.
- Open state: empty query starts at the top (Recent first); the old
  scroll-to-current is dropped for model (documented tradeoff — current is
  in Recent when recently switched, else one section down).

## Tasks

### T1 `home/ModelPicker.java` (pure) + `ModelPickerTest`
- `providerOf(String modelId)`; `RECENT_LIMIT=5`; `STORE_LIMIT=8`.
- `recent(List<String> history, List<ConfigOptionValue> options)` — history
  order, deduped, filtered to present values, capped 5.
- `sections(List<ConfigOptionValue> options, List<String> recentValues)` —
  `List<Row>` where `Row` is `{String header}` or a value; Recent omitted
  when empty; provider first-appearance order; recent stays in its group.
- `matches(ConfigOptionValue v, String query)`; `searchResults(options, query)`.
- `noResultsRow(String query)` — the honest empty state (null-safe).
- Tests: providerOf edges; recent dedupe/cap/absent-filter/section-omission;
  sections ordering + duplication; matches (label/value/multi-token/blank);
  searchResults preserves agent order.

### T2 `SessionRegistry` recent models + tests
- `getRecentModelIds()` (immutable copy), `recordRecentModel(String)`
  (dedupe-to-front, cap 8, null/empty no-op), load/save/corrupt-clear.

### T3 `SamuraBackend` + `TermuxService`
- Confirmed-switch hook in `setConfigOption` success branch beside
  `setRememberedModelId`: `if (MODEL_CONFIG_ID.equals(configId))
  registry.recordRecentModel(value)` (same `save()`).
- `getRecentModelIds()` on the backend; `getSamuraRecentModelIds()`
  passthrough (null-backend → empty list).
- Tests: confirmed manual switch records; failed switch does not; internal
  #36 apply-on-create does not reorder (extend existing
  `newSessionAppliesRememberedModelAndConfirmsChip`-style test); cap-8
  storage.

### T4 `HomeActivity.showConfigPicker` (model only)
- Search `EditText` under the heading (composer tokens, single line, hint
  "Search models", autofocus + soft keyboard, IME action dismisses
  keyboard only). Effort path: no field, byte-identical sheet.
- `ConfigPickerAdapter` becomes section-aware for model: view types
  HEADER (mute 12sp uppercase, non-interactive, ≥44dp height) / ROW
  (current anatomy unchanged); rows built from `ModelPicker.sections(...)`
  or `ModelPicker.searchResults(...)`; header "Recent" first; no-search
  opens at top (drop scroll-to-current for model, keep for effort).
- Row tap identical in all modes; search field doesn't weaken #42
  (picker can't open mid-prompt; keep the row `mInFlight` check).

## Post-tasks

Full-branch review, merge to master, close #45, then #44 pinning lands on
the same picker (Pinned section above Recent, pin affordance, persistence).