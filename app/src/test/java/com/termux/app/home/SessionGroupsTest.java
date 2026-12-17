package com.termux.app.home;

import com.termux.app.backend.AgentSessionInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class SessionGroupsTest {

    private static final String HOME = "/data/data/dev.samura/files/home";

    private static AgentSessionInfo session(String id, String cwd,
                                            String title, String updatedAt) {
        return new AgentSessionInfo(id, cwd, title, updatedAt);
    }

    @Test public void emptyAndNullAreEmpty() {
        assertTrue(SessionGroups.group(null, HOME, null).isEmpty());
        assertTrue(SessionGroups.group(new ArrayList<AgentSessionInfo>(),
                HOME, null).isEmpty());
    }

    @Test public void homeProjectNestedAndOtherBuckets() {
        List<AgentSessionInfo> sessions = Arrays.asList(
            session("ses_home", HOME, "In home", "2026-12-17T10:00:01Z"),
            session("ses_api", HOME + "/projects/api", "API work",
                    "2026-12-17T10:00:02Z"),
            session("ses_api_sub", HOME + "/projects/api/src", "API deep",
                    "2026-12-17T10:00:03Z"),
            session("ses_web", HOME + "/projects/web", "Web work",
                    "2026-12-17T10:00:04Z"),
            session("ses_out", "/tmp/elsewhere", "Somewhere",
                    "2026-12-17T10:00:05Z"));

        List<SessionGroups.Group> groups =
                SessionGroups.group(sessions, HOME, null);

        assertEquals(4, groups.size());
        // No active project: first project group is the most recently
        // active (web), then api, then Home, then Other.
        assertEquals("web", groups.get(0).header);
        assertEquals("api", groups.get(1).header);
        assertEquals("Home", groups.get(2).home);
        assertEquals("Other", groups.get(3).other);
        // Nested cwd groups under its project, agent order inside.
        assertEquals(2, groups.get(1).sessions.size());
        assertEquals("ses_api", groups.get(1).sessions.get(0).sessionId);
        assertEquals("ses_api_sub", groups.get(1).sessions.get(1).sessionId);
        assertEquals("ses_out", groups.get(3).sessions.get(0).sessionId);
        assertEquals(HOME, groups.get(2).projectPath == null
                ? HOME : groups.get(2).projectPath);
        assertNull(groups.get(2).projectPath);
        assertNull(groups.get(3).projectPath);
    }

    @Test public void activeProjectGroupComesFirst() {
        List<AgentSessionInfo> sessions = Arrays.asList(
            session("ses_api", HOME + "/projects/api", "A",
                    "2026-12-17T09:00:00Z"),
            session("ses_web", HOME + "/projects/web", "W",
                    "2026-12-17T10:00:00Z"));

        List<SessionGroups.Group> groups = SessionGroups.group(sessions, HOME,
                HOME + "/projects/api");
        assertEquals("api", groups.get(0).header);
        assertEquals(HOME + "/projects/api", groups.get(0).projectPath);
        assertEquals("web", groups.get(1).header);
        assertTrue(groups.get(0).canSetActiveProject());
    }

    @Test public void homeAndOtherHeadersAreNotInteractive() {
        List<AgentSessionInfo> sessions = Arrays.asList(
            session("ses_home", HOME, "In home", "2026-12-17T10:00:00Z"),
            session("ses_out", "/tmp/x", "Out", "2026-12-17T10:00:01Z"));
        List<SessionGroups.Group> groups = SessionGroups.group(sessions, HOME, null);
        assertEquals(2, groups.size());
        assertFalse(groups.get(0).canSetActiveProject());
        assertFalse(groups.get(1).canSetActiveProject());
        assertTrue(groups.get(0).home);
        assertTrue(groups.get(1).other);
    }
}