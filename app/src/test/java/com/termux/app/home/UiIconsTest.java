package com.termux.app.home;

import android.content.Context;
import android.graphics.drawable.Drawable;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.core.content.ContextCompat;
import androidx.core.widget.TextViewCompat;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class UiIconsTest {

    private Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private int dp(int value) {
        return Math.round(value * ctx().getResources().getDisplayMetrics().density);
    }

    @Test
    public void allIconsParseAsDrawables() {
        int[] ids = {
            R.drawable.ic_sessions, R.drawable.ic_send, R.drawable.ic_stop,
            R.drawable.ic_pin, R.drawable.ic_pin_filled, R.drawable.ic_chevron,
            R.drawable.ic_arrow_down, R.drawable.ic_dot, R.drawable.ic_plus
        };
        for (int id : ids) {
            Drawable d = ContextCompat.getDrawable(ctx(), id);
            assertNotNull("drawable " + id + " is null", d);
        }
    }

    @Test
    public void makeCreatesTinted24dpIcon() {
        ImageView icon = UiIcons.make(ctx(), R.drawable.ic_send,
            ContextCompat.getColor(ctx(), R.color.samura_mute));
        ViewGroup.LayoutParams lp = icon.getLayoutParams();
        assertEquals(dp(24), lp.width);
        assertEquals(dp(24), lp.height);
        assertTrue(icon.getColorFilter() != null
            || icon.getImageTintList() != null);
    }

    @Test
    public void setExpandedRotatesChevron() {
        ImageView chevron = UiIcons.make(ctx(), R.drawable.ic_chevron,
            ContextCompat.getColor(ctx(), R.color.samura_mute));
        UiIcons.setExpanded(chevron, false);
        assertEquals(0f, chevron.getRotation(), 0f);
        UiIcons.setExpanded(chevron, true);
        assertEquals(90f, chevron.getRotation(), 0f);
        UiIcons.setExpanded(chevron, false);
        assertEquals(0f, chevron.getRotation(), 0f);
    }

    @Test
    public void attachLeadingUsesStartDrawableAndPadding() {
        TextView row = new TextView(ctx());
        row.setText("Add provider");
        UiIcons.attachLeading(row, R.drawable.ic_plus,
            ContextCompat.getColor(ctx(), R.color.samura_mute), 10);
        assertNotNull(TextViewCompat.getCompoundDrawablesRelative(row)[0]);
        assertEquals(dp(10), row.getCompoundDrawablePadding());
        assertEquals(TextView.TEXT_DIRECTION_LTR, row.getTextDirection());
        assertNotSame(null, row.getText().toString());
    }
}