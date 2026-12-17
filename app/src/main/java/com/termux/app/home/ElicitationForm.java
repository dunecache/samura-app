package com.termux.app.home;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure parser/mapper for ACP form elicitation schemas (the question tool).
 * Turns {@code requestedSchema} into renderable fields and maps the user's
 * answers back into the {@code content} object expected by
 * {@code elicitation/create}. No Android dependencies; {@code HomeActivity}
 * owns the rendering.
 */
public final class ElicitationForm {

    public static final String TYPE_SELECT = "select";
    public static final String TYPE_MULTISELECT = "multiselect";
    public static final String TYPE_TEXT = "text";
    public static final String TYPE_NUMBER = "number";
    public static final String TYPE_BOOLEAN = "boolean";

    public static final class Option {
        public final String value;
        public final String title;
        public final String description;

        Option(String value, String title, String description) {
            this.value = value;
            this.title = title == null || title.trim().isEmpty() ? value : title;
            this.description = description == null ? "" : description;
        }
    }

    public static final class Field {
        public final String key;
        public final String type;
        public final String title;
        public final String description;
        public final boolean required;
        public final List<Option> options;
        public final boolean custom;
        public final String customKey;
        public final String customTitle;
        public final String customDescription;
        public final boolean hasDefault;
        public final Object defaultValue;
        public final boolean integer;

        Field(String key, String type, String title, String description,
              boolean required, List<Option> options, boolean custom,
              String customKey, String customTitle, String customDescription,
              boolean hasDefault, Object defaultValue, boolean integer) {
            this.key = key;
            this.type = type;
            this.title = title;
            this.description = description;
            this.required = required;
            this.options = Collections.unmodifiableList(new ArrayList<>(options));
            this.custom = custom;
            this.customKey = customKey;
            this.customTitle = customTitle;
            this.customDescription = customDescription;
            this.hasDefault = hasDefault;
            this.defaultValue = defaultValue;
            this.integer = integer;
        }
    }

    public static final class Form {
        private final List<Field> fields;

        Form(List<Field> fields) {
            this.fields = Collections.unmodifiableList(new ArrayList<>(fields));
        }

        public List<Field> fields() {
            return fields;
        }

        public Field field(String key) {
            if (key == null) return null;
            for (Field f : fields) {
                if (key.equals(f.key)) return f;
            }
            return null;
        }

        public boolean isEmpty() {
            return fields.isEmpty();
        }
    }

    /** Mutable per-card answer state keyed by field key. */
    public static final class Answer {
        private final Map<String, String> selections = new LinkedHashMap<>();
        private final Map<String, String> customs = new LinkedHashMap<>();
        private final Map<String, Set<String>> multis = new LinkedHashMap<>();
        private final Map<String, String> texts = new LinkedHashMap<>();
        private final Map<String, Boolean> booleans = new LinkedHashMap<>();

        public void setSelection(String key, String value) {
            if (key == null) return;
            if (value == null || value.isEmpty()) selections.remove(key);
            else selections.put(key, value);
        }

        public void clearSelection(String key) {
            if (key != null) selections.remove(key);
        }

        public void setCustom(String key, String value) {
            if (key == null) return;
            if (value == null || value.trim().isEmpty()) customs.remove(key);
            else customs.put(key, value);
        }

        public void setMulti(String key, Collection<String> values) {
            if (key == null) return;
            if (values == null || values.isEmpty()) {
                multis.remove(key);
                return;
            }
            multis.put(key, new LinkedHashSet<>(values));
        }

        public void setText(String key, String value) {
            if (key == null) return;
            if (value == null) texts.remove(key);
            else texts.put(key, value);
        }

        public void setBoolean(String key, boolean value) {
            if (key != null) booleans.put(key, value);
        }
    }

    private ElicitationForm() {
    }

