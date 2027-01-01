package com.termux.app.backend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * {@link AttachmentStore} staging (#22): caps enforced while streaming,
 * kind gate on classified bytes, token-directory cleanup on every
 * failure path, discard/sweep lifecycle.
 */
public class AttachmentStoreTest {

    private static ByteArrayInputStream bytes(String s) {
        return new ByteArrayInputStream(s.getBytes(StandardCharsets.UTF_8));
    }

    private static File tempRoot() throws Exception {
        return Files.createTempDirectory("samura-stage").toFile();
    }

    private static int childCount(File dir) {
        File[] children = dir.listFiles();
        return children == null ? 0 : children.length;
    }

    @Test
    public void stagesTextFileUnderTokenDir() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        Attachment staged = store.stage(bytes("# Title\nbody\n"),
                "notes.md", AttachmentStore.MAX_TOTAL_BYTES);
        assertEquals("notes.md", staged.displayName);
        assertEquals(AttachmentKind.TEXT, staged.kind);
        assertEquals("text/markdown", staged.mimeType);
        assertEquals(13, staged.sizeBytes);
        assertTrue(staged.hasLocalPath());
        assertTrue(staged.token.length() > 0);
        File path = new File(staged.path);
        assertTrue(path.isFile());
        assertEquals(root.getCanonicalPath(),
                path.getParentFile().getParentFile().getCanonicalPath());
        assertEquals("# Title\nbody\n",
                new String(Files.readAllBytes(path.toPath()),
                        StandardCharsets.UTF_8));
    }

    @Test
    public void binaryAndImageRefusedAndCleanedUp() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        byte[] png = {(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1};
        try {
            store.stage(new ByteArrayInputStream(png), "pic.png",
                    AttachmentStore.MAX_TOTAL_BYTES);
            fail("image should be refused in slice 1");
        } catch (AttachmentStore.Failure f) {
            assertTrue(f.getMessage().contains("pic.png"));
        }
        assertEquals("no partial staging left behind", 0, childCount(root));

        try {
            store.stage(new ByteArrayInputStream(new byte[]{0, 1, 2, 3}),
                    "blob.bin", AttachmentStore.MAX_TOTAL_BYTES);
            fail("binary should be refused");
        } catch (AttachmentStore.Failure f) {
            assertTrue(f.getMessage().contains("Unsupported"));
        }
        assertEquals(0, childCount(root));
    }

    private static byte[] pngBytes() {
        return new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1};
    }

    private static byte[] pdfBytes() {
        return "%PDF-1.7\n1 0 obj\n<<>>\nendobj\n".getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void imageAcceptedWhenModelSupportsImage() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        Attachment staged = store.stage(new ByteArrayInputStream(pngBytes()),
                "pic.png", AttachmentStore.MAX_TOTAL_BYTES,
                new ModelCatalog.Capabilities(true, false));
        assertEquals(AttachmentKind.IMAGE, staged.kind);
        assertEquals("image/png", staged.mimeType);
        assertTrue(new File(staged.path).isFile());
        assertEquals(1, childCount(root));
    }

    @Test
    public void pdfAcceptedWhenModelSupportsPdf() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        Attachment staged = store.stage(new ByteArrayInputStream(pdfBytes()),
                "doc.pdf", AttachmentStore.MAX_TOTAL_BYTES,
                new ModelCatalog.Capabilities(false, true));
        assertEquals(AttachmentKind.PDF, staged.kind);
        assertEquals("application/pdf", staged.mimeType);
        assertTrue(new File(staged.path).isFile());
    }

    @Test
    public void imageRefusedWhenModelIsTextOnly() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        try {
            store.stage(new ByteArrayInputStream(pngBytes()), "pic.png",
                    AttachmentStore.MAX_TOTAL_BYTES,
                    ModelCatalog.Capabilities.TEXT_ONLY);
            fail("image should be refused for a text-only model");
        } catch (AttachmentStore.Failure f) {
            assertTrue(f.getMessage().contains("can't read image files"));
            assertTrue(f.getMessage().contains("pic.png"));
        }
        assertEquals("no partial staging left behind", 0, childCount(root));
    }

    @Test
    public void pdfRefusedWhenModelIsImageOnly() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        try {
            store.stage(new ByteArrayInputStream(pdfBytes()), "doc.pdf",
                    AttachmentStore.MAX_TOTAL_BYTES,
                    new ModelCatalog.Capabilities(true, false));
            fail("PDF should be refused for an image-only model");
        } catch (AttachmentStore.Failure f) {
            assertTrue(f.getMessage().contains("can't read pdf files"));
            assertTrue(f.getMessage().contains("doc.pdf"));
        }
        assertEquals(0, childCount(root));
    }

    @Test
    public void textAcceptedRegardlessOfCapabilities() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        Attachment staged = store.stage(bytes("# notes\nhello\n"), "notes.md",
                AttachmentStore.MAX_TOTAL_BYTES,
                new ModelCatalog.Capabilities(true, true));
        assertEquals(AttachmentKind.TEXT, staged.kind);
        assertTrue(new File(staged.path).isFile());
    }

    @Test
    public void emptyFileRefused() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        try {
            store.stage(bytes(""), "empty.txt",
                    AttachmentStore.MAX_TOTAL_BYTES);
            fail("empty file should be refused");
        } catch (AttachmentStore.Failure f) {
            assertTrue(f.getMessage().contains("empty"));
        }
        assertEquals(0, childCount(root));
    }

    @Test
    public void perFileCapBoundary() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root, 5);
        Attachment ok = store.stage(bytes("12345"), "fit.txt", 1_000_000);
        assertEquals(5, ok.sizeBytes);
        try {
            store.stage(bytes("123456"), "big.txt", 1_000_000);
            fail("over-cap file should be refused");
        } catch (AttachmentStore.Failure f) {
            assertTrue(f.getMessage().contains("too large"));
        }
        // Only the successful token dir remains.
        assertEquals(1, childCount(root));
    }

    @Test
    public void totalBudgetBoundary() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root, 1_000_000);
        try {
            store.stage(bytes("123456"), "over.txt", 5);
            fail("over-budget file should be refused");
        } catch (AttachmentStore.Failure f) {
            assertTrue(f.getMessage().contains("total"));
        }
        assertEquals(0, childCount(root));
        Attachment ok = store.stage(bytes("12345"), "fits.txt", 5);
        assertEquals(5, ok.sizeBytes);
    }

    @Test
    public void discardAndSweep() throws Exception {
        File root = tempRoot();
        AttachmentStore store = new AttachmentStore(root);
        Attachment one = store.stage(bytes("one"), "one.txt",
                AttachmentStore.MAX_TOTAL_BYTES);
        Attachment two = store.stage(bytes("two"), "two.txt",
                AttachmentStore.MAX_TOTAL_BYTES);
        assertFalse(one.token.equals(two.token));
        store.discard(one.token);
        assertFalse(new File(one.path).exists());
        assertTrue(new File(two.path).isFile());
        // Hostile token shapes never delete outside the root.
        store.discard("../outside");
        store.discard("");
        store.discard(null);
        assertTrue(new File(two.path).isFile());
        store.sweepAll();
        assertEquals(0, childCount(root));
    }

    @Test
    public void displayNameSanitized() {
        assertEquals("passwd",
                AttachmentStore.sanitizeDisplayName("../../etc/passwd"));
        assertEquals("c.txt",
                AttachmentStore.sanitizeDisplayName("a/b\\c.txt"));
        assertEquals("file", AttachmentStore.sanitizeDisplayName(""));
        assertEquals("file", AttachmentStore.sanitizeDisplayName(null));
        assertEquals("file", AttachmentStore.sanitizeDisplayName("..."));
        assertEquals("hidden",
                AttachmentStore.sanitizeDisplayName(".hidden"));
        assertEquals("ab.txt",
                AttachmentStore.sanitizeDisplayName("a\u0001b.txt"));
        assertEquals("my notes (final).md",
                AttachmentStore.sanitizeDisplayName("my notes (final).md"));
    }
}
