package com.termux.app.backend;

import java.util.Objects;

/**
 * One staged composer attachment (#22): an immutable value describing a
 * file copied into app-private staging ({@code AttachmentStore}) and
 * sent to the agent as an ACP {@code resource_link} block — never
 * inlined into the prompt text.
 *
 * <p>{@code path} is the absolute staged path for files staged by this
 * install; it is {@code null} (with an empty {@code token}) for display
 * copies rebuilt from replayed {@code resource_link} blocks, where the
 * local staged copy may be long gone. Display metadata
 * ({@code displayName}, {@code kind}, {@code mimeType}, {@code sizeBytes})
 * is populated in both cases.
 */
public final class Attachment {

    public final String token;
    public final String displayName;
    public final AttachmentKind kind;
    public final String mimeType;
    public final long sizeBytes;
    /** Absolute staged path, or {@code null} for replay display copies. */
    public final String path;

    public Attachment(String token, String displayName, AttachmentKind kind,
                      String mimeType, long sizeBytes, String path) {
        this.token = token == null ? "" : token;
        this.displayName = displayName == null ? "" : displayName;
        this.kind = kind == null ? AttachmentKind.TEXT : kind;
        this.mimeType = mimeType == null ? "" : mimeType;
        this.sizeBytes = Math.max(0, sizeBytes);
        this.path = path;
    }

    /** True when this copy points at a staged local file a prompt can send. */
    public boolean hasLocalPath() {
        return path != null && !path.isEmpty();
    }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof Attachment)) return false;
        Attachment other = (Attachment) o;
        return token.equals(other.token)
                && displayName.equals(other.displayName)
                && kind == other.kind
                && mimeType.equals(other.mimeType)
                && sizeBytes == other.sizeBytes
                && Objects.equals(path, other.path);
    }

    @Override public int hashCode() {
        return Objects.hash(token, displayName, kind, mimeType, sizeBytes, path);
    }

    @Override public String toString() {
        return "Attachment{token=" + token + ",name=" + displayName
                + ",kind=" + kind + ",mime=" + mimeType
                + ",size=" + sizeBytes + ",path=" + path + "}";
    }
}
