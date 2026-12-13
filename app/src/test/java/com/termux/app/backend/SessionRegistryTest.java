package com.termux.app.backend;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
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
    public void corruptStoreLoadsEmpty() {
        MemStore store = new MemStore();
        store.put("sessions.v1", "{not json!!!");
        SessionRegistry reg = new SessionRegistry(store);
        reg.load();
        assertTrue(reg.list().isEmpty());
        assertNull(reg.getActiveId());
    }
}
