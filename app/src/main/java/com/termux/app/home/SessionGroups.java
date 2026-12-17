package com.termux.app.home;

import com.termux.app.backend.AgentSessionInfo;
import com.termux.app.backend.Projects;

import java.util.ArrayList;
import java.util.List;

/**
 * Groups the sessions-sheet rows by project (#33): Home sessions, sessions
 * inside each project directory (a cwd deeper inside a project still
 * belongs to it), and everything else in an "Other" bucket.
 *
 * <p>Pure helper (same pattern as {@code ConfigChips}): import the backend
 * value objects, decide everything here, keep the views dumb. Null-safe;
 * never throws.
 */
public final class SessionGroups {

    /** One header + its sessions. {@code home}/{@code other} mark the two
     *  non-interactive header kinds; {@code projectPath} is null for
     *  them. */
    public static final class Group {
        public final String header;
        public final boolean home;
        public final boolean other;
        /** Project directory path for known-project groups; null for
         *  Home/Other. */
        public final String projectPath;
        public final List<AgentSessionInfo> sessions;

        Group(String header, boolean home, boolean other, String projectPath,
              List<AgentSessionInfo> sessions) {
            this.header = header;
            this.home = home;
            this.other = other;
            this.projectPath = projectPath;
            this.sessions = sessions;
        }

        /** True when tapping this header can set the active project. */
        public boolean canSetActiveProject() {
            return !home && !other && projectPath != null;
        }
    }

    private SessionGroups() {
    }

    /**
     * Groups {@code sessions}: the active project's group first (when it
     * has sessions), then Home, then remaining project groups by
     * most-recent activity (max {@code updatedAt} desc, ties by header
     * case-insensitive), then Other. Agent order is kept within each
     * group and empty groups are omitted.
     */
    public static List<Group> group(List<AgentSessionInfo> sessions,
                                    String homePath, String activeProjectPath) {
        List<Group> result = new ArrayList<>();
        if (sessions == null || sessions.isEmpty()) return result;

        String home = homePath == null ? "" : homePath;
        String projectsRoot = Projects.rootForPath(home);

        Group homeGroup = new Group("Home", true, false, null,
                new ArrayList<AgentSessionInfo>());
        Group otherGroup = new Group("Other", false, true, null,
                new ArrayList<AgentSessionInfo>());
        List<String> projectOrder = new ArrayList<>();
        List<List<AgentSessionInfo>> projectSessions = new ArrayList<>();

        for (AgentSessionInfo session : sessions) {
            if (session == null) continue;
            String cwd = session.cwd == null ? "" : session.cwd;
            if (!home.isEmpty() && Projects.isInside(cwd, home)
                    && !isUnderProjectsRoot(cwd, home)) {
                homeGroup.sessions.add(session);
                continue;
            }
            String projectPath = projectRootOf(cwd, projectsRoot);
            if (projectPath != null) {
                int index = projectOrder.indexOf(projectPath);
                if (index < 0) {
                    projectOrder.add(projectPath);
                    projectSessions.add(new ArrayList<AgentSessionInfo>());
                    index = projectOrder.size() - 1;
                }
                projectSessions.get(index).add(session);
                continue;
            }
            otherGroup.sessions.add(session);
        }

        String active = activeProjectPath == null ? "" : activeProjectPath;
        for (int i = 0; i < projectOrder.size(); i++) {
            if (!active.isEmpty() && projectOrder.get(i).equals(active)) {
                result.add(makeGroup(projectOrder.get(i),
                        projectSessions.get(i), home));
            }
        }
        if (!homeGroup.sessions.isEmpty()) result.add(homeGroup);

        // Remaining project groups: most-recent activity desc, ties keep
        // first-appearance order (stable insertion sort).
        List<Integer> rest = new ArrayList<>();
        for (int i = 0; i < projectOrder.size(); i++) {
            if (!active.isEmpty() && projectOrder.get(i).equals(active)) continue;
            rest.add(i);
        }
        for (int i = 1; i < rest.size(); i++) {
            int key = rest.get(i);
            int j = i - 1;
            while (j >= 0 && maxUpdatedAt(projectSessions.get(rest.get(j)))
                    .compareTo(maxUpdatedAt(projectSessions.get(key))) < 0) {
                rest.set(j + 1, rest.get(j));
                j--;
            }
            rest.set(j + 1, key);
        }
        for (int i = 0; i < rest.size(); i++) {
            int index = rest.get(i);
            result.add(makeGroup(projectOrder.get(index),
                    projectSessions.get(index), home));
        }

        if (!otherGroup.sessions.isEmpty()) result.add(otherGroup);
        return result;
    }

    private static Group makeGroup(String projectPath,
                                   List<AgentSessionInfo> sessions, String home) {
        return new Group(Projects.shortName(projectPath, home.isEmpty() ? null : home),
                false, false, projectPath, sessions);
    }

    private static String maxUpdatedAt(List<AgentSessionInfo> sessions) {
        String max = "";
        for (AgentSessionInfo session : sessions) {
            if (session == null) continue;
            String updated = session.updatedAt == null ? "" : session.updatedAt;
            if (updated.compareTo(max) > 0) max = updated;
        }
        return max;
    }

    /** True when the cwd sits under the home projects root. */
    private static boolean isUnderProjectsRoot(String cwd, String homePath) {
        if (cwd == null || cwd.isEmpty() || homePath == null
                || homePath.isEmpty()) return false;
        return Projects.isInside(cwd, Projects.rootForPath(homePath));
    }

    /** The project directory containing {@code cwd}, or null when the
     *  cwd is not inside the home projects root. */
    private static String projectRootOf(String cwd, String projectsRoot) {
        if (cwd == null || cwd.isEmpty() || projectsRoot.isEmpty()) return null;
        if (!Projects.isInside(cwd, projectsRoot)) return null;
        String path = cwd;
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') end--;
        path = path.substring(0, end);
        int slash = path.indexOf('/', projectsRoot.length() + 1);
        if (slash < 0) return path;
        return path.substring(0, slash);
    }
}