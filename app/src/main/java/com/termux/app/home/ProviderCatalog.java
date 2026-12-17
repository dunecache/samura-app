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

    public static final class Entry {
        public final String id;
        public final String name;

        Entry(String id, String name) {
            this.id = id;
            this.name = name;
        }
    }

    private static final Entry[] ALL = new Entry[] {
        new Entry("opencode", "OpenCode"),
        new Entry("anthropic", "Anthropic"),
        new Entry("openai", "OpenAI"),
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
        new Entry("github-copilot", "GitHub Copilot"),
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
