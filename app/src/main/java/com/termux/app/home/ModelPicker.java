package com.termux.app.home;

import com.termux.app.backend.ConfigOptionInfo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Pure helpers for the model picker sheet (#45): provider grouping,
 * last-used Recent, and search matching over the agent's reported model
 * options. No view code, no Android types.
 */
public final class ModelPicker {

    /** Display cap for the Recent section. */
    public static final int RECENT_LIMIT = 5;

    /** Storage cap for the persisted history (headroom so filtering
     *  against a session's options can still surface five). */
    public static final int STORE_LIMIT = 8;

    private static final String RECENT_HEADER = "Recent";
    private static final String PINNED_HEADER = "Pinned";
    private static final String OTHER_HEADER = "Other";

    /** One flat adapter row: either a non-interactive section header or a
     *  selectable model value. */
    public static final class Row {
        /** Section name for header rows; null for model rows. */
        public final String header;
        public final ConfigOptionInfo.ConfigOptionValue value;

        private Row(String header, ConfigOptionInfo.ConfigOptionValue value) {
            this.header = header;
            this.value = value;
        }

        public static Row header(String header) {
            return new Row(header, null);
        }

        public static Row value(ConfigOptionInfo.ConfigOptionValue value) {
            return new Row(null, value);
        }

        public boolean isHeader() {
            return header != null;
        }
    }

    private ModelPicker() {
    }

    /** Provider prefix of a model id: the substring before the first
     *  {@code '/'}; the whole id when it has none. Null/empty → "". */
    public static String providerOf(String modelId) {
        if (modelId == null || modelId.isEmpty()) return "";
        int slash = modelId.indexOf('/');
        return slash < 0 ? modelId : modelId.substring(0, slash);
    }

    /**
     * Most-recent-first Recent list: history order (most-recent-first),
     * deduped, filtered to values present in {@code options}, capped at
     * {@link #RECENT_LIMIT}.
     */
    public static List<ConfigOptionInfo.ConfigOptionValue> recent(
            List<String> history, List<ConfigOptionInfo.ConfigOptionValue> options) {
        List<ConfigOptionInfo.ConfigOptionValue> out = new ArrayList<>();
        if (history == null || options == null || options.isEmpty()) return out;
        Set<String> seen = new HashSet<>();
        for (String id : history) {
            if (id == null || id.isEmpty() || !seen.add(id)) continue;
            for (ConfigOptionInfo.ConfigOptionValue option : options) {
                if (id.equals(option.value)) {
                    out.add(option);
                    break;
                }
            }
            if (out.size() >= RECENT_LIMIT) break;
        }
        return out;
    }

    /**
     * Flat rows for the un-searched state: the Pinned section (omitted
     * when empty) first, then the Recent section (pinned values removed —
     * a pinned model shows once, under Pinned), then one section per
     * provider in first-appearance order of the agent's option list,
     * models in agent order within a group (pinned values also stay in
     * their provider group: groups are the full inventory).
     */
    public static List<Row> sections(List<ConfigOptionInfo.ConfigOptionValue> options,
                                     List<String> recentValues,
                                     List<String> pinnedValues) {
        List<Row> rows = new ArrayList<>();
        List<ConfigOptionInfo.ConfigOptionValue> pinnedList =
                pinned(pinnedValues, options);
        if (!pinnedList.isEmpty()) {
            rows.add(Row.header(PINNED_HEADER));
            for (ConfigOptionInfo.ConfigOptionValue value : pinnedList) {
                rows.add(Row.value(value));
            }
        }
        Set<String> pinnedIds = new HashSet<>();
        if (pinnedValues != null) pinnedIds.addAll(pinnedValues);
        List<ConfigOptionInfo.ConfigOptionValue> recentList = new ArrayList<>();
        for (ConfigOptionInfo.ConfigOptionValue value : recent(recentValues, options)) {
            if (!pinnedIds.contains(value.value)) recentList.add(value);
        }
        if (!recentList.isEmpty()) {
            rows.add(Row.header(RECENT_HEADER));
            for (ConfigOptionInfo.ConfigOptionValue value : recentList) {
                rows.add(Row.value(value));
            }
        }
        List<String> providerOrder = new ArrayList<>();
        List<List<ConfigOptionInfo.ConfigOptionValue>> byProvider =
                new ArrayList<>();
        for (ConfigOptionInfo.ConfigOptionValue option : options) {
            String provider = providerOf(option.value);
            int index = providerOrder.indexOf(provider);
            if (index < 0) {
                providerOrder.add(provider);
                byProvider.add(new ArrayList<ConfigOptionInfo.ConfigOptionValue>());
                index = providerOrder.size() - 1;
            }
            byProvider.get(index).add(option);
        }
        for (int i = 0; i < providerOrder.size(); i++) {
            String header = providerOrder.get(i);
            rows.add(Row.header(header.isEmpty() ? OTHER_HEADER : header));
            for (ConfigOptionInfo.ConfigOptionValue value : byProvider.get(i)) {
                rows.add(Row.value(value));
            }
        }
        return rows;
    }

    /**
     * Pinned models in pin order, deduped and filtered to values present
     * in {@code options} (a pin for a model this session does not offer
     * is silently omitted while the pin itself persists).
     */
    public static List<ConfigOptionInfo.ConfigOptionValue> pinned(
            List<String> history, List<ConfigOptionInfo.ConfigOptionValue> options) {
        List<ConfigOptionInfo.ConfigOptionValue> out = new ArrayList<>();
        if (history == null || options == null || options.isEmpty()) return out;
        Set<String> seen = new HashSet<>();
        for (String id : history) {
            if (id == null || id.isEmpty() || !seen.add(id)) continue;
            for (ConfigOptionInfo.ConfigOptionValue option : options) {
                if (id.equals(option.value)) {
                    out.add(option);
                    break;
                }
            }
        }
        return out;
    }

    /** True when {@code option} matches {@code query}: case-insensitive
     *  substring on label OR value, plus every whitespace-separated query
     *  token must appear in the combined label+value haystack. A null or
     *  blank query matches everything. */
    public static boolean matches(ConfigOptionInfo.ConfigOptionValue option,
                                  String query) {
        if (option == null) return false;
        if (query == null) return true;
        String trimmed = query.trim();
        if (trimmed.isEmpty()) return true;
        String label = option.label == null ? "" : option.label;
        String value = option.value == null ? "" : option.value;
        String haystack = (label + " " + value).toLowerCase();
        String lowerQuery = trimmed.toLowerCase();
        if (haystack.contains(lowerQuery)) return true;
        List<String> tokens = new ArrayList<>(Arrays.asList(lowerQuery.split("\\s+")));
        for (String token : tokens) {
            if (token.isEmpty()) continue;
            if (!haystack.contains(token)) return false;
        }
        return true;
    }

    /** Flat agent-ordered matches for {@code query}; everything for a
     *  blank query. */
    public static List<ConfigOptionInfo.ConfigOptionValue> searchResults(
            List<ConfigOptionInfo.ConfigOptionValue> options, String query) {
        List<ConfigOptionInfo.ConfigOptionValue> out = new ArrayList<>();
        if (options == null) return out;
        for (ConfigOptionInfo.ConfigOptionValue option : options) {
            if (matches(option, query)) out.add(option);
        }
        return out;
    }

    /** Display header for a provider value ("" → "Other"). */
    public static String headerForProvider(String provider) {
        return provider == null || provider.isEmpty() ? OTHER_HEADER : provider;
    }

    /** Header used for the Recent section. */
    public static String recentHeader() {
        return RECENT_HEADER;
    }

    /** Header used for the Pinned section. */
    public static String pinnedHeader() {
        return PINNED_HEADER;
    }

    /**
     * The honest empty state when a query matches nothing: header text is
     * null and the row carries the message so the sheet never goes blank.
     * Returns null when the query is blank (sections are shown instead).
     */
    public static Row noResultsRow(String query) {
        String trimmed = query == null ? "" : query.trim();
        if (trimmed.isEmpty()) return null;
        return Row.value(new ConfigOptionInfo.ConfigOptionValue(
                "", "No models match \u201c" + trimmed + "\u201d"));
    }
}