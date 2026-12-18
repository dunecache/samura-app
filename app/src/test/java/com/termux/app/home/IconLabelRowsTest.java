package com.termux.app.home;

import android.view.ContextThemeWrapper;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.TextView;

import androidx.core.widget.TextViewCompat;

import com.termux.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;

@RunWith(RobolectricTestRunner.class)
public class IconLabelRowsTest {

    @Test
    public void jumpPillShowsWordLabelWithLeadingArrowIcon() {
        ContextThemeWrapper ctx = new ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        View root = LayoutInflater.from(ctx).inflate(R.layout.activity_home, null, false);
        TextView pill = root.findViewById(R.id.home_jump_latest);

        assertEquals("Latest", pill.getText().toString());
        assertNotNull(TextViewCompat.getCompoundDrawablesRelative(pill)[0]);
    }
}
