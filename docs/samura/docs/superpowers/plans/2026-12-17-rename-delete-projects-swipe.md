# #34 Rename and delete projects via swipe actions — plan

Spec authority: issue text + #31/#32/#33 specs. Branch
`feature/project-swipe-actions` from master, commits tagged `(#34)`,
CI-only builds.

## Design

### Pure helpers (new `home/ProjectActions.java` + `home/ProjectRowSwipe.java`)

- `ProjectActions.sessionsInside(List<AgentSessionInfo>, String projectPath)` —
  true when any session's cwd is the dir or inside it (via
  `Projects.isInside`).
- `ProjectActions.rewriteCwd(String cwd, String oldPath, String newPath)` —
  maps a cwd under `oldPath` to the same subpath under `newPath`; unchanged
  otherwise.
- `ProjectActions.renameTarget(String oldPath, String newName, File homeDir)` —
  `Projects.File` target (parent/newName.trim()) or null when invalid
  (same rules as #32 `Projects.isValidName`) or the name collides with an
  existing sibling (other than the old path itself).
- `ProjectRowSwipe`: `OPEN_THRESHOLD = 0.5f`, `clampDx(dx, revealWidth)`,
  `shouldOpen(dx, revealWidth)`, `shouldClose(dx, revealWidth)` — the
  reveal snap decision, unit-tested without touch events.

### Backend (`SamuraBackend`, under `lock`)

- `boolean renameProject(String path, String newName)`:
  - invalid name / no rename target / old path unusable → false;
  - `renameTo` failure or existing target → false (never overwrites);
  - success: stored active path moves when it matched the old dir;
    registry session cwds under the old dir are rewritten to the new dir
    (title preserved, `put` replaces the entry); `save()`.
    (Agent-reported cwds in `session/list` lag until the agent's next
    refresh — grooves under #33 fall back to the registry cwd where the
    agent value is absent.)
- `boolean deleteProject(String path)`:
  - Home (path == homeDir) → false (never offered in UI anyway);
  - any registry session cwd inside the dir → false (blocked, readable);
  - success: stored active path cleared when it matched (Home fallback is
    `resolveActiveProjectLocked`); recursive delete; `save()`.
- Service passthroughs: `samuraRenameProject(path, name)`,
  `samuraDeleteProject(path)` (null-backend → false).

### UI (`HomeActivity.fillProjectRows` + sheets)

- Each non-Home project row becomes a reveal row: a FrameLayout with the
  actions layer behind (Rename / Delete, mute raised background, ≥44dp
  targets, content descriptions) and the existing foreground row.
  Home keeps the plain row (no affordances).
- Touch handling on the foreground: tap slop from `ViewConfiguration`,
  horizontal drag translates the foreground up to the reveal width
  (`clampDx`), release snaps open/closed by `shouldOpen`; only one row
  open at a time (others close); a tap on an open foreground closes it
  and consumes the event. Row click (switch active project) fires only
  when the gesture never became a swipe.
- Rename opens a sheet prefilled with the current name (same validation
  and readback as #32, target-parent ambiguity impossible since rename
  resolves against the row's own path): failure toasts are
  `Enter a project name` / `Project already exists` / `Project
  unavailable`.
- Delete opens a confirmation sheet naming the directory and the block
  condition; on block, the toast is readable
  (`Project has sessions — delete them first`).

### Tests

- `ProjectActionsTest`: sessionsInside (equal / inside / other / null /
  empty); rewriteCwd (equal / inside / unchanged / trailing slash);
  renameTarget (valid / duplicate / invalid / self).
- `ProjectRowSwipeTest`: clamp + open/close thresholds.
- `SamuraBackendTest`: rename success (dir renamed on disk, active path
  moved, registry session cwd rewritten), duplicate rejected, invalid
  rejected; delete blocked with a session inside; delete success (dir
  gone, active cleared to Home).
- On-device swipe/rename/delete-blocked deferred to APK round.