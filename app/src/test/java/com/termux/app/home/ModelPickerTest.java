package com.termux.app.home;

import com.termux.app.backend.ConfigOptionInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class ModelPickerTest {

    private static ConfigOptionInfo.ConfigOptionValue v(String value, String label) {
        return new ConfigOptionInfo.ConfigOptionValue(value, label);
    }

    /** Fixture-shaped inventory: 29 models, google then opencode
     *  (spike prompt_unauth.json trimmed). */
    private static List<ConfigOptionInfo.ConfigOptionValue> fixture() {
        List<ConfigOptionInfo.ConfigOptionValue> options = new ArrayList<>();
        options.add(v("google/gemini-3.5-flash-lite", "google/Gemini 3.5 Flash Lite"));
        options.add(v("google/gemini-2.5-flash-lite", "google/Gemini 2.5 Flash-Lite"));
        options.add(v("google/gemini-3.1-pro-preview", "google/Gemini 3.1 Pro Preview"));
        options.add(v("opencode/big-pickle", "opencode/Big Pickle"));
        options.add(v("opencode/muse-ember-1.1-free", "opencode/Muse Ember 1.1 Free"));
        return options;
    }

    @Test public void providerOfHandlesSlashAndMissing() {
        assertEquals("google", ModelPicker.providerOf("google/gemini-2.5-flash-lite"));
        assertEquals("gpt-4o", ModelPicker.providerOf("gpt-4o"));
        assertEquals("", ModelPicker.providerOf(null));
        assertEquals("", ModelPicker.providerOf(""));
    }

    @Test public void recentDedupesCapsAndFiltersAbsent() {
        List<ConfigOptionInfo.ConfigOptionValue> options = fixture();
        List<String> history = new ArrayList<>();
        history.add("opencode/muse-ember-1.1-free");
        history.add("opencode/muse-ember-1.1-free"); // dup → single entry
        history.add("google/gemini-2.5-flash-lite");
        history.add("vendor/gone"); // not offered → dropped
        history.add("google/gemini-3.1-pro-preview");
        history.add("opencode/big-pickle");
        List<ConfigOptionInfo.ConfigOptionValue> recent = ModelPicker.recent(history, options);
        assertEquals(4, recent.size());
        assertEquals("opencode/muse-ember-1.1-free", recent.get(0).value);
        assertEquals("google/gemini-2.5-flash-lite", recent.get(1).value);
        assertEquals("google/gemini-3.1-pro-preview", recent.get(2).value);
        assertEquals("opencode/big-pickle", recent.get(3).value);
    }

    @Test public void recentCapsAtFiveAndNullSafe() {
        List<ConfigOptionInfo.ConfigOptionValue> options = fixture();
        List<String> history = new ArrayList<>();
        history.add("opencode/big-pickle");
        history.add("google/gemini-3.1-pro-preview");
        history.add("opencode/muse-ember-1.1-free");
        history.add("google/gemini-2.5-flash-lite");
        history.add("google/gemini-3.5-flash-lite");
        history.add("opencode/extra");
        assertEquals(5, ModelPicker.recent(history, options).size());
        assertTrue(ModelPicker.recent(null, options).isEmpty());
        assertTrue(ModelPicker.recent(history, null).isEmpty());
        assertEquals(5, ModelPicker.RECENT_LIMIT);
        assertEquals(8, ModelPicker.STORE_LIMIT);
    }

    @Test public void sectionsOrderRecentGroupsAndAgentOrderWithinGroup() {
        List<ConfigOptionInfo.ConfigOptionValue> options = fixture();
        List<String> history = new ArrayList<>();
        history.add("google/gemini-2.5-flash-lite");
        List<ModelPicker.Row> rows = ModelPicker.sections(options, history, null);

        // Recent header + 1 recent row, then google group, then opencode.
        assertTrue(rows.get(0).isHeader());
        assertEquals("Recent", rows.get(0).header);
        assertEquals("google/gemini-2.5-flash-lite", rows.get(1).value.value);

        int googleHeader = -1, opencodeHeader = -1;
        for (int i = 0; i < rows.size(); i++) {
            if (!rows.get(i).isHeader()) continue;
            if ("google".equals(rows.get(i).header)) googleHeader = i;
            if ("opencode".equals(rows.get(i).header)) opencodeHeader = i;
        }
        assertTrue("both group headers present", googleHeader > 0 && opencodeHeader > googleHeader);
        // google group keeps agent order and includes the recent model.
        assertEquals("google/gemini-3.5-flash-lite",
                rows.get(googleHeader + 1).value.value);
        assertEquals("google/gemini-2.5-flash-lite",
                rows.get(googleHeader + 2).value.value);
        assertEquals("google/gemini-3.1-pro-preview",
                rows.get(googleHeader + 3).value.value);
        assertEquals("opencode/big-pickle",
                rows.get(opencodeHeader + 1).value.value);
        // No Recent header at all when history is empty/absent.
        List<ModelPicker.Row> plain = ModelPicker.sections(options, null, null);
        assertFalse(plain.get(0).header.equals("Recent"));
        assertEquals("google", plain.get(0).header);
    }

    @Test public void matchesLabelValueTokensAndBlank() {
        ConfigOptionInfo.ConfigOptionValue gemini =
                v("google/gemini-2.5-flash-lite", "google/Gemini 2.5 Flash-Lite");
        assertTrue(ModelPicker.matches(gemini, "gemini"));
        assertTrue(ModelPicker.matches(gemini, "GEMINI"));
        assertTrue(ModelPicker.matches(gemini, "2.5"));
        assertTrue(ModelPicker.matches(gemini, "gemini flash"));
        assertTrue(ModelPicker.matches(gemini, "lite flash"));
        assertFalse(ModelPicker.matches(gemini, "gpt"));
        assertFalse(ModelPicker.matches(gemini, "gemini gpt"));
        assertTrue(ModelPicker.matches(gemini, "   "));
        assertTrue(ModelPicker.matches(gemini, null));
        assertFalse(ModelPicker.matches(null, "gemini"));
    }

    @Test public void searchResultsPreserveAgentOrder() {
        List<ConfigOptionInfo.ConfigOptionValue> options = fixture();
        List<ConfigOptionInfo.ConfigOptionValue> hits =
                ModelPicker.searchResults(options, "gemini");
        assertEquals(3, hits.size());
        assertEquals("google/gemini-3.5-flash-lite", hits.get(0).value);
        assertEquals("google/gemini-2.5-flash-lite", hits.get(1).value);
        assertEquals("google/gemini-3.1-pro-preview", hits.get(2).value);
        assertTrue(ModelPicker.searchResults(options, "zzz").isEmpty());
        assertTrue(ModelPicker.searchResults(null, "gemini").isEmpty());
    }

    @Test public void pinnedOrderDedupeAndAbsentOmitted() {
        List<ConfigOptionInfo.ConfigOptionValue> options = fixture();
        List<String> pinnedIds = new ArrayList<>();
        pinnedIds.add("opencode/big-pickle");
        pinnedIds.add("opencode/big-pickle"); // dedupe
        pinnedIds.add("google/gemini-2.5-flash-lite");
        pinnedIds.add("vendor/gone"); // not offered → omitted
        List<ConfigOptionInfo.ConfigOptionValue> pinned =
                ModelPicker.pinned(pinnedIds, options);
        assertEquals(2, pinned.size());
        assertEquals("opencode/big-pickle", pinned.get(0).value);
        assertEquals("google/gemini-2.5-flash-lite", pinned.get(1).value);
        assertTrue(ModelPicker.pinned(null, options).isEmpty());
    }

    @Test public void sectionsPutPinnedFirstAndDedupeRecent() {
        List<ConfigOptionInfo.ConfigOptionValue> options = fixture();
        List<String> history = new ArrayList<>();
        history.add("google/gemini-2.5-flash-lite"); // also pinned below
        history.add("opencode/big-pickle");
        List<String> pinnedIds = new ArrayList<>();
        pinnedIds.add("google/gemini-2.5-flash-lite");
        pinnedIds.add("opencode/muse-ember-1.1-free");

        List<ModelPicker.Row> rows =
                ModelPicker.sections(options, history, pinnedIds);
        assertTrue(rows.get(0).isHeader());
        assertEquals("Pinned", rows.get(0).header);
        assertEquals("google/gemini-2.5-flash-lite", rows.get(1).value.value);
        assertEquals("opencode/muse-ember-1.1-free", rows.get(2).value.value);

        int recentHeader = -1;
        for (int i = 0; i < rows.size(); i++) {
            if ("Recent".equals(rows.get(i).header)) recentHeader = i;
        }
        assertTrue(recentHeader > 2);
        // Recent holds only opencode/big-pickle (the other one is Pinned).
        assertEquals("opencode/big-pickle",
                rows.get(recentHeader + 1).value.value);

        // No pins → no Pinned section at all (identical to #45 output).
        assertFalse(ModelPicker.sections(options, history, null)
                .get(0).header.equals("Pinned"));
        assertTrue(ModelPicker.sections(options, history,
                        new ArrayList<String>()).get(0).header.equals("Recent"));
        assertEquals("Recent", ModelPicker.recentHeader());
        assertEquals("Pinned", ModelPicker.pinnedHeader());
    }

    @Test public void noResultsRowAndHeaderHelpers() {
        ModelPicker.Row row = ModelPicker.noResultsRow("gem");
        assertFalse(row.isHeader());
        assertEquals("No models match \u201cgem\u201d", row.value.label);
        assertTrue(row.value.value.isEmpty());
        assertNull(ModelPicker.noResultsRow(""));
        assertNull(ModelPicker.noResultsRow(null));
        assertEquals("Other", ModelPicker.headerForProvider(""));
        assertEquals("Other", ModelPicker.headerForProvider(null));
        assertEquals("opencode", ModelPicker.headerForProvider("opencode"));
        assertEquals("Recent", ModelPicker.recentHeader());
    }
}