package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link AgentSessionInfo} parser over spike-#18 fixture-shaped
 * {@code session/list} results (see spike/fixtures-config/
 * 06_session_list.json: entries {sessionId,cwd,title,updatedAt} plus
 * an opaque nextCursor on non-final pages).
 */
@RunWith(RobolectricTestRunner.class)
public class AgentSessionInfoTest {

    private static final String FIXTURE_SHAPED =
        "{\"sessions\":["
        + "{\"sessionId\":\"ses_d86d3a439ffeg3O4uw7252k0tH\","
        + "\"cwd\":\"/data/data/com.termux/files/home/tmp-acp-spike-config\","
        + "\"title\":\"Config-spike-ok reply\","
        + "\"updatedAt\":\"2026-12-15T10:08:02.566Z\"},"
        + "{\"sessionId\":\"ses_d86d3996bffecZcO2nokXZ3IOC\","
        + "\"cwd\":\"/data/data/com.termux/files/home/tmp-acp-spike-config\","
        + "\"title\":\"New session - 2026-12-15T10:08:02.722Z\","
        + "\"updatedAt\":\"2026-12-15T10:08:03.100Z\"}],"
        + "\"nextCursor\":\"eyJvcmRlciI6ImRlc2MifQ\"}";

    @Test
    public void parsesFixtureShapedListEntriesAndNextCursor() throws Exception {
        JSONObject result = new JSONObject(FIXTURE_SHAPED);
        List<AgentSessionInfo> sessions = AgentSessionInfo.parseResult(result);
        assertEquals(2, sessions.size());

        AgentSessionInfo first = sessions.get(0);
        assertEquals("ses_d86d3a439ffeg3O4uw7252k0tH", first.sessionId);
        assertEquals("/data/data/com.termux/files/home/tmp-acp-spike-config",
                first.cwd);
        assertEquals("Config-spike-ok reply", first.title);
        assertEquals("2026-12-15T10:08:02.566Z", first.updatedAt);

        // Untitled placeholder titles pass through verbatim.
        assertEquals("New session - 2026-12-15T10:08:02.722Z",
                sessions.get(1).title);

        // Opaque cursor is handed back untouched for the next page.
        assertEquals("eyJvcmRlciI6ImRlc2MifQ",
                AgentSessionInfo.parseNextCursor(result));
    }

    @Test
    public void missingTitleBecomesNullAndMissingFieldsTolerated()
            throws Exception {
        List<AgentSessionInfo> sessions = AgentSessionInfo.parseArray(
                new JSONArray(
                    "[{\"sessionId\":\"ses_a\"},"
                    + "{\"sessionId\":\"ses_b\",\"cwd\":\"/work\","
                    + "\"title\":null,\"updatedAt\":\"2026-12-15T00:00:00Z\"},"
                    + "{\"sessionId\":\"ses_c\",\"cwd\":null,"
                    + "\"title\":null,\"updatedAt\":null}]"));
        assertEquals(3, sessions.size());
        assertNull(sessions.get(0).title);
        assertEquals("", sessions.get(0).cwd);
        assertEquals("", sessions.get(0).updatedAt);
        assertNull(sessions.get(1).title);
        assertEquals("/work", sessions.get(1).cwd);
        assertEquals("2026-12-15T00:00:00Z", sessions.get(1).updatedAt);
        // Explicit JSON nulls read as absent, never the string "null".
        assertNull(sessions.get(2).title);
        assertEquals("", sessions.get(2).cwd);
        assertEquals("", sessions.get(2).updatedAt);
    }

    @Test
    public void entriesWithoutIdSkippedAndMalformedInputTolerated()
            throws Exception {
        List<AgentSessionInfo> sessions = AgentSessionInfo.parseArray(
                new JSONArray(
                    "[\"nope\",42,null,"
                    + "{\"cwd\":\"/work\"},"
                    + "{\"sessionId\":\"\",\"title\":\"x\"},"
                    + "{\"sessionId\":null,\"title\":\"x\"},"
                    + "{\"sessionId\":\"ses_ok\",\"title\":\"OK\"}]"));
        assertEquals(1, sessions.size());
        assertEquals("ses_ok", sessions.get(0).sessionId);
        assertEquals("OK", sessions.get(0).title);

        assertTrue(AgentSessionInfo.parseArray(null).isEmpty());
        assertTrue(AgentSessionInfo.parseResult(null).isEmpty());
        assertTrue(AgentSessionInfo.parseResult(new JSONObject()).isEmpty());
        assertTrue(AgentSessionInfo.parseResult(
                new JSONObject("{\"sessions\":[]}")).isEmpty());
        // Last page: nextCursor absent (or null) parses to null.
        assertNull(AgentSessionInfo.parseNextCursor(null));
        assertNull(AgentSessionInfo.parseNextCursor(new JSONObject()));
        assertNull(AgentSessionInfo.parseNextCursor(
                new JSONObject("{\"sessions\":[],\"nextCursor\":null}")));
    }
}
