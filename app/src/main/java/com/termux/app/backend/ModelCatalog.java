package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Per-model input capabilities from OpenCode's local models.dev cache
 * (#22 capability plumbing): {@code $HOME/.cache/opencode/models.json},
 * keyed by provider then model id, each model carrying
 * {@code modalities.input} ({@code text}, {@code image}, {@code pdf},
 * {@code video}, {@code audio}) and an {@code attachment} flag.
 *
 * <p>ACP {@code initialize} does not expose per-model modalities and the
 * agent's {@code model} config option only carries {@code provider/model}
 * values, so the split happens here: the value is split on the first
 * {@code /} (model ids may themselves contain {@code /}, e.g.
 * {@code gmicloud/MiniMaxAI/MiniMax-M2.7}). {@code TEXT} is always
 * allowed; {@code IMAGE} requires {@code "image"} in
 * {@code modalities.input}; {@code PDF} requires {@code "pdf"}.
 *
 * <p>Missing file, malformed JSON, unknown provider/model, or a model
 * with no {@code modalities.input} resolves to the safe fallback: text
 * only. The parsed document is cached in memory keyed by the file's
 * modification time and length, so a rewritten catalog reloads once
 * without re-parsing on every lookup. Callers run lookups off the main
 * thread (the service exposes an async lookup); this class is safe to
 * call from any thread.
 */
public final class ModelCatalog {

    /** What one model can read beyond text. Immutable value. */
    public static final class Capabilities {
        public final boolean image;
        public final boolean pdf;

        public static final Capabilities TEXT_ONLY = new Capabilities(false, false);

        public Capabilities(boolean image, boolean pdf) {
            this.image = image;
            this.pdf = pdf;
        }

        /** True when {@code kind} may be staged for this model. */
        public boolean supports(AttachmentKind kind) {
            if (kind == null) return false;
            switch (kind) {
                case TEXT:
                    return true;
                case IMAGE:
                    return image;
                case PDF:
                    return pdf;
                default:
                    return false;
            }
        }

        @Override public boolean equals(Object other) {
            if (!(other instanceof Capabilities)) return false;
            Capabilities that = (Capabilities) other;
            return image == that.image && pdf == that.pdf;
        }

        @Override public int hashCode() {
            return (image ? 2 : 0) + (pdf ? 1 : 0);
        }

        @Override public String toString() {
            return "Capabilities{image=" + image + ", pdf=" + pdf + "}";
        }
    }

    private final File catalogFile;
    private long cachedModified;
    private long cachedLength = -1;
    private JSONObject cachedRoot;

    public ModelCatalog(File catalogFile) {
        this.catalogFile = catalogFile;
    }

    /**
     * Resolves the capabilities for a {@code provider/model} config
     * value. Never throws and never blocks on anything but the catalog
     * file itself; every miss resolves to {@link Capabilities#TEXT_ONLY}.
     */
    public synchronized Capabilities capabilitiesFor(String modelValue) {
        if (modelValue == null || modelValue.isEmpty()) {
            return Capabilities.TEXT_ONLY;
        }
        int slash = modelValue.indexOf('/');
        if (slash <= 0 || slash == modelValue.length() - 1) {
            return Capabilities.TEXT_ONLY;
        }
        String provider = modelValue.substring(0, slash);
        String modelId = modelValue.substring(slash + 1);
        JSONObject root = loadLocked();
        if (root == null) return Capabilities.TEXT_ONLY;
        JSONObject providerEntry = root.optJSONObject(provider);
        if (providerEntry == null) return Capabilities.TEXT_ONLY;
        JSONObject models = providerEntry.optJSONObject("models");
        if (models == null) return Capabilities.TEXT_ONLY;
        JSONObject entry = models.optJSONObject(modelId);
        if (entry == null) return Capabilities.TEXT_ONLY;
        JSONObject modalities = entry.optJSONObject("modalities");
        if (modalities == null) return Capabilities.TEXT_ONLY;
        JSONArray input = modalities.optJSONArray("input");
        if (input == null) return Capabilities.TEXT_ONLY;
        boolean image = false;
        boolean pdf = false;
        for (int i = 0; i < input.length(); i++) {
            String modality = input.optString(i, "");
            if ("image".equals(modality)) {
                image = true;
            } else if ("pdf".equals(modality)) {
                pdf = true;
            }
        }
        return new Capabilities(image, pdf);
    }

    /** Parsed catalog document, reloaded only when the file's mtime or
     *  length moved since the last load. {@code null} when the file is
     *  missing or malformed (the text-only fallback then applies). */
    private JSONObject loadLocked() {
        long modified = catalogFile == null ? -1 : catalogFile.lastModified();
        long length = catalogFile == null ? -1 : catalogFile.length();
        if (length == cachedLength && modified == cachedModified) {
            return cachedRoot;
        }
        cachedModified = modified;
        cachedLength = length;
        cachedRoot = null;
        if (catalogFile == null || !catalogFile.isFile()) {
            return null;
        }
        try (InputStream in = new FileInputStream(catalogFile)) {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int read;
            while ((read = in.read(chunk)) >= 0) {
                buffer.write(chunk, 0, read);
            }
            cachedRoot = new JSONObject(
                    new String(buffer.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            cachedRoot = null;
        }
        return cachedRoot;
    }
}
