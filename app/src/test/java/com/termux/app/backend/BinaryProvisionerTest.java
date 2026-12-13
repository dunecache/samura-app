package com.termux.app.backend;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.LongSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class BinaryProvisionerTest {

    @Rule public TemporaryFolder tmp = new TemporaryFolder();

    static final class FakeDownloader implements BinaryProvisioner.Downloader {
        byte[] payload;
        IOException failure;
        int calls;
        String lastUrl;
        boolean neverCalled;

        @Override
        public void download(String url, File dest, BinaryProvisioner.ProgressListener progress)
                throws IOException {
            if (neverCalled) throw new AssertionError("download must not be called");
            calls++;
            lastUrl = url;
            if (failure != null) throw failure;
            File parent = dest.getParentFile();
            if (parent != null) parent.mkdirs();
            OutputStream out = new FileOutputStream(dest);
            try {
                out.write(payload);
            } finally {
                out.close();
            }
        }
    }

    static final class RecordingSink implements BinaryProvisioner.StatusSink {
        final List<String> statuses = new CopyOnWriteArrayList<>();
        @Override public void onStatus(String status) { statuses.add(status); }
        boolean hasStatusContaining(String needle) {
            for (String s : statuses) {
                if (s != null && s.contains(needle)) return true;
            }
            return false;
        }
    }

    private File root;
    private RecordingSink sink;
    private FakeDownloader downloader;
    private byte[] goodZip;
    private String goodSha;

    @Before
    public void setUp() throws Exception {
        root = tmp.newFolder("runtime");
        sink = new RecordingSink();
        downloader = new FakeDownloader();
        goodZip = buildZip(
                new String[][]{
                        {"bin/opencode", "FAKE-BINARY"},
                        {"lib/opencode/libopencode-crhandler.so", "FAKE-SHIM"}
                });
        goodSha = sha256Hex(goodZip);
        downloader.payload = goodZip;
    }

    private BinaryProvisioner provisioner(int sdk, long freeBytes, String sha) {
        return new BinaryProvisioner(root, "2.3.2",
                "https://example.invalid/opencode-2.3.2-aarch64.zip", sha,
                downloader, sink, sdk, new LongSupplier() {
                    @Override public long getAsLong() { return freeBytes; }
                });
    }

    @Test
    public void coldInstallExtractsStampsAndMarksExecutable() throws Exception {
        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY, r.outcome);
        assertNotNull(r.binary);
        assertTrue("binary must exist", r.binary.isFile());
        assertTrue("binary must be executable", r.binary.canExecute());
        assertEquals("2.3.2", r.version);
        assertEquals(1, downloader.calls);

        File vdir = new File(root, "versions/2.3.2");
        assertTrue(new File(vdir, "bin/opencode").isFile());
        assertTrue(new File(vdir, "lib/opencode/libopencode-crhandler.so").isFile());

        String stamp = new String(Files.readAllBytes(
                new File(vdir, "stamp.txt").toPath()), StandardCharsets.UTF_8);
        assertTrue(stamp.startsWith("2.3.2\n"));
        assertTrue(stamp.contains(goodSha));

        String current = readText(new File(root, "current.txt")).trim();
        assertEquals("2.3.2", current);

        String binText = readText(r.binary);
        assertEquals("FAKE-BINARY", binText);
    }

    @Test
    public void warmStampSkipsDownload() throws Exception {
        BinaryProvisioner.Result first = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY, first.outcome);
        assertEquals(1, downloader.calls);

        downloader.neverCalled = true;
        BinaryProvisioner.Result second = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY, second.outcome);
        assertEquals(first.binary.getPath(), second.binary.getPath());
        assertEquals(1, downloader.calls);
    }

    @Test
    public void installedBinaryIfCurrentUsesStampOnly() throws Exception {
        BinaryProvisioner p = provisioner(28, Long.MAX_VALUE, goodSha);
        assertNull(p.installedBinaryIfCurrent());

        p.ensureInstalled();
        File bin = p.installedBinaryIfCurrent();
        assertNotNull(bin);
        assertTrue(bin.canExecute());

        // Wrong pinned sha -> no longer current.
        BinaryProvisioner otherSha = provisioner(28, Long.MAX_VALUE,
                "0000000000000000000000000000000000000000000000000000000000000000");
        assertNull(otherSha.installedBinaryIfCurrent());
    }

    @Test
    public void hashMismatchFailsLeavesCurrentAndReturnsPrevious() throws Exception {
        // Install a previous version first.
        installVersionManually("2.2.0", goodSha);
        writeText(new File(root, "current.txt"), "2.2.0\n");

        // Now a cold install of 2.3.2 with a corrupt download.
        downloader.payload = buildZip(
                new String[][]{
                        {"bin/opencode", "EVIL"},
                        {"lib/opencode/libopencode-crhandler.so", "EVIL-SHIM"}
                });
        String corruptSha = sha256Hex(new byte[]{9, 9, 9});
        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, corruptSha)
                .ensureInstalled();

        assertEquals(BinaryProvisioner.Outcome.READY_PREVIOUS_VERSION, r.outcome);
        assertNotNull(r.binary);
        assertTrue(r.binary.getPath().contains("versions/2.2.0"));
        assertEquals("2.2.0", readText(new File(root, "current.txt")).trim());
        assertTrue(new File(root, "versions/2.2.0/bin/opencode").isFile());
        assertFalse(new File(root, "versions/2.3.2/bin/opencode").exists());
        assertTrue(sink.hasStatusContaining("checksum"));
    }

    @Test
    public void downloadFailureReturnsPreviousVersion() throws Exception {
        installVersionManually("2.2.0", goodSha);
        writeText(new File(root, "current.txt"), "2.2.0\n");

        downloader.failure = new IOException("network unreachable");
        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();

        assertEquals(BinaryProvisioner.Outcome.READY_PREVIOUS_VERSION, r.outcome);
        assertEquals("2.2.0", r.version);
        assertEquals("2.2.0", readText(new File(root, "current.txt")).trim());
        assertTrue(sink.hasStatusContaining("download failed"));
    }

    @Test
    public void downloadFailureWithNoPreviousFails() throws Exception {
        downloader.failure = new IOException("network unreachable");
        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertNull(r.binary);
        assertFalse(new File(root, "versions/2.3.2/bin/opencode").exists());
    }

    @Test
    public void zipSlipEntryIsRejectedAndNothingEscapes() throws Exception {
        byte[] evilZip = buildZip(
                new String[][]{
                        {"../evil.txt", "pwned"},
                        {"bin/opencode", "FAKE-BINARY"},
                        {"lib/opencode/libopencode-crhandler.so", "FAKE-SHIM"}
                });
        String evilSha = sha256Hex(evilZip);
        downloader.payload = evilZip;

        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, evilSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertNull(r.binary);

        // Nothing may have escaped the staging/runtime tree.
        assertNoFileNamed(root, "evil.txt");
        File parent = root.getParentFile();
        assertFalse(new File(parent, "evil.txt").exists());
        assertFalse(new File(root, "versions/2.3.2/bin/opencode").exists());
        assertFalse(new File(root, "current.txt").exists());
    }

    @Test
    public void absolutePathEntryIsRejected() throws Exception {
        byte[] evilZip = buildZip(
                new String[][]{
                        {"/abs/evil.txt", "pwned"},
                        {"bin/opencode", "FAKE-BINARY"},
                        {"lib/opencode/libopencode-crhandler.so", "FAKE-SHIM"}
                });
        downloader.payload = evilZip;
        BinaryProvisioner.Result r =
                provisioner(28, Long.MAX_VALUE, sha256Hex(evilZip)).ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertFalse(new File(root, "versions/2.3.2/bin/opencode").exists());
    }

    @Test
    public void unexpectedTopLevelEntryIsRejected() throws Exception {
        byte[] evilZip = buildZip(
                new String[][]{
                        {"etc/passwd", "pwned"},
                        {"bin/opencode", "FAKE-BINARY"},
                        {"lib/opencode/libopencode-crhandler.so", "FAKE-SHIM"}
                });
        downloader.payload = evilZip;
        BinaryProvisioner.Result r =
                provisioner(28, Long.MAX_VALUE, sha256Hex(evilZip)).ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertFalse(new File(root, "versions/2.3.2/bin/opencode").exists());
    }

    @Test
    public void apiGateFailsBelow28WithoutDownload() throws Exception {
        downloader.neverCalled = true;
        BinaryProvisioner.Result r = provisioner(27, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertNull(r.binary);
        assertEquals(0, downloader.calls);
        assertTrue(sink.hasStatusContaining("API 28"));
    }

    @Test
    public void freeSpaceGateFailsWithoutDownload() throws Exception {
        downloader.neverCalled = true;
        BinaryProvisioner.Result r = provisioner(28, 1024L, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertNull(r.binary);
        assertEquals(0, downloader.calls);
        assertTrue(sink.hasStatusContaining("free space"));
    }

    @Test
    public void freeSpaceGateReturnsPreviousVersion() throws Exception {
        installVersionManually("2.2.0", goodSha);
        writeText(new File(root, "current.txt"), "2.2.0\n");

        BinaryProvisioner.Result r = provisioner(28, 1024L, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY_PREVIOUS_VERSION, r.outcome);
        assertEquals("2.2.0", r.version);
    }

    @Test
    public void staleStagingDebrisIsCleanedAtStart() throws Exception {
        File stale = new File(root, "staging-deadbeef");
        assertTrue(stale.mkdirs());
        writeText(new File(stale, "junk.txt"), "junk");
        File stale2 = new File(root, "staging-1234");
        assertTrue(stale2.mkdirs());

        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY, r.outcome);
        assertFalse(stale.exists());
        assertFalse(stale2.exists());
        assertTrue(new File(root, "versions/2.3.2/bin/opencode").exists());
    }

    @Test
    public void missingShimFailsInstall() throws Exception {
        byte[] noShim = buildZip(new String[][]{{"bin/opencode", "FAKE-BINARY"}});
        downloader.payload = noShim;
        BinaryProvisioner.Result r =
                provisioner(28, Long.MAX_VALUE, sha256Hex(noShim)).ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertFalse(new File(root, "versions/2.3.2").exists());
        assertFalse(new File(root, "current.txt").exists());
    }

    @Test
    public void pruneOtherVersionsKeepsOnlyGivenDir() throws Exception {
        installVersionManually("2.2.0", goodSha);
        installVersionManually("2.3.2", goodSha);
        installVersionManually("2.3.1", goodSha);

        provisioner(28, Long.MAX_VALUE, goodSha)
                .pruneOtherVersions(new File(root, "versions/2.3.2"));

        assertTrue(new File(root, "versions/2.3.2/bin/opencode").isFile());
        assertFalse(new File(root, "versions/2.2.0").exists());
        assertFalse(new File(root, "versions/2.3.1").exists());
    }

    @Test
    public void warmPathAfterInstallDoesNotTouchNetworkOrStaging() throws Exception {
        provisioner(28, Long.MAX_VALUE, goodSha).ensureInstalled();
        File[] before = root.listFiles();
        downloader.calls = 0;
        downloader.neverCalled = true;

        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY, r.outcome);
        assertEquals(0, downloader.calls);
        assertNotNull(before);
        File[] after = root.listFiles();
        assertNotNull(after);
        assertEquals(before.length, after.length);
    }

    // ---- helpers ----

    private void installVersionManually(String version, String sha) throws Exception {
        File dir = new File(root, "versions/" + version);
        assertTrue(new File(dir, "bin").mkdirs());
        assertTrue(new File(dir, "lib/opencode").mkdirs());
        writeText(new File(dir, "bin/opencode"), "FAKE-BINARY-" + version);
        writeText(new File(dir, "lib/opencode/libopencode-crhandler.so"), "FAKE-SHIM");
        new File(dir, "bin/opencode").setExecutable(true);
        writeText(new File(dir, "stamp.txt"), version + "\n" + sha + "\n");
    }

    private static byte[] buildZip(String[][] entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        ZipOutputStream zos = new ZipOutputStream(baos);
        try {
            for (String[] e : entries) {
                zos.putNextEntry(new ZipEntry(e[0]));
                zos.write(e[1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        } finally {
            zos.close();
        }
        return baos.toByteArray();
    }

    private static String sha256Hex(byte[] data) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        byte[] digest = md.digest(data);
        StringBuilder sb = new StringBuilder(digest.length * 2);
        for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static String readText(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static void writeText(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        Files.write(f.toPath(), text.getBytes(StandardCharsets.UTF_8));
    }

    private static void assertNoFileNamed(File dir, String name) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File kid : kids) {
            if (kid.getName().equals(name)) {
                throw new AssertionError("unexpected file escaped: " + kid);
            }
            if (kid.isDirectory()) assertNoFileNamed(kid, name);
        }
    }

    // Referenced to keep imports honest for potential future use.
    @SuppressWarnings("unused")
    private static final List<String> UNUSED = Arrays.asList();
    @SuppressWarnings("unused")
    private static final Path UNUSED_PATH = null;
}
