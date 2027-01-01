package com.termux.app.backend;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.UUID;

/**
 * App-private attachment staging (#22): copies picked files under
 * {@code <root>/<token>/<displayName>} so the ACP child (same uid) can
 * read them through {@code file://} links. The store is owned by the
 * service; all calls are expected on the service's single staging
 * thread (the store itself does no locking).
 *
 * <p>Staging streams with hard caps — 20 MiB per file and the caller's
 * remaining per-prompt total budget — stopping as soon as either is
 * exceeded without ever holding the file in memory. The copied bytes
 * are then classified ({@link AttachmentTypes}); anything unsupported,
 * empty, or over budget fails with a readable message and leaves no
 * partial file or chip behind. Slice 1 accepts TEXT only; IMAGE/PDF
 * kinds are recognized so their refusal can say why (capability-gated
 * acceptance lands with the model catalog).
 *
 * <p>Lifecycle: removing a pending chip discards its token directory;
 * {@link #sweepAll()} deletes every token directory and runs on backend
 * start and session deletion. Files attached to an already-sent prompt
 * deliberately persist until then (both for the agent's turn and for
 * timeline thumbnails).
 */
public final class AttachmentStore {

    /** Per-file decoded-size cap (OpenCode's per-item limit). */
    public static final long MAX_FILE_BYTES = 20L * 1024 * 1024;
    /** Per-prompt staged-total cap (OpenCode Desktop picker parity). */
    public static final long MAX_TOTAL_BYTES = 20L * 1024 * 1024;

    /** Staging refusal with a user-readable message (toast-ready). */
    public static final class Failure extends Exception {
        public Failure(String message) {
            super(message);
        }
    }

    private final File root;
    private final long perFileCapBytes;

    public AttachmentStore(File root) {
        this(root, MAX_FILE_BYTES);
    }

    /** Test seam: a smaller per-file cap keeps boundary tests fast. */
    AttachmentStore(File root, long perFileCapBytes) {
        this.root = root;
        this.perFileCapBytes = perFileCapBytes;
    }

    public File root() {
        return root;
    }

    /**
     * Streams {@code in} to a fresh token directory, enforces both caps
     * and the kind gate, and returns the staged {@link Attachment}. The
     * stream is consumed but not closed (caller owns it). On any
     * failure the whole token directory is deleted.
     *
     * @param remainingBudgetBytes prompt-total headroom left
     *        ({@code >= 0}); the effective cap is the smaller of the
     *        per-file cap and this budget.
     */
    public Attachment stage(InputStream in, String displayName,
                            long remainingBudgetBytes) throws Failure {
        // Legacy slice-1 gate: text only (callers that know the model's
        // capabilities use the overload below).
        return stage(in, displayName, remainingBudgetBytes,
                ModelCatalog.Capabilities.TEXT_ONLY);
    }

    /**
     * Capability-aware staging (#22): the classified kind must be
     * readable by the target model ({@code capabilities == null} reads
     * as text-only). Byte classification remains the authority — an
     * image named {@code .txt} still needs an image-capable model.
     */
    public Attachment stage(InputStream in, String displayName,
                            long remainingBudgetBytes,
                            ModelCatalog.Capabilities capabilities)
            throws Failure {
        String name = sanitizeDisplayName(displayName);
        String token = UUID.randomUUID().toString();
        File dir = new File(root, token);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new Failure("Could not create staging folder");
        }
        File temp = new File(dir, ".partial");
        long cap = Math.min(perFileCapBytes, Math.max(0, remainingBudgetBytes));
        long size;
        try {
            size = copyWithCap(in, temp, cap, name, remainingBudgetBytes);
        } catch (Failure f) {
            deleteTree(dir);
            throw f;
        } catch (IOException e) {
            deleteTree(dir);
            throw new Failure("Could not read " + name + ": " + e.getMessage());
        }
        if (size == 0) {
            deleteTree(dir);
            throw new Failure("File is empty: " + name);
        }
        AttachmentTypes.Detected detected =
                AttachmentTypes.classifyFile(temp, name);
        if (detected == null) {
            deleteTree(dir);
            throw new Failure("Unsupported file type: " + name);
        }
        ModelCatalog.Capabilities caps = capabilities == null
                ? ModelCatalog.Capabilities.TEXT_ONLY : capabilities;
        if (!caps.supports(detected.kind)) {
            deleteTree(dir);
            throw new Failure("This model can't read "
                    + detected.kind.name().toLowerCase(java.util.Locale.ROOT)
                    + " files: " + name);
        }
        File target = new File(dir, name);
        if (!temp.renameTo(target)) {
            deleteTree(dir);
            throw new Failure("Could not stage " + name);
        }
        return new Attachment(token, name, detected.kind,
                detected.mimeType, size, target.getAbsolutePath());
    }

    /** Deletes one staged file's token directory (chip removal). */
    public void discard(String token) {
        if (token == null || token.isEmpty()) return;
        // Tokens are store-generated (UUID shape); refuse anything else
        // so a stray caller value can never delete outside the root.
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '-') return;
        }
        deleteTree(new File(root, token));
    }

    /** Deletes every staged token directory (backend start / delete). */
    public void sweepAll() {
        File[] children = root.listFiles();
        if (children == null) return;
        for (File child : children) deleteTree(child);
    }

    private long copyWithCap(InputStream in, File target, long cap,
                             String name, long remainingBudgetBytes)
            throws IOException, Failure {
        long total = 0;
        byte[] buffer = new byte[16384];
        try (OutputStream out = new FileOutputStream(target)) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read == 0) continue;
                total += read;
                if (total > cap) {
                    if (remainingBudgetBytes < perFileCapBytes
                            && total > remainingBudgetBytes) {
                        throw new Failure("Attachments for this prompt "
                                + "exceed 20 MiB total: " + name);
                    }
                    throw new Failure("File is too large (max 20 MiB): "
                            + name);
                }
                out.write(buffer, 0, read);
            }
        }
        return total;
    }

    /**
     * File-name-safe display name: basename only, no separators or
     * control characters, never empty and never a dotfile traversal.
     */
    static String sanitizeDisplayName(String raw) {
        String name = raw == null ? "" : raw.trim();
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (c < 0x20 || c == 0x7F) continue;
            sb.append(c);
        }
        name = sb.toString().trim();
        while (name.startsWith(".")) name = name.substring(1).trim();
        return name.isEmpty() ? "file" : name;
    }

    static void deleteTree(File file) {
        if (file == null) return;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteTree(child);
        }
        file.delete();
    }
}
