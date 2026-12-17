package com.termux.app.backend;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;

import java.io.File;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class ProviderCredentialsTest {

    private File home;

    @Before
    public void setUp() {
        home = new File(RuntimeEnvironment.getApplication().getCacheDir(),
            "provcred-" + System.nanoTime());
        assertTrue(home.mkdirs());
    }

    @After
    public void tearDown() {
        deleteTree(home);
    }

    private static void deleteTree(File file) {
        if (file == null) return;
        File[] kids = file.listFiles();
        if (kids != null) {
            for (File kid : kids) deleteTree(kid);
        }
        file.delete();
    }

    private void createCredentialTable() {
        File dbFile = ProviderCredentials.databaseFile(home);
        assertTrue(dbFile.getParentFile().mkdirs() || dbFile.getParentFile().isDirectory());
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(dbFile, null);
        try {
            db.execSQL("CREATE TABLE credential ("
                + "id text PRIMARY KEY, integration_id text, label text NOT NULL, "
                + "value text NOT NULL, connector_id text, method_id text, "
                + "active integer, time_created integer NOT NULL, "
                + "time_updated integer NOT NULL)");
        } finally {
            db.close();
        }
    }

    @Test
    public void saveInsertsActiveKeyAndDeactivatesPrevious() throws Exception {
        createCredentialTable();
        assertTrue(ProviderCredentials.save(home, "anthropic", "Anthropic", "sk-one"));
        assertTrue(ProviderCredentials.save(home, "anthropic", "Anthropic", "sk-two"));
        assertTrue(ProviderCredentials.save(home, "openai", "OpenAI", "sk-openai"));

        SQLiteDatabase db = SQLiteDatabase.openDatabase(
            ProviderCredentials.databaseFile(home).getPath(), null,
            SQLiteDatabase.OPEN_READONLY);
        Cursor c = null;
        try {
            c = db.rawQuery("SELECT integration_id, label, value, connector_id, "
                + "method_id, active FROM credential ORDER BY time_created, id", null);
            int anthropicActive = 0;
            int anthropicInactive = 0;
            String activeKey = null;
            while (c.moveToNext()) {
                assertTrue(c.isNull(3));
                assertTrue(c.isNull(4));
                String integration = c.getString(0);
                if ("anthropic".equals(integration)) {
                    if (c.getInt(5) == 1) {
                        anthropicActive++;
                        activeKey = c.getString(2);
                        assertEquals("Anthropic", c.getString(1));
                    } else {
                        anthropicInactive++;
                    }
                } else {
                    assertEquals("openai", integration);
                    assertEquals(1, c.getInt(5));
                }
            }
            assertEquals(1, anthropicActive);
            assertEquals(1, anthropicInactive);
            assertNotNull(activeKey);
            JSONObject value = new JSONObject(activeKey);
            assertEquals("key", value.getString("type"));
            assertEquals("sk-two", value.getString("key"));
        } finally {
            if (c != null) c.close();
            db.close();
        }
    }

    @Test
    public void missingDatabaseIsNeverCreated() {
        File dbFile = ProviderCredentials.databaseFile(home);
        assertFalse(ProviderCredentials.save(home, "anthropic", "Anthropic", "sk-key"));
        assertFalse("connect must not create opencode.db from scratch", dbFile.exists());
    }

    @Test
    public void blankInputsAreRejected() {
        createCredentialTable();
        assertFalse(ProviderCredentials.save(home, "", "Anthropic", "sk-key"));
        assertFalse(ProviderCredentials.save(home, "anthropic", "Anthropic", "   "));
        assertFalse(ProviderCredentials.save(null, "anthropic", "Anthropic", "sk-key"));
    }
}