    public static Form parse(JSONObject schema) {
        List<Field> fields = new ArrayList<>();
        if (schema == null) return new Form(fields);
        JSONObject properties = schema.optJSONObject("properties");
        if (properties == null) return new Form(fields);
        Set<String> required = new HashSet<>();
        JSONArray requiredArray = schema.optJSONArray("required");
        if (requiredArray != null) {
            for (int i = 0; i < requiredArray.length(); i++) {
                String key = requiredArray.optString(i, "");
                if (!key.isEmpty()) required.add(key);
            }
        }
        Set<String> consumed = new HashSet<>();
        List<String> keys = new ArrayList<>();
        Iterator<String> iterator = properties.keys();
        while (iterator.hasNext()) keys.add(iterator.next());
        Collections.sort(keys);
        for (String key : keys) {
            if (consumed.contains(key)) continue;
            if (key.endsWith("_custom")) {
                String base = key.substring(0, key.length() - "_custom".length());
                if (properties.has(base)) continue;
            }
            JSONObject prop = properties.optJSONObject(key);
            if (prop == null) continue;
            String customKey = key + "_custom";
            JSONObject customProp = properties.optJSONObject(customKey);
            boolean custom = customProp != null;
            if (custom) consumed.add(customKey);

            String rawType = prop.optString("type", "");
            String title = nonEmpty(prop.optString("title", ""), key);
            String description = prop.optString("description", "");
            boolean isRequired = required.contains(key);
            boolean integer = "integer".equals(rawType);

            String type;
            List<Option> options;
            if ("array".equals(rawType)) {
                type = TYPE_MULTISELECT;
                options = parseOptions(prop.optJSONObject("items"));
            } else if ("boolean".equals(rawType)) {
                type = TYPE_BOOLEAN;
                options = new ArrayList<>();
            } else if ("number".equals(rawType) || "integer".equals(rawType)) {
                type = TYPE_NUMBER;
                options = new ArrayList<>();
            } else {
                options = parseOptions(prop);
                type = options.isEmpty() ? TYPE_TEXT : TYPE_SELECT;
            }

            boolean hasDefault = prop.has("default") && !prop.isNull("default");
            Object defaultValue = null;
            if (hasDefault) {
                Object rawDefault = prop.opt("default");
                if (type.equals(TYPE_MULTISELECT) && rawDefault instanceof JSONArray) {
                    List<String> list = new ArrayList<>();
                    JSONArray arr = (JSONArray) rawDefault;
                    for (int i = 0; i < arr.length(); i++) {
                        String v = arr.optString(i, "");
                        if (!v.isEmpty()) list.add(v);
                    }
                    defaultValue = list;
                } else if (rawDefault != null && rawDefault != JSONObject.NULL) {
                    defaultValue = rawDefault;
                } else {
                    hasDefault = false;
                }
            }

            String customTitle = custom
                    ? nonEmpty(customProp.optString("title", ""), title + " (other)")
                    : "";
            String customDescription = custom
                    ? customProp.optString("description", "Type your own answer")
                    : "";
            fields.add(new Field(key, type, title, description, isRequired,
                    options, custom, custom ? customKey : null,
                    customTitle, customDescription, hasDefault, defaultValue, integer));
        }
        return new Form(fields);
    }

    /** Returns a user-facing validation message, or null when valid. */
    public static String validationError(Form form, Answer answer) {
        if (form == null) return null;
        try {
            buildContent(form, answer);
            return null;
        } catch (IllegalArgumentException e) {
            return e.getMessage();
        }
    }

    public static JSONObject toContent(Form form, Answer answer) {
        if (form == null) return new JSONObject();
        try {
            return buildContent(form, answer);
        } catch (IllegalArgumentException e) {
            return new JSONObject();
        }
    }

