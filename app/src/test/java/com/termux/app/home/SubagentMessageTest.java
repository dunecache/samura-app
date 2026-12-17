package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class SubagentMessageTest {

    /** Exact captured delivery chunk
     *  (spike/fixtures-bionic/prompt_subagent_done.json, line 10). */
    private static final String CAPTURED =
            "<subagent id=\"ses_d84b45a74ffe826U0Wh7P7uVb3\">\n"
            + "The subagent has gone idle.\n"
            + "\n"
            + "Session output:\n"
            + "PONG\n"
            + "</subagent>\n"
            + "DONE";

    @Test public void capturedChunkSplitsBodyAndTrailing() {
        SubagentMessage.Split split = SubagentMessage.parseFirst(
                CAPTURED, "ses_d84b45a74ffe826U0Wh7P7uVb3");
        assertEquals("PONG", split.body);
        assertEquals("DONE", split.trailing);
    }

    @Test public void capturedChunkWithUnknownSessionReturnsNull() {
        assertNull(SubagentMessage.parseFirst(CAPTURED, "ses_other"));
    }

    @Test public void noMarkerKeepsInsideText() {
        SubagentMessage.Split split = SubagentMessage.parseFirst(
                "<subagent id=\"ses_child\">idle: the count is 153</subagent>",
                "ses_child");
        assertEquals("idle: the count is 153", split.body);
        assertEquals("", split.trailing);
    }

    @Test public void legacySessionIdAttributeShapeSplits() {
        SubagentMessage.Split split = SubagentMessage.parseFirst(
                "<subagent sessionID=ses_child>Session output:\nOK</subagent>\nnext",
                "ses_child");
        assertEquals("OK", split.body);
        assertEquals("next", split.trailing);
    }

    @Test public void incompleteChunkWithoutCloseTagReturnsNull() {
        assertNull(SubagentMessage.parseFirst(
                "<subagent id=\"ses_child\">\nSession output:\nPON",
                "ses_child"));
    }

    @Test public void tagWithoutNamedSessionReturnsNull() {
        assertNull(SubagentMessage.parseFirst(
                "<subagent id=\"ses_other\">Session output:\nPONG</subagent>",
                "ses_child"));
    }

    @Test public void picksWrapperForWantedSessionAmongSeveral() {
        String text = "<subagent id=\"ses_a\">Session output:\nA</subagent>\n"
                + "<subagent id=\"ses_b\">Session output:\nB</subagent>\nboth done";
        SubagentMessage.Split split = SubagentMessage.parseFirst(text, "ses_b");
        assertEquals("B", split.body);
        assertEquals("both done", split.trailing);
    }

    @Test public void emptyInsideYieldsEmptyBody() {
        SubagentMessage.Split split = SubagentMessage.parseFirst(
                "<subagent id=\"ses_child\"></subagent>\nafter", "ses_child");
        assertEquals("", split.body);
        assertEquals("after", split.trailing);
    }

    @Test public void nullAndPlainTextAreNull() {
        assertNull(SubagentMessage.parseFirst(null, "ses_child"));
        assertNull(SubagentMessage.parseFirst("", "ses_child"));
        assertNull(SubagentMessage.parseFirst("quoting <subagent> syntax", "ses_child"));
        assertFalse(SubagentMessage.hasWrapper("nothing here"));
        assertTrue(SubagentMessage.hasWrapper("<subagent id=\"ses_child\">"));
        assertNull(SubagentMessage.parseFirst("<subagent id=\"ses_child\">x</subagent>", ""));
    }
}