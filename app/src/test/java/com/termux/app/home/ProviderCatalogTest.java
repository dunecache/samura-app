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

    // #68: only the providers the bundled agent can sign in with a
    // subscription (device-code / Codex device+browser) are marked
    // OAuth; Anthropic's sign-in lives in the external Claude Code
    // CLI Samura does not ship, so it stays API-key-only in practice.
    @Test
    public void authKindMarksOnlySubscriptionProvidersAsOAuth() {
        assertEquals(ProviderCatalog.AuthKind.OAUTH_DEVICE,
                ProviderCatalog.findById("github-copilot").authKind);
        assertEquals(ProviderCatalog.AuthKind.OAUTH_DEVICE,
                ProviderCatalog.findById("opencode").authKind);
        assertEquals(ProviderCatalog.AuthKind.OAUTH_DEVICE_OR_BROWSER,
                ProviderCatalog.findById("openai").authKind);
        assertEquals(ProviderCatalog.AuthKind.EXTERNAL_CLI,
                ProviderCatalog.findById("anthropic").authKind);
        assertEquals(ProviderCatalog.AuthKind.API_KEY,
                ProviderCatalog.findById("google").authKind);
        assertEquals(ProviderCatalog.AuthKind.API_KEY,
                ProviderCatalog.findById("openrouter").authKind);

        assertTrue(ProviderCatalog.findById("github-copilot").supportsOAuth());
        assertTrue(ProviderCatalog.findById("openai").supportsOAuth());
        assertFalse(ProviderCatalog.findById("anthropic").supportsOAuth());
        assertFalse(ProviderCatalog.findById("google").supportsOAuth());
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
