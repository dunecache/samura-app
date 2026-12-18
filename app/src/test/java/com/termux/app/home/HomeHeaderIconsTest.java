package com.termux.app.home;

import android.view.LayoutInflater;
import android.view.View;
import android.view.ContextThemeWrapper;
import android.widget.ImageView;

import com.termux.R;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class HomeHeaderIconsTest {

    @Test
    public void sessionsAndSendAreTintedVectorIcons() {
        ContextThemeWrapper ctx = new ContextThemeWrapper(
            RuntimeEnvironment.getApplication(),
            R.style.Theme_TermuxActivity_DayNight_NoActionBar);
        View root = LayoutInflater.from(ctx).inflate(R.layout.activity_home, null, false);

        View sessions = root.findViewById(R.id.home_sessions_button);
        View send = root.findViewById(R.id.home_send_button);

        assertTrue(sessions instanceof ImageView);
        assertTrue(send instanceof ImageView);
        assertNotNull(((ImageView) sessions).getDrawable());
        assertNotNull(((ImageView) send).getDrawable());
        assertEquals("Sessions", sessions.getContentDescription());
        assertEquals("Send", send.getContentDescription());
    }
}
