package com.termux.app.backend;

import android.database.sqlite.SQLiteDatabase;

import org.json.JSONObject;

import java.io.File;
import java.util.UUID;

/**
 * Writes an API-key connection into the OpenCode credential table
 * ({@code $HOME/.local/share/opencode/opencode.db}), the same shape
 * {@code opencode auth login} stores: deactivates existing rows for
 * the integration and inserts one active {@code {"type":"key","key":…}}
 * credential. Deliberately never creates the database: the table is
 * owned by OpenCode and only exists after its first initialization.
 */
public final class ProviderCredentials {

    public static final String DB_RELATIVE_PATH =
        ".local/share/opencode/opencode.db";

    public static File databaseFile(File homeDir) {
        return new File(homeDir, DB_RELATIVE_PATH);
    }

    public static boolean save(File homeDir, String integrationId,
                               String label, String key) {
        if (homeDir == null) return false;
        String integration = integrationId == null ? "" : integrationId.trim();
        String secret = key == null ? "" : key.trim();
        if (integration.isEmpty() || secret.isEmpty()) return false;
        String displayLabel = label == null || label.trim().isEmpty()
            ? integration : label.trim();
        File dbFile = databaseFile(homeDir);
        if (!dbFile.isFile()) return false;
        SQLiteDatabase db = null;
        try {
            db = SQLiteDatabase.openDatabase(dbFile.getPath(), null,
                SQLiteDatabase.OPEN_READWRITE);
            try {
                db.execSQL("PRAGMA busy_timeout = 5000");
            } catch (RuntimeException ignored) {
            }
            db.beginTransaction();
            try {
                long now = System.currentTimeMillis();
                db.execSQL(
                    "UPDATE credential SET active = ?, time_updated = ? "
                        + "WHERE integration_id = ?",
                    new Object[] { Integer.valueOf(0), Long.valueOf(now), integration });
                String credId = "cred_" + UUID.randomUUID().toString()
                    .replace("-", "");
                JSONObject value = new JSONObject();
                value.put("type", "key");
                value.put("key", secret);
                db.execSQL(
                    "INSERT INTO credential (id, integration_id, label, value, "
                        + "connector_id, method_id, active, time_created, "
                        + "time_updated) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    new Object[] {
                        credId, integration, displayLabel, value.toString(),
                        null, null, Integer.valueOf(1),
                        Long.valueOf(now), Long.valueOf(now)
                    });
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            return true;
        } catch (Exception e) {
            return false;
        } finally {
            if (db != null) {
                try {
                    db.close();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private ProviderCredentials() {
    }
}
