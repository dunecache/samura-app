package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class ProviderCatalogTest {

    @Test
    public void catalogHasUniqueIdsAndNames() {
        List<ProviderCatalog.Entry> all = ProviderCatalog.all();
        assertTrue(all.size() >= 20);
        Set<String> ids = new HashSet<>();
        for (ProviderCatalog.Entry entry : all) {
            assertFalse(entry.id.isEmpty());
            assertFalse(entry.name.isEmpty());
            assertTrue("duplicate id " + entry.id, ids.add(entry.id));
        }
        assertEquals("Anthropic", ProviderCatalog.findById("anthropic").name);
        assertNull(ProviderCatalog.findById("nope"));
        assertNull(ProviderCatalog.findById(null));
    }

    @Test
    public void searchMatchesNameAndIdCaseInsensitively() {
        List<ProviderCatalog.Entry> all = ProviderCatalog.search("");
        assertEquals(ProviderCatalog.all().size(), all.size());
        assertEquals(ProviderCatalog.all().size(), ProviderCatalog.search("   ").size());

        List<ProviderCatalog.Entry> hits = ProviderCatalog.search("ANTHRO");
        assertEquals(1, hits.size());
        assertEquals("anthropic", hits.get(0).id);

        List<ProviderCatalog.Entry> byId = ProviderCatalog.search("openrouter");
        assertEquals(1, byId.size());
        assertEquals("OpenRouter", byId.get(0).name);

        assertTrue(ProviderCatalog.search("no-such-provider").isEmpty());
    }
}
