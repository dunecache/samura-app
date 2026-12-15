package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * One agent-reported {@code configOptions} entry from a
 * {@code session/new} / {@code session/load} / {@code session/set_config_option}
 * result (spike #18 fixtures: ids {@code model}/{@code effort}/{@code mode},
 * each {@code {id,name,category,type:"select",currentValue,options:[{value,name}]}}).
 *
 * <p>Pure value object plus a tolerant parser: missing fields become empty
 * strings, options without a {@code name} use their {@code value} as the
 * label, and malformed/null input yields an empty list rather than throwing.
 * Effort may be absent for some models (spike §8), so callers must not
 * assume any id is present.
 */
public final class ConfigOptionInfo {

    /** One selectable value; {@code label} falls back to {@code value}. */
    public static final class ConfigOptionValue {
        public final String value;
        public final String label;

        public ConfigOptionValue(String value, String label) {
            this.value = value == null ? "" : value;
            this.label = label == null || label.isEmpty() ? this.value : label;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ConfigOptionValue)) return false;
            ConfigOptionValue other = (ConfigOptionValue) o;
            return value.equals(other.value) && label.equals(other.label);
        }

        @Override public int hashCode() {
            return Objects.hash(value, label);
        }

        @Override public String toString() {
            return "ConfigOptionValue{value=" + value + ",label=" + label + "}";
        }
    }

    public final String id;
    public final String category;
    public final String name;
    public final String currentValue;
    public final List<ConfigOptionValue> options;

    public ConfigOptionInfo(String id, String category, String name,
                            String currentValue, List<ConfigOptionValue> options) {
        this.id = id == null ? "" : id;
        this.category = category == null ? "" : category;
        this.name = name == null ? "" : name;
        this.currentValue = currentValue == null ? "" : currentValue;
        this.options = options == null
                ? Collections.<ConfigOptionValue>emptyList()
                : Collections.unmodifiableList(new ArrayList<>(options));
    }

    /** Display label for {@link #currentValue}: the matching option's label,
     *  otherwise the raw current value (possibly empty). */
    public String labelForCurrent() {
        if (currentValue != null && !currentValue.isEmpty()) {
            for (ConfigOptionValue option : options) {
                if (currentValue.equals(option.value)) return option.label;
            }
        }
        return currentValue == null ? "" : currentValue;
    }

    /** First entry with {@code id}, or {@code null} when absent. */
    public static ConfigOptionInfo findById(List<ConfigOptionInfo> options, String id) {
        if (options == null || id == null) return null;
        for (ConfigOptionInfo option : options) {
            if (option != null && id.equals(option.id)) return option;
        }
        return null;
    }

    /** Parses {@code result.configOptions}; null/missing/malformed -> empty. */
    public static List<ConfigOptionInfo> parseResult(JSONObject result) {
        if (result == null) return new ArrayList<>();
        return parseArray(result.optJSONArray("configOptions"));
    }

    /** Parses a {@code configOptions} array; entries without an id or
     *  options without a value are skipped, never throws. */
    public static List<ConfigOptionInfo> parseArray(JSONArray array) {
        List<ConfigOptionInfo> out = new ArrayList<>();
        if (array == null) return out;
        for (int i = 0; i < array.length(); i++) {
            JSONObject entry = array.optJSONObject(i);
            if (entry == null) continue;
            String id = entry.optString("id", "");
            if (id.isEmpty()) continue;
            JSONArray rawOptions = entry.optJSONArray("options");
            List<ConfigOptionValue> values = new ArrayList<>();
            if (rawOptions != null) {
                for (int j = 0; j < rawOptions.length(); j++) {
                    JSONObject raw = rawOptions.optJSONObject(j);
                    if (raw == null) continue;
                    String value = raw.optString("value", "");
                    if (value.isEmpty()) continue;
                    values.add(new ConfigOptionValue(value, raw.optString("name", "")));
                }
            }
            out.add(new ConfigOptionInfo(
                    id,
                    entry.optString("category", ""),
                    entry.optString("name", ""),
                    entry.optString("currentValue", ""),
                    values));
        }
        return out;
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof ConfigOptionInfo)) return false;
        ConfigOptionInfo other = (ConfigOptionInfo) o;
        return id.equals(other.id) && category.equals(other.category)
                && name.equals(other.name) && currentValue.equals(other.currentValue)
                && options.equals(other.options);
    }

    @Override public int hashCode() {
        return Objects.hash(id, category, name, currentValue, options);
    }

    @Override public String toString() {
        return "ConfigOptionInfo{id=" + id + ",category=" + category
                + ",name=" + name + ",currentValue=" + currentValue
                + ",options=" + options.size() + "}";
    }
}
