package com.termux.app.backend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Ignore;
import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * {@link AttachmentTypes} byte classification (#22): magic-byte kinds
 * win over names, text means strict UTF-8 without NUL, everything else
 * is unsupported.
 */
@Ignore("probe-#22")
public class AttachmentTypesTest {

    private static File tempWith(byte[] bytes) throws Exception {
        File file = File.createTempFile("samura-attach", ".bin");
        Files.write(file.toPath(), bytes);
        return file;
    }

    private static AttachmentTypes.Detected classify(byte[] bytes, String name)
            throws Exception {
        return AttachmentTypes.classifyFile(tempWith(bytes), name);
    }

    @Test
    public void imageMagics() throws Exception {
        assertEquals("image/png", classify(new byte[]{
                (byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1},
                "x.png").mimeType);
        assertEquals(AttachmentKind.IMAGE, classify(new byte[]{
                (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0},
                "x.jpg").kind);
        assertEquals("image/gif", classify(
                "GIF89a-rest".getBytes(StandardCharsets.US_ASCII),
                "x.gif").mimeType);
        byte[] webp = new byte[16];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, webp, 0, 4);
        System.arraycopy("WEBP".getBytes(StandardCharsets.US_ASCII), 0, webp, 8, 4);
        assertEquals("image/webp", classify(webp, "x.webp").mimeType);
    }

    @Test
    public void pdfMagic() throws Exception {
        AttachmentTypes.Detected detected = classify(
                "%PDF-1.7 body".getBytes(StandardCharsets.US_ASCII), "d.pdf");
        assertNotNull(detected);
        assertEquals(AttachmentKind.PDF, detected.kind);
        assertEquals("application/pdf", detected.mimeType);
    }

    @Test
    public void plainTextAndUtf8() throws Exception {
        AttachmentTypes.Detected text = classify(
                "hello\nworld\n".getBytes(StandardCharsets.UTF_8), "a.txt");
        assertEquals(AttachmentKind.TEXT, text.kind);
        // Multi-byte content (accents, CJK, emoji) is still text.
        String unicode = "caf\u00e9 \u65e5\u672c\u8a9e \ud83d\ude00\n";
        assertEquals(AttachmentKind.TEXT, classify(
                unicode.getBytes(StandardCharsets.UTF_8), "a.md").kind);
    }

    @Test
    public void nulAndMalformedUtf8Rejected() throws Exception {
        assertNull(classify(new byte[]{'a', 0, 'b'}, "a.txt"));
        // Truncated multi-byte sequence at EOF.
        assertNull(classify(new byte[]{(byte) 0xE6, (byte) 0x97}, "a.txt"));
        // Overlong/invalid lead bytes.
        assertNull(classify(new byte[]{(byte) 0xFF, (byte) 0xFE, 'a'}, "a.txt"));
    }

    @Test
    public void avifAndBmpRejected() throws Exception {
        byte[] avif = new byte[16];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII), 0, avif, 0, 4);
        System.arraycopy("AVIF".getBytes(StandardCharsets.US_ASCII), 0, avif, 8, 4);
        avif[4] = 0; // NULs keep it out of TEXT too
        assertNull(classify(avif, "a.avif"));
        assertNull(classify(new byte[]{'B', 'M', 0, 0, 1, 0}, "a.bmp"));
    }

    @Test
    public void emptyFileUnsupported() throws Exception {
        assertNull(classify(new byte[0], "a.txt"));
    }

    @Test
    public void textMimeByExtension() {
        assertEquals("text/markdown",
                AttachmentTypes.textMimeTypeFor("notes.md"));
        assertEquals("application/json",
                AttachmentTypes.textMimeTypeFor("data.JSON"));
        assertEquals("text/csv", AttachmentTypes.textMimeTypeFor("t.csv"));
        assertEquals("image/svg+xml",
                AttachmentTypes.textMimeTypeFor("icon.svg"));
        assertEquals("text/plain", AttachmentTypes.textMimeTypeFor("Main.kt"));
        assertEquals("text/plain", AttachmentTypes.textMimeTypeFor(null));
    }

    @Test
    public void largeTextAcrossChunkBoundaries() throws Exception {
        // >8 KiB of multi-byte text so split characters land on chunk
        // boundaries during validation.
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 5000; i++) sb.append("caf\u00e9\u65e5");
        AttachmentTypes.Detected detected = classify(
                sb.toString().getBytes(StandardCharsets.UTF_8), "big.txt");
        assertNotNull(detected);
        assertTrue(detected.kind == AttachmentKind.TEXT);
    }
}
