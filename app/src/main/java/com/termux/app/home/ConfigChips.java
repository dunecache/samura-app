package com.termux.app.home;

import com.termux.app.backend.ConfigOptionInfo;

import java.util.List;

/**
 * Pure chip label/selection mapping for the home composer's config chips
 * (#19), extracted from {@code HomeActivity} so the formatting and toggle
 * rules are unit-testable without a view (same pattern as
 * {@link RingView#percentFor}). Labels always come from agent-confirmed
 * options: display name of the current option, else the raw current value,
 * else the caller's per-chip fallback.
 */
public final class ConfigChips {

    public static final String ID_MODEL = "model";
    public static final String ID_EFFORT = "effort";
    public static final String ID_MODE = "mode";

    public static final String FALLBACK_MODE = "Build";
    public static final String FALLBACK_MODEL = "Default model";
    public static final String FALLBACK_EFFORT = "\u2014";

    private ConfigChips() { }

    public static ConfigOptionInfo findById(List<ConfigOptionInfo> options, String configId) {
        return ConfigOptionInfo.findById(options, configId);
    }

    /** Chip text for one config id from confirmed options. */
    public static String labelFor(List<ConfigOptionInfo> options, String configId,
                                  String fallback) {
        ConfigOptionInfo info = findById(options, configId);
        if (info == null) return fallback;
        String label = info.labelForCurrent();
        return label != null && !label.isEmpty() ? label : fallback;
    }

    public static String modeLabel(List<ConfigOptionInfo> options) {
        return labelFor(options, ID_MODE, FALLBACK_MODE);
    }

    public static String modelLabel(List<ConfigOptionInfo> options) {
        return labelFor(options, ID_MODEL, FALLBACK_MODEL);
    }

    public static String effortLabel(List<ConfigOptionInfo> options) {
        return labelFor(options, ID_EFFORT, FALLBACK_EFFORT);
    }

    /**
     * Value the mode chip should switch to: the other of build/plan when
     * the current value is one of them, otherwise the first option that is
     * not current. {@code null} when no switch is possible (no mode option,
     * or no alternative value offered).
     */
    public static String nextModeValue(ConfigOptionInfo mode) {
        if (mode == null || mode.options.isEmpty()) return null;
        String current = mode.currentValue == null ? "" : mode.currentValue;
        String preferred = null;
        if ("build".equals(current)) preferred = "plan";
        else if ("plan".equals(current)) preferred = "build";
        if (preferred != null && hasValue(mode, preferred)) return preferred;
        for (ConfigOptionInfo.ConfigOptionValue option : mode.options) {
            if (!current.equals(option.value)) return option.value;
        }
        return null;
    }

    /** Index of the current value in {@code info.options}, or -1. */
    public static int indexOfCurrent(ConfigOptionInfo info) {
        if (info == null) return -1;
        for (int i = 0; i < info.options.size(); i++) {
            if (info.options.get(i).value.equals(info.currentValue)) return i;
        }
        return -1;
    }

    private static boolean hasValue(ConfigOptionInfo info, String value) {
        for (ConfigOptionInfo.ConfigOptionValue option : info.options) {
            if (value.equals(option.value)) return true;
        }
        return false;
    }
}
