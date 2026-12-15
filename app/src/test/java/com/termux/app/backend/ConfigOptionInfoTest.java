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
 * {@link ConfigOptionInfo} parser over spike-#18 fixture-shaped
 * {@code configOptions} (ids model/effort/mode; see
 * spike/fixtures-config/02_session_new_summary.json).
 */
@RunWith(RobolectricTestRunner.class)
public class ConfigOptionInfoTest {

    private static final String FIXTURE_SHAPED =
        "["
        + "{\"id\":\"model\",\"name\":\"Model\",\"category\":\"model\",\"type\":\"select\","
        + "\"currentValue\":\"google/gemini-3.5-flash-lite\",\"options\":["
        + "{\"value\":\"google/gemini-2.5-flash-lite\",\"name\":\"google/Gemini 2.5 Flash-Lite\"},"
        + "{\"value\":\"google/gemini-3.5-flash-lite\",\"name\":\"google/Gemini 3.5 Flash Lite\"}]},"
        + "{\"id\":\"effort\",\"name\":\"Effort\",\"category\":\"thought_level\",\"type\":\"select\","
        + "\"currentValue\":\"default\",\"options\":["
        + "{\"value\":\"minimal\",\"name\":\"Minimal\"},"
        + "{\"value\":\"high\",\"name\":\"High\"},"
        + "{\"value\":\"default\",\"name\":\"Default\"}]},"
        + "{\"id\":\"mode\",\"name\":\"Session Mode\",\"category\":\"mode\",\"type\":\"select\","
        + "\"currentValue\":\"build\",\"options\":["
        + "{\"value\":\"build\",\"name\":\"Build\"},"
        + "{\"value\":\"plan\",\"name\":\"Plan\"}]}"
        + "]";

    private static JSONObject resultWith(String configOptionsArray) throws Exception {
        return new JSONObject("{\"configOptions\":" + configOptionsArray + "}");
    }

    @Test
    public void parsesFixtureShapedConfigOptions() throws Exception {
        List<ConfigOptionInfo> options = ConfigOptionInfo.parseResult(
                resultWith(FIXTURE_SHAPED));
        assertEquals(3, options.size());

        ConfigOptionInfo model = ConfigOptionInfo.findById(options, "model");
        assertEquals("Model", model.name);
        assertEquals("model", model.category);
        assertEquals("google/gemini-3.5-flash-lite", model.currentValue);
        assertEquals(2, model.options.size());
        assertEquals("google/Gemini 2.5 Flash-Lite", model.options.get(0).label);
        assertEquals("google/Gemini 3.5 Flash Lite", model.labelForCurrent());

        ConfigOptionInfo effort = ConfigOptionInfo.findById(options, "effort");
        assertEquals("thought_level", effort.category);
        assertEquals("default", effort.currentValue);
        assertEquals("Default", effort.labelForCurrent());
        assertEquals(3, effort.options.size());

        ConfigOptionInfo mode = ConfigOptionInfo.findById(options, "mode");
        assertEquals("build", mode.currentValue);
        assertEquals("Build", mode.labelForCurrent());
        assertEquals("plan", mode.options.get(1).value);
        assertEquals("Plan", mode.options.get(1).label);
    }

    @Test
    public void optionWithoutNameFallsBackToValueAsLabel() throws Exception {
        List<ConfigOptionInfo> options = ConfigOptionInfo.parseArray(new JSONArray(
            "[{\"id\":\"effort\",\"currentValue\":\"high\",\"options\":["
            + "{\"value\":\"high\"},{\"value\":\"low\",\"name\":\"\"}]}]"));
        ConfigOptionInfo effort = ConfigOptionInfo.findById(options, "effort");
        assertEquals("high", effort.options.get(0).label);
        assertEquals("low", effort.options.get(1).label);
        // Direct construction applies the same fallback.
        assertEquals("minimal",
                new ConfigOptionInfo.ConfigOptionValue("minimal", null).label);
        assertEquals("high", effort.labelForCurrent());
    }

    @Test
    public void missingFieldsAreTolerated() throws Exception {
        List<ConfigOptionInfo> options = ConfigOptionInfo.parseArray(new JSONArray(
            "[{\"id\":\"mode\"},{\"id\":\"model\",\"options\":[]} ]"));
        assertEquals(2, options.size());
        ConfigOptionInfo mode = ConfigOptionInfo.findById(options, "mode");
        assertEquals("", mode.category);
        assertEquals("", mode.name);
        assertEquals("", mode.currentValue);
        assertTrue(mode.options.isEmpty());
        assertEquals("", mode.labelForCurrent());
        // Entries without an id cannot be addressed; they are skipped.
        List<ConfigOptionInfo> skipped = ConfigOptionInfo.parseArray(new JSONArray(
            "[{\"currentValue\":\"build\"},{\"id\":\"mode\",\"currentValue\":\"plan\"}]"));
        assertEquals(1, skipped.size());
        assertEquals("mode", skipped.get(0).id);
    }

    @Test
    public void emptyAndMalformedInputIsTolerated() throws Exception {
        assertTrue(ConfigOptionInfo.parseArray(null).isEmpty());
        assertTrue(ConfigOptionInfo.parseResult(null).isEmpty());
        assertTrue(ConfigOptionInfo.parseResult(new JSONObject()).isEmpty());
        assertTrue(ConfigOptionInfo.parseArray(new JSONArray()).isEmpty());
        // Non-object entries and options without a value are skipped.
        List<ConfigOptionInfo> options = ConfigOptionInfo.parseArray(new JSONArray(
            "[\"nope\",42,null,"
            + "{\"id\":\"mode\",\"currentValue\":\"build\",\"options\":["
            + "{\"name\":\"No value\"},\"junk\",{\"value\":\"build\",\"name\":\"Build\"}]}]"));
        assertEquals(1, options.size());
        ConfigOptionInfo mode = options.get(0);
        assertEquals(1, mode.options.size());
        assertEquals("Build", mode.labelForCurrent());
        // Current value not among options: raw value is the label.
        List<ConfigOptionInfo> unknown = ConfigOptionInfo.parseArray(new JSONArray(
            "[{\"id\":\"effort\",\"currentValue\":\"ultra\",\"options\":["
            + "{\"value\":\"high\",\"name\":\"High\"}]}]"));
        assertEquals("ultra", unknown.get(0).labelForCurrent());
        assertNull(ConfigOptionInfo.findById(options, "model"));
        assertNull(ConfigOptionInfo.findById(null, "mode"));
    }
}
