package com.termux.app.home;

import com.termux.app.backend.ConfigOptionInfo;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

/**
 * {@link ConfigChips}: pure chip label/selection mapping for #19,
 * including the pending-switch latch rules (success completes only when
 * the confirmed value matches; failures match only their own session).
 * The sheet rendering itself is Activity wiring; every decision it
 * delegates to is covered here.
 */
@RunWith(RobolectricTestRunner.class)
public class ConfigChipsTest {

    private static ConfigOptionInfo option(String id, String current, String[][] values) {
        List<ConfigOptionInfo.ConfigOptionValue> opts = new java.util.ArrayList<>();
        for (String[] pair : values) {
            opts.add(new ConfigOptionInfo.ConfigOptionValue(pair[0], pair[1]));
        }
        return new ConfigOptionInfo(id, id, id, current, opts);
    }

    private static List<ConfigOptionInfo> confirmedOptions() {
        return Arrays.asList(
            option("model", "google/gemini-3.5-flash-lite", new String[][]{
                {"google/gemini-2.5-flash-lite", "google/Gemini 2.5 Flash-Lite"},
                {"google/gemini-3.5-flash-lite", "google/Gemini 3.5 Flash Lite"}}),
            option("effort", "high", new String[][]{
                {"minimal", "Minimal"}, {"high", "High"}, {"default", "Default"}}),
            option("mode", "plan", new String[][]{
                {"build", "Build"}, {"plan", "Plan"}}));
    }

    @Test
    public void labelForPrefersCurrentOptionDisplayName() {
        List<ConfigOptionInfo> options = confirmedOptions();
        assertEquals("google/Gemini 3.5 Flash Lite", ConfigChips.modelLabel(options));
        assertEquals("High", ConfigChips.effortLabel(options));
        assertEquals("Plan", ConfigChips.modeLabel(options));
    }

    @Test
    public void labelForFallsBackToCurrentValueWhenNotInOptions() {
        List<ConfigOptionInfo> options = Collections.singletonList(
            option("effort", "ultra", new String[][]{{"high", "High"}}));
        assertEquals("ultra", ConfigChips.effortLabel(options));
        assertEquals("ultra", ConfigChips.labelFor(options, "effort", "\u2014"));
    }

    @Test
    public void labelForFallsBackWhenOptionMissingOrCurrentEmpty() {
        // No confirmed option => honest unknown for every chip, never a
        // placebo default presented as agent state. (Effort is also
        // model-dependent and may be absent entirely, spike #18.)
        List<ConfigOptionInfo> noEffort = Collections.singletonList(
            option("mode", "build", new String[][]{{"build", "Build"}}));
        assertEquals("\u2014", ConfigChips.effortLabel(noEffort));
        assertEquals("\u2014", ConfigChips.modelLabel(noEffort));
        assertEquals("Build", ConfigChips.modeLabel(noEffort));
        assertEquals("\u2014", ConfigChips.modeLabel(null));
        assertEquals("\u2014", ConfigChips.modelLabel(Collections.emptyList()));
        assertEquals("\u2014", ConfigChips.effortLabel(null));
        // Present but no value reported yet: still unknown, never blank.
        List<ConfigOptionInfo> emptyCurrent = Collections.singletonList(
            option("model", "", new String[][]{{"google/x", "google/X"}}));
        assertEquals("\u2014", ConfigChips.modelLabel(emptyCurrent));
        assertEquals("\u2014", ConfigChips.FALLBACK_MODE);
        assertEquals("\u2014", ConfigChips.FALLBACK_MODEL);
        assertEquals("\u2014", ConfigChips.FALLBACK_EFFORT);
    }

    @Test
    public void nextModeValueTogglesBuildPlan() {
        ConfigOptionInfo build = option("mode", "build", new String[][]{
            {"build", "Build"}, {"plan", "Plan"}});
        ConfigOptionInfo plan = option("mode", "plan", new String[][]{
            {"build", "Build"}, {"plan", "Plan"}});
        assertEquals("plan", ConfigChips.nextModeValue(build));
        assertEquals("build", ConfigChips.nextModeValue(plan));
    }

    @Test
    public void nextModeValueIsNullWhenNoSwitchIsPossible() {
        assertNull(ConfigChips.nextModeValue(null));
        assertNull(ConfigChips.nextModeValue(
            option("mode", "build", new String[][]{})));
        assertNull(ConfigChips.nextModeValue(
            option("mode", "build", new String[][]{{"build", "Build"}})));
    }

    @Test
    public void pendingSwitchCompletesOnlyOnMatchingConfirmedValue() {
        // Latch release on success requires the pending session's config
        // to be confirmed at the requested value.
        ConfigChips.PendingSwitch pending =
                new ConfigChips.PendingSwitch("ses_a", "mode", "plan");
        List<ConfigOptionInfo> planNow = Collections.singletonList(
            option("mode", "plan", new String[][]{{"build", "Build"}, {"plan", "Plan"}}));
        List<ConfigOptionInfo> stillBuild = Collections.singletonList(
            option("mode", "build", new String[][]{{"build", "Build"}, {"plan", "Plan"}}));
        assertEquals(true, ConfigChips.completesPending(pending, "ses_a", planNow));
        // Load/new capture showing the old value must not clear the latch.
        assertEquals(false, ConfigChips.completesPending(pending, "ses_a", stillBuild));
        // After a session switch, another session's confirmation is inert.
        assertEquals(false, ConfigChips.completesPending(pending, "ses_b", planNow));
        assertEquals(false, ConfigChips.completesPending(null, "ses_a", planNow));
        assertEquals(false, ConfigChips.completesPending(pending, "ses_a", null));
    }

