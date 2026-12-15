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
 * {@link ConfigChips}: pure chip label/selection mapping for #19. The
 * Activity wiring (sheet, disabled-while-in-flight, confirmed-only label
 * updates) is exercised only manually; these helpers carry every decision
 * that can be made without a view.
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
        // Effort is model-dependent and may be absent entirely (spike #18).
        List<ConfigOptionInfo> noEffort = Collections.singletonList(
            option("mode", "build", new String[][]{{"build", "Build"}}));
        assertEquals("\u2014", ConfigChips.effortLabel(noEffort));
        assertEquals("Default model", ConfigChips.modelLabel(noEffort));
        assertEquals("Build", ConfigChips.modeLabel(noEffort));
        assertEquals("Build", ConfigChips.modeLabel(null));
        assertEquals("Default model", ConfigChips.modelLabel(Collections.emptyList()));
        assertEquals("\u2014", ConfigChips.effortLabel(null));
        // Present but no value reported yet: still the fallback, never blank.
        List<ConfigOptionInfo> emptyCurrent = Collections.singletonList(
            option("model", "", new String[][]{{"google/x", "google/X"}}));
        assertEquals("Default model", ConfigChips.modelLabel(emptyCurrent));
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
    public void indexOfCurrentMarksTheCheckedPickerRow() {
        ConfigOptionInfo effort = ConfigChips.findById(confirmedOptions(), "effort");
        assertEquals(1, ConfigChips.indexOfCurrent(effort));
        assertEquals(-1, ConfigChips.indexOfCurrent(null));
        assertEquals(-1, ConfigChips.indexOfCurrent(
            option("effort", "ultra", new String[][]{{"high", "High"}})));
        assertNull(ConfigChips.findById(confirmedOptions(), "missing"));
        assertNull(ConfigChips.findById(null, "mode"));
    }
}
