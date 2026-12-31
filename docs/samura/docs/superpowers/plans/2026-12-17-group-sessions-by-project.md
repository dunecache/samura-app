# #33 Group sessions sheet by project — plan

Spec authority: issue text + #31 spec. Branch `feature/group-sessions` from
master, commits tagged `(#33)`, CI-only builds.

## Design

- New pure helper `home/SessionGroups.java` (imports `backend.AgentSessionInfo`
  and `backend.Projects` — one-way, like ConfigChips → ConfigOptionInfo):
  - `Group { String header; boolean home; boolean other; String projectPath;
    List<AgentSessionInfo> sessions; }`
  - `group(List<AgentSessionInfo> sessions, String homePath, String
    activeProjectPath)`:
    - Home session: cwd normalizes to homePath → Home group (header
      "Home", `home = true`).
    - Project session: cwd under `<home>/projects/<name>` → that project's
      group (keyed by the project directory path; a cwd deeper inside the
      project still belongs to it); header = `Projects.shortName`.
    - Anything else (external/unknown cwd) → Other group (header "Other").
    - Order: active project group first (when it has sessions), then Home,
      then remaining project groups by most-recent activity
      (max `updatedAt` desc, tie: header case-insensitive), then Other.
    - Agent order within a group; empty groups omitted; null-safe; never
      throws.
  - `Projects.isInside(String cwd, String projectPath)` added to the
    backend helper (equal or under the directory) — reused by #34's
    delete guard.
- UI (`fillSessionsRows`): session rows grouped under short-name headers;
  known-project groups hide the raw cwd subline (Other keeps it); tapping
  a known-project header makes it the active project (toast + header
  follows); Home/Other headers are plain labels. Delete/switch/refresh
  behavior unchanged. Rows otherwise identical.
- Tests: `SessionGroupsTest` matrix (home session, project session,
  nested-under-project, unknown dir → Other, empty list, null-safe;
  ordering with active-first/Home/recency; agent order within group).
- On-device grouped screenshot deferred to APK round.