    @Test
    public void pendingSwitchFailureMatchingIgnoresOtherSession() {
        // Error-revert correlation: only the pending switch's own failure
        // (same session, same config) may release the latch.
        ConfigChips.PendingSwitch pending =
                new ConfigChips.PendingSwitch("ses_b", "model", "google/x");
        assertEquals(true, ConfigChips.matchesPendingFailure(pending, "ses_b", "model"));
        assertEquals(true, ConfigChips.matchesPendingFailure(pending, "ses_b", ""));
        assertEquals(false, ConfigChips.matchesPendingFailure(pending, "ses_a", "model"));
        assertEquals(false, ConfigChips.matchesPendingFailure(pending, "ses_b", "effort"));
        assertEquals(false, ConfigChips.matchesPendingFailure(null, "ses_b", "model"));
        assertEquals(false, ConfigChips.matchesPendingFailure(pending, null, "model"));
    }

    @Test
    public void failedStatusSessionParsing() {
        assertEquals("ses_a", ConfigChips.failedSessionId(
                "session/set_config_option failed [ses_a]: set_config boom"));
        assertEquals("ses_dead", ConfigChips.failedSessionId(
                "session/set_config_option failed [ses_dead]: acp not running"));
        assertNull(ConfigChips.failedSessionId("acp not running"));
        assertNull(ConfigChips.failedSessionId(
                "session/set_config_option failed: no session bracket"));
        assertNull(ConfigChips.failedSessionId(null));
    }

    @Test
    public void indexOfCurrentMarksTheCheckedPickerRow() {
        ConfigOptionInfo effort = ConfigChips.findById(confirmedOptions(), "effort");
        assertEquals(1, ConfigChips.indexOfCurrent(effort));
        assertEquals(-1, ConfigChips.indexOfCurrent(null));
        assertEquals(-1, ConfigChips.indexOfCurrent(
            option("effort", "ultra", new String[][]{{"high", "High"}})));
        assertNull(ConfigChips.findById(confirmedOptions(), "missing"));
        assertNull(ConfigChips.findById(null, "mode"));
    }

    @Test
    public void hasUnknownChipTrueWhenAnyChipUnconfirmed() {
        // #43: drives the bounded chip-refresh loop; null/empty options
        // mean every chip is unknown.
        assertEquals(true, ConfigChips.hasUnknownChip(null));
        assertEquals(true, ConfigChips.hasUnknownChip(Collections.emptyList()));
        // Any single unconfirmed chip keeps the predicate true.
        List<ConfigOptionInfo> noModel = Arrays.asList(
            option("effort", "high", new String[][]{{"high", "High"}}),
            option("mode", "plan", new String[][]{{"plan", "Plan"}}));
        assertEquals(true, ConfigChips.hasUnknownChip(noModel));
        List<ConfigOptionInfo> noMode = Arrays.asList(
            option("model", "google/x", new String[][]{{"google/x", "google/X"}}),
            option("effort", "high", new String[][]{{"high", "High"}}));
        assertEquals(true, ConfigChips.hasUnknownChip(noMode));
        // Empty current value is unknown even when the option exists.
        List<ConfigOptionInfo> emptyCurrent = Arrays.asList(
            option("model", "", new String[][]{{"google/x", "google/X"}}),
            option("effort", "high", new String[][]{{"high", "High"}}),
            option("mode", "plan", new String[][]{{"plan", "Plan"}}));
        assertEquals(true, ConfigChips.hasUnknownChip(emptyCurrent));
    }

    @Test
    public void hasUnknownChipTrueWhenOnlyEffortAbsent() {
        // Effort is model-dependent and may be legitimately absent
        // (spike #18): the predicate stays true, so callers must bound
        // any retry loop instead of chasing effort forever (#43).
        List<ConfigOptionInfo> noEffort = Arrays.asList(
            option("model", "google/x", new String[][]{{"google/x", "google/X"}}),
            option("mode", "build", new String[][]{{"build", "Build"}}));
        assertEquals("\u2014", ConfigChips.effortLabel(noEffort));
        assertEquals(true, ConfigChips.hasUnknownChip(noEffort));
    }

    @Test
    public void hasUnknownChipFalseWhenAllConfirmed() {
        assertEquals(false, ConfigChips.hasUnknownChip(confirmedOptions()));
    }

    @Test
    public void chipAlphaDimsUnknownAndDisabled() {
        assertEquals(1f, ConfigChips.chipAlpha(true, false), 0f);
        assertEquals(0.5f, ConfigChips.chipAlpha(true, true), 0f);
        assertEquals(0.5f, ConfigChips.chipAlpha(false, false), 0f);
        assertEquals(0.5f, ConfigChips.chipAlpha(false, true), 0f);
    }
}
