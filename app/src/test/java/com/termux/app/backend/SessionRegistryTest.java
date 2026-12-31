package com.termux.app.backend;

import org.junit.Ignore;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class SessionRegistryTest {

    static final class MemStore implements SessionRegistry.StringStore {
        final Map<String, String> map = new HashMap<>();
        @Override public String get(String key) { return map.get(key); }
        @Override public void put(String key, String value) { map.put(key, value); }
    }

    @Test
    public void roundTripThroughStore() {
        MemStore store = new MemStore();
        SessionRegistry reg = new SessionRegistry(store);
        reg.load();
        reg.put(new SessionRegistry.SessionInfo("ses_1", "/home/proj-a", "A"));
        reg.put(new SessionRegistry.SessionInfo("ses_2", "/home/proj-b", null));
        reg.setActive("ses_2");
        reg.save();

        SessionRegistry reg2 = new SessionRegistry(store);
        reg2.load();
        List<SessionRegistry.SessionInfo> list = reg2.list();
        assertEquals(2, list.size());
        assertEquals("ses_1", list.get(0).sessionId);
        assertEquals("/home/proj-b", list.get(1).cwd);
        assertEquals("ses_2", reg2.getActiveId());
        // upsert by sessionId replaces, does not duplicate
        reg2.put(new SessionRegistry.SessionInfo("ses_1", "/home/proj-a2", "A2"));
        assertEquals(2, reg2.list().size());
        assertEquals("/home/proj-a2", reg2.list().get(0).cwd);
    }

    @Test
    @Ignore("CI bisect probe B")
    public void additionalDirectoriesRoundTripAndReplace() {
        MemStore store = new MemStore();
        SessionRegistry reg = new SessionRegistry(store);
        reg.load();
        reg.put(new SessionRegistry.SessionInfo("ses_1", "/home/a", "A",
                Arrays.asList("/data/one", "/data/two", "/data/one")));
        reg.put(new SessionRegistry.SessionInfo("ses_2", "/home/b", null));
        reg.save();

        SessionRegistry reg2 = new SessionRegistry(store);
        reg2.load();
        // Duplicates collapsed at construction; order preserved.
        assertEquals(Arrays.asList("/data/one", "/data/two"),
                reg2.getAdditionalDirectories("ses_1"));
        assertTrue(reg2.getAdditionalDirectories("ses_2").isEmpty());
        assertTrue(reg2.getAdditionalDirectories("ses_unknown").isEmpty());

        // Unknown sessions cannot be resurrected by a grant write.
        reg2.setAdditionalDirectories("ses_unknown",
                Arrays.asList("/data/x"));
        assertNull(reg2.get("ses_unknown"));

        // Wholesale replace (incl. full removal) survives the store.
        reg2.setAdditionalDirectories("ses_1", Arrays.asList("/data/three"));
        reg2.save();
        SessionRegistry reg3 = new SessionRegistry(store);
        reg3.load();
        assertEquals(Arrays.asList("/data/three"),
                reg3.getAdditionalDirectories("ses_1"));
        reg3.setAdditionalDirectories("ses_1", null);
        assertTrue(reg3.getAdditionalDirectories("ses_1").isEmpty());
    }

    @Test
    public void upsertMergesWithoutClobberingKnownValues() {
        SessionRegistry reg = new SessionRegistry(new MemStore());
        reg.put(new SessionRegistry.SessionInfo("ses_1", "/home/a", "A"));
        // Null title / empty cwd from a list entry keep known values.
        reg.upsert("ses_1", "/home/b", null);
        assertEquals("/home/b", reg.get("ses_1").cwd);
        assertEquals("A", reg.get("ses_1").title);
        reg.upsert("ses_1", "", "B");
        assertEquals("/home/b", reg.get("ses_1").cwd);
        assertEquals("B", reg.get("ses_1").title);
        // An empty title never clobbers a known title either.
        reg.upsert("ses_1", "/home/b", "");
        assertEquals("B", reg.get("ses_1").title);
        // Unknown id is created (agent-only sessions join the registry).
        reg.upsert("ses_2", "/home/c", "C");
        assertEquals(2, reg.list().size());
        assertEquals("C", reg.get("ses_2").title);
        // Empty/null ids are ignored.
        reg.upsert("", "/home/x", "X");
        reg.upsert(null, "/home/x", "X");
        assertEquals(2, reg.list().size());
    }

    @Test
    public void renameTitleOnlyUpdatesKnownSessions() {
        SessionRegistry reg = new SessionRegistry(new MemStore());
        reg.put(new SessionRegistry.SessionInfo("ses_1", "/home/a", null));
        reg.renameTitle("ses_1", "Renamed");
        assertEquals("Renamed", reg.get("ses_1").title);
        reg.renameTitle("ses_unknown", "Nope");
        assertEquals(1, reg.list().size());
        reg.renameTitle("ses_1", null);
        assertEquals("Renamed", reg.get("ses_1").title);
    }

    @Test
    public void removeClearsActiveAndReportsPresence() {
        SessionRegistry reg = new SessionRegistry(new MemStore());
        reg.put(new SessionRegistry.SessionInfo("ses_1", "/home/a", "A"));
        reg.put(new SessionRegistry.SessionInfo("ses_2", "/home/b", "B"));
        reg.setActive("ses_1");
        // Removing a non-active session keeps the active id.
        assertTrue(reg.remove("ses_2"));
        assertEquals("ses_1", reg.getActiveId());
        // Removing the active session clears it (no ghost on restart).
        assertTrue(reg.remove("ses_1"));
        assertNull(reg.get("ses_1"));
        assertNull(reg.getActiveId());
        assertFalse(reg.remove("ses_1"));
        assertFalse(reg.remove(null));
    }

    @Test
    public void rememberedModelRoundTripsAndClears() {
        MemStore store = new MemStore();
        SessionRegistry reg = new SessionRegistry(store);
        reg.load();
        assertNull(reg.getRememberedModelId());
        reg.setRememberedModelId("google/gemini-2.5-flash-lite");
        assertEquals("google/gemini-2.5-flash-lite", reg.getRememberedModelId());
        reg.save();

        SessionRegistry reg2 = new SessionRegistry(store);
        reg2.load();
        assertEquals("google/gemini-2.5-flash-lite", reg2.getRememberedModelId());
        reg2.setRememberedModelId(null);
        assertNull(reg2.getRememberedModelId());
        reg2.save();
        SessionRegistry reg3 = new SessionRegistry(store);
        reg3.load();
        assertNull(reg3.getRememberedModelId());
        reg3.setRememberedModelId("google/gemini-3.5-flash-lite");
        reg3.setRememberedModelId("");
        assertNull(reg3.getRememberedModelId());
    }

    @Test
    public void corruptStoreLoadsEmpty() {
        MemStore store = new MemStore();
        store.put("sessions.v1", "{not json!!!");
        SessionRegistry reg = new SessionRegistry(store);
        reg.load();
        assertTrue(reg.list().isEmpty());
        assertNull(reg.getActiveId());
    }

    @Test public void activeProjectPersistsRoundTrip() {
        MemStore store = new MemStore();
        SessionRegistry first = new SessionRegistry(store);
        first.setActiveProjectPath("/data/home/projects/api");
        first.save();
        SessionRegistry second = new SessionRegistry(store);
        second.load();
        assertEquals("/data/home/projects/api", second.getActiveProjectPath());
    }

    @Test public void activeProjectClearOnNullAndEmpty() {
        SessionRegistry registry = new SessionRegistry(new MemStore());
        registry.setActiveProjectPath("/tmp/p");
        registry.setActiveProjectPath(null);
        assertNull(registry.getActiveProjectPath());
        registry.setActiveProjectPath("/tmp/p");
        registry.setActiveProjectPath("");
        assertNull(registry.getActiveProjectPath());
    }

    @Test public void activeProjectClearedOnCorruptLoad() {
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.setActiveProjectPath("/tmp/p");
        registry.save();
        store.map.put("sessions.v1", "{not-json");
        SessionRegistry reloaded = new SessionRegistry(store);
        reloaded.load();
        assertNull(reloaded.getActiveProjectPath());
    }

    @Test public void recentModelsRoundTripDedupesToFrontAndCaps() {
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.recordRecentModel("google/a");
        registry.recordRecentModel("opencode/b");
        registry.recordRecentModel("google/a");
        registry.save();

        assertEquals(Arrays.asList("google/a", "opencode/b"),
                registry.getRecentModelIds());

        SessionRegistry reloaded = new SessionRegistry(store);
        reloaded.load();
        assertEquals(registry.getRecentModelIds(), reloaded.getRecentModelIds());

        for (int i = 0; i < 12; i++) registry.recordRecentModel("m" + i);
        assertEquals(8, registry.getRecentModelIds().size());
        assertEquals("m11", registry.getRecentModelIds().get(0));
        assertEquals("m4", registry.getRecentModelIds().get(7));
    }

    @Test public void recentModelsClearedOnCorruptLoadAndNullIsNoOp() {
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.recordRecentModel("google/a");
        registry.save();
        store.map.put("sessions.v1", "{not-json");
        SessionRegistry reloaded = new SessionRegistry(store);
        reloaded.load();
        assertTrue(reloaded.getRecentModelIds().isEmpty());

        registry.recordRecentModel(null);
        registry.recordRecentModel("");
        assertEquals(1, registry.getRecentModelIds().size());
    }

    @Test public void pinnedModelsRoundTripAndToggle() {
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.setModelPinned("opencode/b", true);
        registry.setModelPinned("google/a", true);
        registry.setModelPinned("opencode/b", false);
        registry.setModelPinned("google/c", true);
        registry.save();
        assertEquals(Arrays.asList("google/a", "google/c"),
                registry.getPinnedModelIds());

        SessionRegistry reloaded = new SessionRegistry(store);
        reloaded.load();
        assertEquals(Arrays.asList("google/a", "google/c"),
                reloaded.getPinnedModelIds());

        // Re-pinning keeps position; null/empty is a no-op.
        reloaded.setModelPinned("google/a", true);
        assertEquals(Arrays.asList("google/a", "google/c"),
                reloaded.getPinnedModelIds());
        reloaded.setModelPinned(null, true);
        reloaded.setModelPinned("", false);
        assertEquals(2, reloaded.getPinnedModelIds().size());
    }

    @Test public void pinnedModelsClearedOnCorruptLoad() {
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.setModelPinned("google/a", true);
        registry.save();
        store.map.put("sessions.v1", "{not-json");
        SessionRegistry reloaded = new SessionRegistry(store);
        reloaded.load();
        assertTrue(reloaded.getPinnedModelIds().isEmpty());
    }
}
