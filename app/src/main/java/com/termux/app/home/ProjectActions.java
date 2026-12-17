package com.termux.app.home;

import com.termux.app.backend.AgentSessionInfo;
import com.termux.app.backend.Projects;

import java.util.List;

/**
 * Session guards for project deletion (#34): a project cannot be deleted
 * while any session's cwd lives inside it. Pure helper (home → backend
 * one-way, like {@code ConfigChips}); null-safe, never throws.
 */
public final class ProjectActions {

    /** True when any session's cwd is the project directory or inside it. */
    public static boolean sessionsInside(List<AgentSessionInfo> sessions,
                                         String projectPath) {
        if (sessions == null || sessions.isEmpty()) return false;
        for (AgentSessionInfo session : sessions) {
            if (session == null) continue;
            if (session.cwd != null && Projects.isInside(session.cwd, projectPath)) {
                return true;
            }
        }
        return false;
    }

    private ProjectActions() {
    }
}