package com.termux.app.home;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Curated provider list for the in-app connect flow: the integration
 * ids OpenCode recognizes ({@code ~/.local/share/opencode} credential
 * rows) with their display names. Pure data and matching helpers so
 * the picker stays testable without a view.
 */
public final class ProviderCatalog {

    /**
     * How a provider's credential is obtained without a terminal,
     * per the OAuth probe (#68) against the bundled agent's login
     * methods: most catalog entries are API-key only; the marked
     * OAuth rows are the ones the agent itself can sign in with a
     * subscription. This is picker metadata only — no sign-in flow
     * runs from it yet (that is ticket #69).
     */
    public enum AuthKind {
        /** Paste an API key (the existing connect flow). */
        API_KEY,
        /** Device-code OAuth: the agent shows a URL + short code, the
         *  user approves in any browser, and the agent polls for the
         *  token — no loopback callback, so nothing has to land back
         *  in the app (github-copilot, opencode). */
        OAUTH_DEVICE,
        /** OAuth with both a device-code method and a legacy loopback
         *  browser method the agent offers (openai/Codex). */
        OAUTH_DEVICE_OR_BROWSER,
        /** Sign-in happens in a separate companion CLI the agent
         *  shells to; the agent never sees a token. Samura ships no
         *  such binary, so these stay API-key-only in practice. */
        EXTERNAL_CLI
    }

    public static final class Entry {
        public final String id;
        public final String name;
        public final AuthKind authKind;

        Entry(String id, String name) {
            this(id, name, AuthKind.API_KEY);
        }

        Entry(String id, String name, AuthKind authKind) {
            this.id = id;
            this.name = name;
            this.authKind = authKind == null ? AuthKind.API_KEY : authKind;
        }

        /** True when the agent offers an OAuth sign-in for this provider. */
        public boolean supportsOAuth() {
            return authKind == AuthKind.OAUTH_DEVICE
                    || authKind == AuthKind.OAUTH_DEVICE_OR_BROWSER;
        }
    }

    private static final Entry[] ALL = new Entry[] {
        new Entry("opencode", "OpenCode", AuthKind.OAUTH_DEVICE),
        // Anthropic subscription sign-in is the external Claude Code
        // CLI (`claude auth login`), which Samura does not ship; the
        // API-key path remains the usable one (#68).
        new Entry("anthropic", "Anthropic", AuthKind.EXTERNAL_CLI),
        new Entry("openai", "OpenAI", AuthKind.OAUTH_DEVICE_OR_BROWSER),
        new Entry("google", "Google"),
        new Entry("openrouter", "OpenRouter"),
        new Entry("groq", "Groq"),
        new Entry("deepseek", "DeepSeek"),
        new Entry("xai", "xAI"),
        new Entry("mistral", "Mistral"),
        new Entry("nvidia", "Nvidia"),
        new Entry("togetherai", "Together AI"),
        new Entry("cerebras", "Cerebras"),
        new Entry("deepinfra", "Deep Infra"),
        new Entry("perplexity", "Perplexity"),
        new Entry("cohere", "Cohere"),
        new Entry("huggingface", "Hugging Face"),
        new Entry("vercel", "Vercel AI Gateway"),
        new Entry("cloudflare-ai-gateway", "Cloudflare AI Gateway"),
        new Entry("azure", "Azure"),
        new Entry("moonshotai", "Moonshot AI"),
        new Entry("alibaba", "Alibaba"),
        new Entry("zai", "Z.AI"),
        new Entry("minimax", "MiniMax"),
        new Entry("fireworks-ai", "Fireworks AI"),
        new Entry("sambanova", "SambaNova"),
        new Entry("venice", "Venice AI"),
        new Entry("github-copilot", "GitHub Copilot", AuthKind.OAUTH_DEVICE),
        new Entry("amazon-bedrock", "Amazon Bedrock"),
        new Entry("google-vertex", "Vertex"),
    };

    private ProviderCatalog() {
    }

    public static List<Entry> all() {
        return Collections.unmodifiableList(Arrays.asList(ALL));
    }

    /** Case-insensitive contains match on provider name or id; an
     *  empty/blank query returns the full list in display order. */
    public static List<Entry> search(String query) {
        String q = query == null ? "" : query.trim().toLowerCase(java.util.Locale.ROOT);
        if (q.isEmpty()) return all();
        List<Entry> hits = new ArrayList<>();
        for (Entry entry : ALL) {
            if (entry.name.toLowerCase(java.util.Locale.ROOT).contains(q)
                    || entry.id.toLowerCase(java.util.Locale.ROOT).contains(q)) {
                hits.add(entry);
            }
        }
        return hits;
    }

    public static Entry findById(String id) {
        if (id == null) return null;
        for (Entry entry : ALL) {
            if (id.equals(entry.id)) return entry;
        }
        return null;
    }
}
