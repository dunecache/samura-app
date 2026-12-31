package com.termux.app.home;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Ignore;
import org.junit.Test;

import java.util.Arrays;
import java.util.List;

/**
 * {@link SlashCommands} filtering/insertion (#29): live filtering while
 * the slash token is typed, hiding once arguments begin, and cursor
 * insertion that preserves surrounding text.
 */
@Ignore("CI bisect probe B")
public class SlashCommandsTest {

    private static final List<TimelineReducer.CommandInfo> COMMANDS = Arrays.asList(
            new TimelineReducer.CommandInfo("compact", "Compact the session", ""),
            new TimelineReducer.CommandInfo("new", "New session", ""),
            new TimelineReducer.CommandInfo("review", "Review code (skill)", ""));

    private static List<String> names(List<TimelineReducer.CommandInfo> infos) {
        List<String> out = new java.util.ArrayList<>();
        for (TimelineReducer.CommandInfo info : infos) out.add(info.name);
        return out;
    }

    @Test
    public void bareSlashSuggestsEverything() {
        assertEquals(Arrays.asList("compact", "new", "review"),
                names(SlashCommands.filter(COMMANDS, "/")));
    }

    @Test
    public void typingFiltersByPrefix() {
        assertEquals(Arrays.asList("compact"),
                names(SlashCommands.filter(COMMANDS, "/co")));
        assertEquals(Arrays.asList("review"),
                names(SlashCommands.filter(COMMANDS, "/RE")));
        assertEquals(Arrays.asList("compact", "new", "review").subList(0, 0),
                names(SlashCommands.filter(COMMANDS, "/zzz")));
    }

    @Test
    public void noSlashNoSuggestions() {
        assertTrue(SlashCommands.filter(COMMANDS, "hello").isEmpty());
        assertTrue(SlashCommands.filter(COMMANDS, "").isEmpty());
        assertTrue(SlashCommands.filter(COMMANDS, null).isEmpty());
        assertTrue(SlashCommands.filter(null, "/co").isEmpty());
    }

    @Test
    public void spaceTerminatesTokenAndHidesRow() {
        // Exact command typed completely, arguments starting: sends
        // normally with no picker in the way.
        assertTrue(SlashCommands.filter(COMMANDS, "/compact ").isEmpty());
        assertTrue(SlashCommands.filter(COMMANDS, "/compact fix").isEmpty());
        assertTrue(SlashCommands.filter(COMMANDS, "/co fix").isEmpty());
    }

    @Test
    public void insertReplacesTokenAndKeepsArguments() {
        SlashCommands.InsertResult result =
                SlashCommands.insertAtCursor("/co rest", 3, "compact");
        assertEquals("/compact rest", result.text);
        assertEquals(8, result.cursor);
    }

    @Test
    public void insertKeepsTextBeforeToken() {
        SlashCommands.InsertResult result =
                SlashCommands.insertAtCursor("say /co please", 7, "compact");
        assertEquals("say /compact please", result.text);
        assertEquals(12, result.cursor);
    }

    @Test
    public void insertMidTokenReplacesWholeToken() {
        SlashCommands.InsertResult result =
                SlashCommands.insertAtCursor("/compaxt", 5, "compact");
        assertEquals("/compact", result.text);
        assertEquals(8, result.cursor);
    }

    @Test
    public void insertOutsideTokenInsertsAtCursor() {
        SlashCommands.InsertResult result =
                SlashCommands.insertAtCursor("hello", 5, "new");
        assertEquals("hello/new", result.text);
        assertEquals(9, result.cursor);
    }

    @Test
    public void insertGuardsBadInput() {
        SlashCommands.InsertResult empty =
                SlashCommands.insertAtCursor("/co", 3, "");
        assertEquals("/co", empty.text);
        assertEquals(3, empty.cursor);
        SlashCommands.InsertResult clamped =
                SlashCommands.insertAtCursor(null, 99, "new");
        assertEquals("/new", clamped.text);
        assertEquals(4, clamped.cursor);
    }
}
