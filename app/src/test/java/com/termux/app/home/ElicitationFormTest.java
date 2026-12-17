package com.termux.app.home;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.Arrays;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class ElicitationFormTest {

    private static JSONObject option(String value, String title, String description)
            throws Exception {
        JSONObject option = new JSONObject();
        option.put("const", value);
        option.put("title", title);
        if (description != null) option.put("description", description);
        return option;
    }

    private static JSONObject schema(boolean required, boolean defaults) throws Exception {
        JSONObject schema = new JSONObject();
        schema.put("type", "object");
        JSONObject properties = new JSONObject();

        JSONObject color = new JSONObject();
        color.put("type", "string");
        color.put("title", "Color");
        color.put("description", "Which color?");
        JSONArray colorOptions = new JSONArray();
        colorOptions.put(option("Red", "Red", "The color red"));
        colorOptions.put(option("Blue", "Blue", null));
        color.put("oneOf", colorOptions);
        if (defaults) color.put("default", "Blue");
        properties.put("q0", color);
        JSONObject colorCustom = new JSONObject();
        colorCustom.put("type", "string");
        colorCustom.put("title", "Color (other)");
        colorCustom.put("description", "Type your own answer");
        properties.put("q0_custom", colorCustom);

        JSONObject toppings = new JSONObject();
        toppings.put("type", "array");
        toppings.put("title", "Toppings");
        JSONObject items = new JSONObject();
        items.put("type", "string");
        JSONArray toppingOptions = new JSONArray();
        toppingOptions.put(option("Cheese", "Cheese", null));
        toppingOptions.put(option("Olives", "Olives", null));
        items.put("anyOf", toppingOptions);
        toppings.put("items", items);
        if (defaults) toppings.put("default", new JSONArray(Arrays.asList("Cheese")));
        properties.put("q1", toppings);
        JSONObject toppingsCustom = new JSONObject();
        toppingsCustom.put("type", "string");
        toppingsCustom.put("title", "Toppings (other)");
        properties.put("q1_custom", toppingsCustom);

        JSONObject name = new JSONObject();
        name.put("type", "string");
        name.put("title", "Name");
        if (defaults) name.put("default", "Default name");
        properties.put("q2", name);

        JSONObject count = new JSONObject();
        count.put("type", "integer");
        count.put("title", "Count");
        if (defaults) count.put("default", 7);
        properties.put("q3", count);

        JSONObject ratio = new JSONObject();
        ratio.put("type", "number");
        ratio.put("title", "Ratio");
        properties.put("q4", ratio);

        JSONObject confirm = new JSONObject();
        confirm.put("type", "boolean");
        confirm.put("title", "Confirm");
        if (defaults) confirm.put("default", true);
        properties.put("q5", confirm);

        schema.put("properties", properties);
        if (required) {
            JSONArray requiredKeys = new JSONArray();
            requiredKeys.put("q2");
            schema.put("required", requiredKeys);
        }
        return schema;
    }

    @Test public void parseFieldsAndOptions() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(schema(true, false));
        assertEquals(6, form.fields().size());
        assertNull(form.field("q0_custom"));
        assertNull(form.field("q1_custom"));

        ElicitationForm.Field color = form.field("q0");
        assertNotNull(color);
        assertEquals(ElicitationForm.TYPE_SELECT, color.type);
        assertEquals("Color", color.title);
        assertEquals("Which color?", color.description);
        assertFalse(color.required);
        assertEquals(2, color.options.size());
        assertEquals("Red", color.options.get(0).value);
        assertEquals("Red", color.options.get(0).title);
        assertEquals("The color red", color.options.get(0).description);
        assertEquals("Blue", color.options.get(1).value);
        assertTrue(color.custom);
        assertEquals("q0_custom", color.customKey);
        assertEquals("Color (other)", color.customTitle);

        ElicitationForm.Field toppings = form.field("q1");
        assertNotNull(toppings);
        assertEquals(ElicitationForm.TYPE_MULTISELECT, toppings.type);
        assertEquals(2, toppings.options.size());
        assertEquals("Cheese", toppings.options.get(0).value);

        ElicitationForm.Field name = form.field("q2");
        assertEquals(ElicitationForm.TYPE_TEXT, name.type);
        assertTrue(name.required);

        ElicitationForm.Field count = form.field("q3");
        assertEquals(ElicitationForm.TYPE_NUMBER, count.type);
        assertTrue(count.integer);

        ElicitationForm.Field ratio = form.field("q4");
        assertEquals(ElicitationForm.TYPE_NUMBER, ratio.type);
        assertFalse(ratio.integer);

        ElicitationForm.Field confirm = form.field("q5");
        assertEquals(ElicitationForm.TYPE_BOOLEAN, confirm.type);
    }

    @Test public void selectMapsOptionOrCustomToBaseKey() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(schema(true, false));

        ElicitationForm.Answer option = new ElicitationForm.Answer();
        option.setText("q2", "Sam");
        option.setSelection("q0", "Red");
        JSONObject content = ElicitationForm.toContent(form, option);
        assertEquals("Red", content.getString("q0"));
        assertFalse(content.has("q0_custom"));
        assertNull(ElicitationForm.validationError(form, option));

        ElicitationForm.Answer custom = new ElicitationForm.Answer();
        custom.setText("q2", "Sam");
        custom.setSelection("q0", "Red");
        custom.setCustom("q0", "Green");
        JSONObject customContent = ElicitationForm.toContent(form, custom);
        assertEquals("Green", customContent.getString("q0"));
        assertFalse(customContent.has("q0_custom"));
    }

    @Test public void multiselectAppendsCustomValue() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(schema(true, false));
        ElicitationForm.Answer answer = new ElicitationForm.Answer();
        answer.setText("q2", "Sam");
        answer.setMulti("q1", Arrays.asList("Cheese", "Olives"));
        answer.setCustom("q1", "Basil");
        JSONObject content = ElicitationForm.toContent(form, answer);
        JSONArray toppings = content.getJSONArray("q1");
        assertEquals(3, toppings.length());
        assertEquals("Cheese", toppings.getString(0));
        assertEquals("Olives", toppings.getString(1));
        assertEquals("Basil", toppings.getString(2));
        assertFalse(content.has("q1_custom"));
    }

    @Test public void validationErrorNamesRequiredField() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(schema(true, false));
        assertEquals("Answer required: Name",
                ElicitationForm.validationError(form, new ElicitationForm.Answer()));
        ElicitationForm.Answer answer = new ElicitationForm.Answer();
        answer.setText("q2", "Sam");
        assertNull(ElicitationForm.validationError(form, answer));
    }

    @Test public void defaultsUsedWhenUnanswered() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(schema(false, true));
        JSONObject content = ElicitationForm.toContent(form,
                new ElicitationForm.Answer());
        assertEquals("Blue", content.getString("q0"));
        assertEquals(1, content.getJSONArray("q1").length());
        assertEquals("Cheese", content.getJSONArray("q1").getString(0));
        assertEquals("Default name", content.getString("q2"));
        assertEquals(7L, content.getLong("q3"));
        assertTrue(content.getBoolean("q5"));
        assertFalse(content.has("q4"));
    }

    @Test public void numberValidationAndCoercion() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(schema(true, false));
        ElicitationForm.Answer badInteger = new ElicitationForm.Answer();
        badInteger.setText("q2", "Sam");
        badInteger.setText("q3", "1.5");
        assertEquals("Enter a number: Count",
                ElicitationForm.validationError(form, badInteger));

        ElicitationForm.Answer badDecimal = new ElicitationForm.Answer();
        badDecimal.setText("q2", "Sam");
        badDecimal.setText("q4", "abc");
        assertEquals("Enter a number: Ratio",
                ElicitationForm.validationError(form, badDecimal));

        ElicitationForm.Answer valid = new ElicitationForm.Answer();
        valid.setText("q2", "Sam");
        valid.setText("q3", "3");
        valid.setText("q4", "1.5");
        JSONObject content = ElicitationForm.toContent(form, valid);
        assertEquals(3L, content.getLong("q3"));
        assertEquals(1.5, content.getDouble("q4"), 0.0001);
    }

    @Test public void booleanExplicitSelection() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(schema(false, false));
        ElicitationForm.Answer answer = new ElicitationForm.Answer();
        answer.setBoolean("q5", true);
        JSONObject content = ElicitationForm.toContent(form, answer);
        assertTrue(content.getBoolean("q5"));
        ElicitationForm.Answer off = new ElicitationForm.Answer();
        off.setBoolean("q5", false);
        assertFalse(ElicitationForm.toContent(form, off).getBoolean("q5"));
    }

    @Test public void emptySchemaYieldsEmptyContent() throws Exception {
        ElicitationForm.Form form = ElicitationForm.parse(new JSONObject());
        assertTrue(form.isEmpty());
        assertTrue(ElicitationForm.toContent(form, new ElicitationForm.Answer()).length() == 0);
        assertNull(ElicitationForm.validationError(form, new ElicitationForm.Answer()));
    }
}
