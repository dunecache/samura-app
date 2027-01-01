package com.termux.app.backend;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/**
 * Byte-level attachment classification (#22): the authority on what a
 * staged file is, regardless of picker-claimed MIME types or file
 * extensions (document providers do not always honor MIME filters).
 *
 * <ul>
 *   <li>{@code IMAGE}: PNG, JPEG, GIF, or WebP by magic bytes.</li>
 *   <li>{@code PDF}: the {@code %PDF-} signature.</li>
 *   <li>{@code TEXT}: everything else that is valid UTF-8 with no NUL
 *       byte — source code, Markdown, JSON, CSV, XML, and SVG.</li>
 *   <li>Anything else (AVIF, BMP, archives, binaries, empty files) is
 *       unsupported: {@link #classifyFile} returns {@code null}.</li>
 * </ul>
 *
 * <p>Pure {@code java.io}/{@code java.nio} logic so it unit-tests on a
 * plain JVM. Classification streams the file; it never loads a whole
 * (up to 20 MiB) attachment into memory just to name its kind — the
 * UTF-8 validation runs over the same streamed pass.
 */
public final class AttachmentTypes {

    /** Classification outcome: the kind plus the wire MIME type. */
    public static final class Detected {
        public final AttachmentKind kind;
        public final String mimeType;

        Detected(AttachmentKind kind, String mimeType) {
            this.kind = kind;
            this.mimeType = mimeType;
        }
    }

    private static final int HEADER_BYTES = 512;
    private static final byte[] PNG_MAGIC = {
            (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A};
    private static final byte[] JPEG_MAGIC = {
            (byte) 0xFF, (byte) 0xD8, (byte) 0xFF};
    private static final byte[] PDF_MAGIC = {'%', 'P', 'D', 'F', '-'};

    private AttachmentTypes() {
    }

    /**
     * Classifies {@code file} from its bytes, or returns {@code null}
     * when unsupported (including empty). {@code displayName} only
     * refines the TEXT mime type by extension; it never overrides the
     * byte verdict. IO failures also read as unsupported here — the
     * store surfaces its own readable error for unreadable streams
     * before classification is reached.
     */
    public static Detected classifyFile(File file, String displayName) {
        if (file == null) return null;
        byte[] header = new byte[HEADER_BYTES];
        int headerLen = 0;
        try (InputStream in = new FileInputStream(file)) {
            headerLen = readUpTo(in, header);
            if (headerLen == 0) return null;
            Detected magic = detectMagic(header, headerLen);
            if (magic != null) return magic;
        } catch (IOException e) {
            return null;
        }
        if (!isValidUtf8Text(file)) return null;
        return new Detected(AttachmentKind.TEXT,
                textMimeTypeFor(displayName));
    }

    /** Magic-byte verdict for the file head, or {@code null} when the
     *  head matches no known binary signature (text check decides). */
    static Detected detectMagic(byte[] header, int len) {
        if (len >= PNG_MAGIC.length && startsWith(header, PNG_MAGIC)) {
            return new Detected(AttachmentKind.IMAGE, "image/png");
        }
        if (len >= JPEG_MAGIC.length && startsWith(header, JPEG_MAGIC)) {
            return new Detected(AttachmentKind.IMAGE, "image/jpeg");
        }
        if (len >= 6 && header[0] == 'G' && header[1] == 'I'
                && header[2] == 'F' && header[3] == '8'
                && (header[4] == '7' || header[4] == '9')
                && header[5] == 'a') {
            return new Detected(AttachmentKind.IMAGE, "image/gif");
        }
        if (len >= 12 && header[0] == 'R' && header[1] == 'I'
                && header[2] == 'F' && header[3] == 'F'
                && header[8] == 'W' && header[9] == 'E'
                && header[10] == 'B' && header[11] == 'P') {
            return new Detected(AttachmentKind.IMAGE, "image/webp");
        }
        if (len >= PDF_MAGIC.length && startsWith(header, PDF_MAGIC)) {
            return new Detected(AttachmentKind.PDF, "application/pdf");
        }
        return null;
    }

    /**
     * Streams {@code file} through a strict UTF-8 decoder, rejecting
     * malformed sequences and any NUL byte. Chunk boundaries may split
     * a multi-byte sequence; the decoder carries the partial character
     * between chunks (and the final flush requires a clean end).
     */
    static boolean isValidUtf8Text(File file) {
        // Hand-rolled single-pass DFA (no CharsetDecoder): each byte is
        // consumed exactly once, so chunk boundaries — including a
        // multi-byte character split across reads — cannot stall or
        // confuse the scan. Rejects NUL bytes, malformed sequences,
        // overlong encodings, surrogates, and truncated tails.
        byte[] chunk = new byte[8192];
        int remaining = 0;      // continuation bytes still expected
        int codePoint = 0;      // accumulator for the current character
        int minValue = 0;       // smallest legal value for its length
        try (InputStream in = new FileInputStream(file)) {
            int read;
            while ((read = in.read(chunk)) >= 0) {
                for (int i = 0; i < read; i++) {
                    int b = chunk[i] & 0xFF;
                    if (b == 0) return false;
                    if (remaining == 0) {
                        if (b < 0x80) {
                            // ASCII (NUL already rejected above).
                        } else if (b >= 0xC2 && b <= 0xDF) {
                            remaining = 1;
                            codePoint = b & 0x1F;
                            minValue = 0x80;
                        } else if (b >= 0xE0 && b <= 0xEF) {
                            remaining = 2;
                            codePoint = b & 0x0F;
                            minValue = 0x800;
                        } else if (b >= 0xF0 && b <= 0xF4) {
                            remaining = 3;
                            codePoint = b & 0x07;
                            minValue = 0x10000;
                        } else {
                            return false;
                        }
                    } else {
                        if ((b & 0xC0) != 0x80) return false;
                        codePoint = (codePoint << 6) | (b & 0x3F);
                        if (--remaining == 0) {
                            if (codePoint < minValue
                                    || codePoint > 0x10FFFF
                                    || (codePoint >= 0xD800
                                            && codePoint <= 0xDFFF)) {
                                return false;
                            }
                        }
                    }
                }
            }
            return remaining == 0;
        } catch (IOException e) {
            return false;
        }
    }

    /** Wire MIME for a text file: a few well-known extensions mapped,
     *  everything else {@code text/plain} (the agent sniffs content;
     *  this is a label, not the classification). */
    static String textMimeTypeFor(String displayName) {
        if (displayName == null) return "text/plain";
        String lower = displayName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".md") || lower.endsWith(".markdown")) {
            return "text/markdown";
        }
        if (lower.endsWith(".json")) return "application/json";
        if (lower.endsWith(".csv")) return "text/csv";
        if (lower.endsWith(".svg")) return "image/svg+xml";
        if (lower.endsWith(".html") || lower.endsWith(".htm")) {
            return "text/html";
        }
        if (lower.endsWith(".css")) return "text/css";
        if (lower.endsWith(".xml")) return "application/xml";
        return "text/plain";
    }

    private static int readUpTo(InputStream in, byte[] buffer)
            throws IOException {
        int total = 0;
        while (total < buffer.length) {
            int read = in.read(buffer, total, buffer.length - total);
            if (read < 0) break;
            total += read;
        }
        return total;
    }

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) return false;
        }
        return true;
    }
}
