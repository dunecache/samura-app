# #32 Create a project directory from the project picker — plan

Spec authority: issue text + #31 spec. Branch `feature/create-project`
from master, commits tagged `(#32)`, CI-only builds.

## Design

- Pure helpers in `backend/Projects.java`:
  - `ROOT_NAME = "projects"`; `rootFor(File homeDir)`.
  - `isValidName(String name)` — trimmed non-empty, length ≤ 64, no
    separators (`/`), no backslash, not `.`/`..`, no NUL/control chars.
    Validation is whitespace-trimmed before checking.
- Backend `boolean createProject(String name)` (under `lock`):
  - invalid/blank name → false (caller shows readable message);
  - target = `rootFor(homeDir)/name.trim()`; `Projects.isSelectable(target)`
    already true after creation (usable direct child);
  - existing (usable or visible-but-unusable) target → false;
  - `mkdirs()` success → `setActiveProjectPath(target)` + save + true;
  - mkdirs failure → false.
- Registry: unchanged (active-project persistence from #31).
- UI (HomeActivity): a mute `+ New project` row under the project rows in
  the sessions sheet opens a name sheet (BottomSheetDialog, quiet tokens,
  single-line EditText, Create button ≥44dp, hint "Project name"). Create
  validates: empty/invalid → toast `Enter a project name`; duplicate →
  toast `Project already exists`; success → rows rebuilt (new project
  listed and active, dot moved) + toast `Project: <name>`; sheet stays
  open so the existing New-session button hosts the session there.
- Tests: `ProjectsTest` validation matrix (empty, blank, dot, dotdot,
  slash, backslash, too long, valid, trimmed); `SamuraBackendTest`
  create success (dir exists on disk + becomes active), duplicate
  rejected (no overwrite), invalid rejected (nothing created), create
  failure (parent root unwritable → false). Backend failure test uses a
  read-only root: `new File(homeDir, "projects")` made unreadable —
  skip if unwritable parents on CI root; instead use a name colliding
  with an existing FILE under the projects root (mkdirs fails) —
  deterministic.
- On-device check deferred to APK round.