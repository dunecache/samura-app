package com.termux.app.backend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;

/**
 * {@link SessionNotice} parsing (#19/#20/#21): the pinned agent's
 * {@code session_info_update} retry/compaction markers, schema titles,
 * and {@code config_option_update} option sets.
 */
@RunWith(RobolectricTestRunner.class)
public class SessionNoticeTest {

    private static JSONObject params(String sessionId, String updateJson)
            throws Exception {
        return new JSONObject("{\"sessionId\":\"" + sessionId
                + "\",\"update\":" + updateJson + "}");
    }

    @Test
    public void retryScheduledParsesAttemptAndError() throws Exception {
        SessionNotice notice = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/retry\":{\"attempt\":2,"
                + "\"nextRetryAt\":\"2026-12-31T10:00:30.000Z\","
                + "\"error\":{\"type\":\"api_error\",\"message\":\"provider busy\"}}}}"));
        assertEquals("ses_1", notice.sessionId);
        assertEquals(SessionNotice.RetryState.SET, notice.retryState);
        assertEquals(2, notice.retryAttempt);
        assertEquals("2026-12-31T10:00:30.000Z", notice.retryNextAt);
        assertEquals("provider busy", notice.retryError);
        assertEquals("Retrying (attempt 2) \u2014 provider busy",
                notice.retryStatusText());
        assertEquals(SessionNotice.CompactionState.NONE,
                notice.compactionState);
    }

    @Test
    public void retryClearedByExplicitNull() throws Exception {
        SessionNotice notice = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/retry\":null}}"));
        assertEquals(SessionNotice.RetryState.CLEARED, notice.retryState);
        assertNull(notice.retryStatusText());
    }

    @Test
    public void retryStringErrorTolerated() throws Exception {
        SessionNotice notice = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/retry\":{\"attempt\":1,"
                + "\"error\":\"rate limited\"}}}"));
        assertEquals("rate limited", notice.retryError);
        assertEquals("Retrying (attempt 1) \u2014 rate limited",
                notice.retryStatusText());
    }

    @Test
    public void compactionLifecycleStates() throws Exception {
        SessionNotice started = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/compaction\":{\"status\":\"started\","
                + "\"messageId\":\"msg_1\",\"reason\":\"auto\"}}}"));
        assertEquals(SessionNotice.CompactionState.SET,
                started.compactionState);
        assertEquals("Compacting context\u2026", started.compactionStatusText());

        SessionNotice completed = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/compaction\":{\"status\":\"completed\","
                + "\"messageId\":\"msg_1\",\"reason\":\"auto\"}}}"));
        assertEquals(SessionNotice.CompactionState.CLEARED,
                completed.compactionState);
        assertNull(completed.compactionStatusText());

        SessionNotice failed = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/compaction\":{\"status\":\"failed\","
                + "\"messageId\":\"msg_1\",\"reason\":\"manual\","
                + "\"error\":{\"type\":\"compaction.failed\","
                + "\"message\":\"model unavailable\"}}}}"));
        assertEquals(SessionNotice.CompactionState.SET, failed.compactionState);
        assertEquals("Compaction failed: model unavailable",
                failed.compactionStatusText());
    }

    @Test
    public void abortedCompactionClearsInsteadOfFailing() throws Exception {
        // The agent's abandon path reports status "failed" with an
        // aborted error: a user interruption, not a failure to display.
        SessionNotice notice = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/compaction\":{\"status\":\"failed\","
                + "\"messageId\":\"msg_1\",\"reason\":\"auto\","
                + "\"error\":{\"type\":\"aborted\","
                + "\"message\":\"Compaction cancelled\"}}}}"));
        assertEquals(SessionNotice.CompactionState.CLEARED,
                notice.compactionState);
        assertNull(notice.compactionStatusText());
    }

    @Test
    public void titleParsedAndNullTitleIsTitleless() throws Exception {
        SessionNotice titled = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\","
                + "\"title\":\"Fix the login bug\"}"));
        assertEquals("Fix the login bug", titled.title);

        // Schema null means "clear", but the #19 contract is that
        // title-less updates never clear an existing title: the parser
        // reports no title at all here.
        SessionNotice cleared = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"title\":null}"));
        assertNull(cleared.title);

        SessionNotice blank = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"title\":\"  \"}"));
        assertNull(blank.title);
    }

    @Test
    public void configUpdateParsesFullOptionSet() throws Exception {
        SessionNotice notice = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"config_option_update\",\"configOptions\":["
                + "{\"id\":\"model\",\"name\":\"Model\",\"type\":\"select\","
                + "\"currentValue\":\"openai/gpt-5\",\"options\":["
                + "{\"value\":\"openai/gpt-5\",\"name\":\"GPT-5\"}]},"
                + "{\"id\":\"mode\",\"name\":\"Mode\",\"type\":\"select\","
                + "\"currentValue\":\"plan\",\"options\":["
                + "{\"value\":\"plan\",\"name\":\"Plan\"}]}]}"));
        assertEquals("ses_1", notice.sessionId);
        List<ConfigOptionInfo> options = notice.configOptions;
        assertTrue(options != null && options.size() == 2);
        assertEquals("openai/gpt-5",
                ConfigOptionInfo.findById(options, "model").currentValue);
        assertEquals("plan",
                ConfigOptionInfo.findById(options, "mode").currentValue);
        assertNull(notice.title);
        assertEquals(SessionNotice.RetryState.NONE, notice.retryState);
    }

    @Test
    public void malformedAndUnknownUpdatesParseToEmptyNotice() throws Exception {
        assertEquals("", SessionNotice.parse(null).sessionId);
        assertEquals("", SessionNotice.parse(new JSONObject("{}")).sessionId);
        SessionNotice unknown = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"agent_message_chunk\","
                + "\"content\":{\"type\":\"text\",\"text\":\"hi\"}}"));
        assertEquals("", unknown.sessionId);
        assertNull(unknown.title);
        assertNull(unknown.configOptions);
        // Marker keys with the wrong value types must not throw.
        SessionNotice malformed = SessionNotice.parse(params("ses_1",
                "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                + "\"opencode/retry\":\"nope\","
                + "\"opencode/compaction\":42}}"));
        assertEquals(SessionNotice.RetryState.NONE, malformed.retryState);
        assertEquals(SessionNotice.CompactionState.NONE,
                malformed.compactionState);
    }
}
