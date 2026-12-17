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
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class ProjectActionsTest {

    private static final String ROOT = "/data/data/dev.samura/files/home/projects";
    private static final String API = ROOT + "/api";

    private static AgentSessionInfo session(String id, String cwd) {
        return new AgentSessionInfo(id, cwd, "title", "2026-12-17T10:00:00Z");
    }

    @Test public void sessionsInsideMatrix() {
        List<AgentSessionInfo> inside = Arrays.asList(
            session("a", API), session("b", API + "/src"));
        assertTrue(ProjectActions.sessionsInside(inside, API));
        List<AgentSessionInfo> outside = Arrays.asList(
            session("a", ROOT + "/web"), session("b", "/data/data/dev.samura/files/home"));
        assertFalse(ProjectActions.sessionsInside(outside, API));
        // Trailing slash on the project dir still matches.
        assertTrue(ProjectActions.sessionsInside(
                Arrays.asList(session("a", API)), API + "/"));
        assertFalse(ProjectActions.sessionsInside(null, API));
        assertFalse(ProjectActions.sessionsInside(
                new ArrayList<AgentSessionInfo>(), API));
    }

    @Test public void swipeThresholds() {
        int reveal = 112;
        assertEquals(112, ProjectRowSwipe.clampDx(200f, reveal));
        assertEquals(0, ProjectRowSwipe.clampDx(-30f, reveal));
        assertEquals(56, ProjectRowSwipe.clampDx(56f, reveal));
        assertFalse(ProjectRowSwipe.shouldOpen(55f, reveal));
        // "Past half" is strict: exactly half springs closed.
        assertFalse(ProjectRowSwipe.shouldOpen(56f, reveal));
        assertTrue(ProjectRowSwipe.shouldOpen(57f, reveal));
        assertTrue(ProjectRowSwipe.shouldClose(55f, reveal));
        assertTrue(ProjectRowSwipe.shouldClose(56f, reveal));
        assertEquals(0.5f, ProjectRowSwipe.OPEN_THRESHOLD, 0.0001f);
    }
}