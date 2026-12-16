package com.termux.app.home;

import com.termux.app.backend.ConfigOptionInfo;

import java.util.List;

/**
 * Pure chip label/selection mapping for the home composer's config chips
 * (#19), extracted from {@code HomeActivity} so the formatting and toggle
 * rules are unit-testable without a view (same pattern as
 * {@link RingView#percentFor}). Labels always come from agent-confirmed
 * options: display name of the current option, else the raw current value,
 * else an honest unknown ("—") — never an invented default shown as if
 * the agent had confirmed it. The pending-switch latch matching rules
 * live here for the same reason.
 */
public final class ConfigChips {

    public static final String ID_MODEL = "model";
    public static final String ID_EFFORT = "effort";
    public static final String ID_MODE = "mode";

    /** Unknown until an agent-confirmed option says otherwise. */
    public static final String UNKNOWN = "\u2014";
    public static final String FALLBACK_MODE = UNKNOWN;
    public static final String FALLBACK_MODEL = UNKNOWN;
    public static final String FALLBACK_EFFORT = UNKNOWN;

    /** Status prefix emitted by the backend for every failed switch:
     *  {@code session/set_config_option failed [<sessionId>]: <message>}. */
    public static final String CONFIG_FAILURE_PREFIX = "session/set_config_option failed";

    /** One in-flight switch: the session/config it was issued for and the
     *  value the agent must confirm before the latch may clear. */
    public static final class PendingSwitch {
        public final String sessionId;
        public final String configId;
        public final String value;

        public PendingSwitch(String sessionId, String configId, String value) {
            this.sessionId = sessionId == null ? "" : sessionId;
            this.configId = configId == null ? "" : configId;
            this.value = value == null ? "" : value;
        }
    }

    /**
     * True only when a confirmed refresh proves this exact switch landed:
     * same session, and the confirmed current value for the pending
     * config equals the requested value. Load/new captures arriving while
     * a switch is in flight show the old value and must not clear it.
     */
    public static boolean completesPending(PendingSwitch pending, String sessionId,
                                           List<ConfigOptionInfo> confirmed) {
        if (pending == null || sessionId == null
                || !pending.sessionId.equals(sessionId)) {
            return false;
        }
        ConfigOptionInfo info = findById(confirmed, pending.configId);
        return info != null && pending.value.equals(info.currentValue);
    }

    /**
     * True when a failure callback belongs to the pending switch: same
     * session (and config, when the failure carries one). A late failure
     * for a previous session must not clear a newer session's latch.
     */
    public static boolean matchesPendingFailure(PendingSwitch pending, String sessionId,
                                                String configId) {
        if (pending == null || sessionId == null
                || !pending.sessionId.equals(sessionId)) {
            return false;
        }
        return configId == null || configId.isEmpty()
                || pending.configId.equals(configId);
    }

    /** Session id embedded in a config-failure status, or {@code null}. */
    public static String failedSessionId(String status) {
        if (status == null || !status.startsWith(CONFIG_FAILURE_PREFIX + " [")) {
            return null;
        }
        int start = CONFIG_FAILURE_PREFIX.length() + 2;
        int end = status.indexOf(']', start);
        if (end <= start) return null;
        return status.substring(start, end);
    }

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
     * True while any chip still lacks an agent-confirmed value (#43).
     * Effort is model-dependent and may be legitimately absent (spike
     * #18), so callers must bound any retry loop on this predicate
     * rather than chase it forever.
     */
    public static boolean hasUnknownChip(List<ConfigOptionInfo> options) {
        return UNKNOWN.equals(modeLabel(options))
                || UNKNOWN.equals(modelLabel(options))
                || UNKNOWN.equals(effortLabel(options));
    }

    /** Chip alpha: full only when enabled and confirmed; unknown chips
     *  render dimmed as loading, disabled chips keep the dimmed look. */
    public static float chipAlpha(boolean enabled, boolean unknown) {
        return enabled && !unknown ? 1f : 0.5f;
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