    private static JSONObject buildContent(Form form, Answer answer) {
        JSONObject content = new JSONObject();
        for (Field field : form.fields()) {
            String custom = answer == null ? null : answer.customs.get(field.key);
            String customTrimmed = custom == null ? "" : custom.trim();
            try {
                if (TYPE_SELECT.equals(field.type)) {
                    String value = customTrimmed.isEmpty()
                            ? (answer == null ? null : answer.selections.get(field.key))
                            : customTrimmed;
                    if (value == null || value.isEmpty()) {
                        if (field.hasDefault && field.defaultValue != null) {
                            value = String.valueOf(field.defaultValue);
                        } else if (field.required) {
                            throw new IllegalArgumentException(
                                    "Answer required: " + field.title);
                        } else {
                            continue;
                        }
                    }
                    content.put(field.key, value);
                } else if (TYPE_MULTISELECT.equals(field.type)) {
                    Set<String> values = new LinkedHashSet<>();
                    if (answer != null) {
                        Set<String> selected = answer.multis.get(field.key);
                        if (selected != null) values.addAll(selected);
                    }
                    if (!customTrimmed.isEmpty()) values.add(customTrimmed);
                    if (values.isEmpty() && field.hasDefault
                            && field.defaultValue instanceof List) {
                        for (Object v : (List<?>) field.defaultValue) {
                            if (v != null) values.add(String.valueOf(v));
                        }
                    }
                    if (values.isEmpty()) {
                        if (field.required) {
                            throw new IllegalArgumentException(
                                    "Answer required: " + field.title);
                        }
                        continue;
                    }
                    JSONArray arr = new JSONArray();
                    for (String v : values) arr.put(v);
                    content.put(field.key, arr);
                } else if (TYPE_TEXT.equals(field.type)) {
                    String value = answer == null ? null : answer.texts.get(field.key);
                    value = value == null ? "" : value.trim();
                    if (value.isEmpty()) {
                        if (field.hasDefault && field.defaultValue != null) {
                            value = String.valueOf(field.defaultValue);
                        } else if (field.required) {
                            throw new IllegalArgumentException(
                                    "Answer required: " + field.title);
                        } else {
                            continue;
                        }
                    }
                    content.put(field.key, value);
                } else if (TYPE_NUMBER.equals(field.type)) {
                    String value = answer == null ? null : answer.texts.get(field.key);
                    value = value == null ? "" : value.trim();
                    if (value.isEmpty()) {
                        if (field.hasDefault && field.defaultValue != null) {
                            value = String.valueOf(field.defaultValue);
                        } else if (field.required) {
                            throw new IllegalArgumentException(
                                    "Answer required: " + field.title);
                        } else {
                            continue;
                        }
                    }
                    try {
                        if (field.integer) {
                            content.put(field.key, Long.parseLong(value));
                        } else {
                            double parsed = Double.parseDouble(value);
                            if (Double.isNaN(parsed) || Double.isInfinite(parsed)) {
                                throw new NumberFormatException("non-finite");
                            }
                            content.put(field.key, parsed);
                        }
                    } catch (NumberFormatException e) {
                        throw new IllegalArgumentException(
                                "Enter a number: " + field.title);
                    }
                } else if (TYPE_BOOLEAN.equals(field.type)) {
                    Boolean value = answer == null ? null : answer.booleans.get(field.key);
                    if (value == null && field.hasDefault
                            && field.defaultValue instanceof Boolean) {
                        value = (Boolean) field.defaultValue;
                    }
                    if (value == null) {
                        if (field.required) {
                            throw new IllegalArgumentException(
                                    "Answer required: " + field.title);
                        }
                        continue;
                    }
                    content.put(field.key, value.booleanValue());
                }
            } catch (org.json.JSONException e) {
                // Key/value shapes are primitive; ignore malformed puts.
            }
        }
        return content;
    }

    private static List<Option> parseOptions(JSONObject source) {
        List<Option> out = new ArrayList<>();
        if (source == null) return out;
        JSONArray choices = source.optJSONArray("oneOf");
        if (choices == null) choices = source.optJSONArray("anyOf");
        if (choices != null) {
            for (int i = 0; i < choices.length(); i++) {
                JSONObject choice = choices.optJSONObject(i);
                if (choice == null) continue;
                String value = choice.has("const")
                        ? String.valueOf(choice.opt("const"))
                        : choice.optString("value", "");
                if (value == null || value.isEmpty()) continue;
                String title = nonEmpty(choice.optString("title", ""), value);
                String description = choice.optString("description", "");
                out.add(new Option(value, title, description));
            }
            return out;
        }
        JSONArray values = source.optJSONArray("enum");
        if (values != null) {
            JSONArray names = source.optJSONArray("enumNames");
            for (int i = 0; i < values.length(); i++) {
                String value = values.optString(i, "");
                if (value == null || value.isEmpty()) continue;
                String title = names != null && i < names.length()
                        ? nonEmpty(names.optString(i, ""), value) : value;
                out.add(new Option(value, title, ""));
            }
        }
        return out;
    }

    private static String nonEmpty(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }
}
