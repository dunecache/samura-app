package com.termux.app.backend;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;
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

    /**
     * Fake honouring the partial-file contract: appends from the current
     * dest length, writes only half the payload on the first call, then
     * throws; later calls append the rest and succeed.
     */
    static final class FlakyDownloader implements BinaryProvisioner.Downloader {
        final byte[] payload;
        int calls;

        FlakyDownloader(byte[] payload) {
            this.payload = payload;
        }

        @Override
        public void download(String url, File dest,
                             BinaryProvisioner.ProgressListener progress)
                throws IOException {
            calls++;
            File parent = dest.getParentFile();
            if (parent != null) parent.mkdirs();
            long existing = dest.isFile() ? dest.length() : 0L;
            if (calls == 1) {
                int half = payload.length / 2;
                OutputStream out = new FileOutputStream(dest, true);
                try {
                    if (half > existing) {
                        out.write(payload, (int) existing,
                                half - (int) existing);
                    }
                    if (progress != null) {
                        progress.onProgress(half, payload.length);
                    }
                } finally {
                    out.close();
                }
                throw new IOException("simulated network drop");
            }
            OutputStream out = new FileOutputStream(dest, true);
            try {
                if (payload.length > existing) {
                    out.write(payload, (int) existing,
                            payload.length - (int) existing);
                }
                if (progress != null) {
                    progress.onProgress(payload.length, payload.length);
                }
            } finally {
                out.close();
            }
        }
    }

    static final class RecordingProgress implements BinaryProvisioner.ProgressListener {
        final List<Long> downloaded = new ArrayList<>();
        final List<Long> totals = new ArrayList<>();

        @Override public void onProgress(long downloadedBytes, long totalBytes) {
            downloaded.add(downloadedBytes);
            totals.add(totalBytes);
        }

        long lastDownloaded() {
            return downloaded.isEmpty() ? -1L
                    : downloaded.get(downloaded.size() - 1);
        }

        long lastTotal() {
            return totals.isEmpty() ? -1L : totals.get(totals.size() - 1);
        }
    }

    static final class RecordingProgressSink implements BinaryProvisioner.ProgressSink {
        final List<Long> downloaded = new ArrayList<>();
        final List<Long> totals = new ArrayList<>();

        @Override public void onProgress(long downloadedBytes, long totalBytes) {
            downloaded.add(downloadedBytes);
            totals.add(totalBytes);
        }

        long lastDownloaded() {
            return downloaded.isEmpty() ? -1L
                    : downloaded.get(downloaded.size() - 1);
        }

        long lastTotal() {
            return totals.isEmpty() ? -1L : totals.get(totals.size() - 1);
        }
    }

    static final class FakeConnection
            implements BinaryProvisioner.ResumableHttpDownloader.Connection {
        private final int status;
        private final long contentLength;
        private final String etag;
        private final String lastModified;
        private final InputStream body;

        FakeConnection(int status, long contentLength, String etag,
                       String lastModified, InputStream body) {
            this.status = status;
            this.contentLength = contentLength;
            this.etag = etag;
            this.lastModified = lastModified;
            this.body = body;
        }

        @Override public int statusCode() {
            return status;
        }

        @Override public long contentLength() {
            return contentLength;
        }

        @Override public String header(String name) {
            if ("ETag".equalsIgnoreCase(name)) return etag;
            if ("Last-Modified".equalsIgnoreCase(name)) return lastModified;
            return null;
        }

        @Override public InputStream body() throws IOException {
            return body;
        }

        @Override public void disconnect() {
        }
    }

    /** In-memory "server" honouring Range/If-Range like a real origin would. */
    static final class FakeConnectionFactory
            implements BinaryProvisioner.ResumableHttpDownloader.ConnectionFactory {
        byte[] data;
        String etag;
        String lastModified;
        boolean honorRange = true;
        int failAfterBytes = -1;
        int opens;
        long lastRangeStart = -1L;
        String lastValidator;
        int lastStatus = -1;

        FakeConnectionFactory(byte[] data, String etag, String lastModified) {
            this.data = data;
            this.etag = etag;
            this.lastModified = lastModified;
        }

        String currentValidator() {
            return etag != null && !etag.isEmpty() ? etag : lastModified;
        }

        @Override
        public BinaryProvisioner.ResumableHttpDownloader.Connection open(
                String url, long rangeStart, String ifRangeValidator)
                throws IOException {
            opens++;
            lastRangeStart = rangeStart;
            lastValidator = ifRangeValidator;

            int status;
            byte[] bodyBytes;
            long length;
            if (rangeStart <= 0L) {
                status = 200;
                bodyBytes = data;
                length = data.length;
            } else if (rangeStart >= data.length) {
                status = 416;
                bodyBytes = new byte[0];
                length = -1L;
            } else if (!honorRange) {
                status = 200;
                bodyBytes = data;
                length = data.length;
            } else if (ifRangeValidator != null && !ifRangeValidator.isEmpty()
                    && !ifRangeValidator.equals(currentValidator())) {
                status = 200;
                bodyBytes = data;
                length = data.length;
            } else {
                status = 206;
                bodyBytes = Arrays.copyOfRange(data, (int) rangeStart, data.length);
                length = bodyBytes.length;
            }
            lastStatus = status;

            InputStream body;
            if (failAfterBytes >= 0) {
                int failAfter = failAfterBytes;
                failAfterBytes = -1;
                body = new FailingInputStream(bodyBytes, failAfter);
            } else {
                body = new ByteArrayInputStream(bodyBytes);
            }
            return new FakeConnection(status, length, etag, lastModified, body);
        }
    }

    /** Delivers {@code failAfter} bytes, then throws instead of EOF. */
    static final class FailingInputStream extends InputStream {
        private final byte[] data;
        private final int failAfter;
        private int pos;
        private int delivered;

        FailingInputStream(byte[] data, int failAfter) {
            this.data = data;
            this.failAfter = failAfter;
        }

        @Override public int read() throws IOException {
            if (delivered >= failAfter) {
                throw new IOException("simulated mid-stream failure");
            }
            if (pos >= data.length) return -1;
            delivered++;
            return data[pos++] & 0xFF;
        }

        @Override public int read(byte[] b, int off, int len) throws IOException {
            if (b == null) throw new NullPointerException();
            if (off < 0 || len < 0 || len > b.length - off) {
                throw new IndexOutOfBoundsException();
            }
            if (len == 0) return 0;
            if (delivered >= failAfter) {
                throw new IOException("simulated mid-stream failure");
            }
            if (pos >= data.length) return -1;
            int n = Math.min(len,
                    Math.min(data.length - pos, failAfter - delivered));
            System.arraycopy(data, pos, b, off, n);
            pos += n;
            delivered += n;
            return n;
        }

        @Override public void close() throws IOException {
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

    private static final String DL_URL = "https://example.invalid/opencode.zip";
    private static final String DL_LAST_MODIFIED = "Mon, 01 Jan 2024 00:00:00 GMT";

    private BinaryProvisioner provisioner(int sdk, long freeBytes, String sha) {
        return provisioner(downloader, sdk, freeBytes, sha);
    }

    private BinaryProvisioner provisioner(BinaryProvisioner.Downloader dl,
                                          int sdk, long freeBytes, String sha) {
        return new BinaryProvisioner(root, "2.3.2",
                "https://example.invalid/opencode-2.3.2-aarch64.zip", sha,
                dl, sink, sdk, new LongSupplier() {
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
    public void checksumMismatchResultKindIsChecksum() throws Exception {
        // Corrupt download and no previous version to fall back to.
        downloader.payload = buildZip(
                new String[][]{
                        {"bin/opencode", "EVIL"},
                        {"lib/opencode/libopencode-crhandler.so", "EVIL-SHIM"}
                });
        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertNull(r.binary);
        assertEquals(BinaryProvisioner.Result.FailureKind.CHECKSUM, r.failureKind);
    }

    @Test
    public void downloadFailureResultKindIsDownload() throws Exception {
        downloader.failure = new IOException("network unreachable");
        BinaryProvisioner.Result r = provisioner(28, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertNull(r.binary);
        assertEquals(BinaryProvisioner.Result.FailureKind.DOWNLOAD, r.failureKind);
    }

    @Test
    public void sdkGateResultKindIsTerminal() throws Exception {
        downloader.neverCalled = true;
        BinaryProvisioner.Result r = provisioner(27, Long.MAX_VALUE, goodSha)
                .ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, r.outcome);
        assertNull(r.binary);
        assertEquals(BinaryProvisioner.Result.FailureKind.TERMINAL, r.failureKind);
    }

    @Test
    public void progressSinkReceivesCumulativeBytes() throws Exception {
        FlakyDownloader flaky = new FlakyDownloader(goodZip);
        BinaryProvisioner p = provisioner(flaky, 28, Long.MAX_VALUE, goodSha);
        RecordingProgressSink progressSink = new RecordingProgressSink();
        p.setProgressSink(progressSink);

        // First attempt reports half the payload, then drops.
        BinaryProvisioner.Result first = p.ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, first.outcome);
        assertEquals(goodZip.length / 2, progressSink.lastDownloaded());
        assertEquals(goodZip.length, progressSink.lastTotal());

        // Second attempt resumes/reports the cumulative total.
        BinaryProvisioner.Result second = p.ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY, second.outcome);
        assertEquals(goodZip.length, progressSink.lastDownloaded());
        assertEquals(goodZip.length, progressSink.lastTotal());
        assertTrue(progressSink.downloaded.get(0) <= progressSink.lastDownloaded());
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

    @Test
    public void provisionerDownloadFailureKeepsPartialAndResumesOnNextAttempt()
            throws Exception {
        FlakyDownloader flaky = new FlakyDownloader(goodZip);

        BinaryProvisioner.Result first =
                provisioner(flaky, 28, Long.MAX_VALUE, goodSha).ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.FAILED, first.outcome);
        assertNull(first.binary);
        assertEquals(1, flaky.calls);

        File part = new File(root, "staging-2.3.2/opencode.zip.part");
        assertTrue(part.isFile());
        assertEquals(goodZip.length / 2, part.length());
        assertFalse(new File(root, "versions/2.3.2/bin/opencode").exists());

        BinaryProvisioner.Result second =
                provisioner(flaky, 28, Long.MAX_VALUE, goodSha).ensureInstalled();
        assertEquals(BinaryProvisioner.Outcome.READY, second.outcome);
        assertEquals(2, flaky.calls);
        assertNotNull(second.binary);
        assertTrue(second.binary.isFile());
        assertTrue(second.binary.canExecute());
        assertEquals("FAKE-BINARY", readText(second.binary));
        assertFalse(new File(root, "staging-2.3.2").exists());
    }

    @Test
    public void resumable206AppendsAtRangeOffsetWithCumulativeProgress()
            throws Exception {
        byte[] data = bytes("0123456789abcdefghij");
        File dest = downloadDest();
        writeBytes(dest, Arrays.copyOf(data, 8));
        writeMeta(dest, DL_URL, "v1", DL_LAST_MODIFIED, data.length);

        FakeConnectionFactory factory =
                new FakeConnectionFactory(data, "v1", DL_LAST_MODIFIED);
        RecordingProgress progress = new RecordingProgress();
        new BinaryProvisioner.ResumableHttpDownloader(factory)
                .download(DL_URL, dest, progress);

        assertEquals(8L, factory.lastRangeStart);
        assertEquals("v1", factory.lastValidator);
        assertEquals(206, factory.lastStatus);
        assertTrue(Arrays.equals(data, Files.readAllBytes(dest.toPath())));
        assertFalse(progress.downloaded.isEmpty());
        assertTrue(progress.downloaded.get(0) > 8L);
        assertEquals(20L, progress.lastDownloaded());
        assertEquals(20L, progress.lastTotal());
        assertEquals("20", readMeta(dest).getProperty("total"));
    }

    @Test
    public void resumable200WhenRangeIgnoredTruncatesAndRewrites()
            throws Exception {
        byte[] data = bytes("0123456789abcdefghij");
        File dest = downloadDest();
        writeBytes(dest, bytes("XXXXXXXX"));
        writeMeta(dest, DL_URL, "v1", DL_LAST_MODIFIED, data.length);

        FakeConnectionFactory factory =
                new FakeConnectionFactory(data, "v1", DL_LAST_MODIFIED);
        factory.honorRange = false;
        RecordingProgress progress = new RecordingProgress();
        new BinaryProvisioner.ResumableHttpDownloader(factory)
                .download(DL_URL, dest, progress);

        assertEquals(8L, factory.lastRangeStart);
        assertEquals(200, factory.lastStatus);
        assertEquals(20L, dest.length());
        assertTrue(Arrays.equals(data, Files.readAllBytes(dest.toPath())));
        assertEquals(20L, progress.lastDownloaded());
    }

    @Test
    public void resumableChangedETagViaIfRangeRestartsFromScratch()
            throws Exception {
        byte[] oldData = new byte[20];
        Arrays.fill(oldData, (byte) 'B');
        byte[] newData = new byte[20];
        Arrays.fill(newData, (byte) 'A');

        File dest = downloadDest();
        writeBytes(dest, Arrays.copyOf(oldData, 8));
        writeMeta(dest, DL_URL, "old-etag", DL_LAST_MODIFIED, oldData.length);

        FakeConnectionFactory factory =
                new FakeConnectionFactory(newData, "new-etag", DL_LAST_MODIFIED);
        new BinaryProvisioner.ResumableHttpDownloader(factory)
                .download(DL_URL, dest, new RecordingProgress());

        assertEquals("old-etag", factory.lastValidator);
        assertEquals(200, factory.lastStatus);
        assertTrue(Arrays.equals(newData, Files.readAllBytes(dest.toPath())));
        assertEquals("new-etag", readMeta(dest).getProperty("etag"));
    }

    @Test
    public void resumable416WhenOffsetEqualsTotalIsAlreadyComplete()
            throws Exception {
        byte[] data = bytes("0123456789abcdefghij");
        File dest = downloadDest();
        writeBytes(dest, data);
        writeMeta(dest, DL_URL, "v1", DL_LAST_MODIFIED, data.length);

        FakeConnectionFactory factory =
                new FakeConnectionFactory(data, "v1", DL_LAST_MODIFIED);
        new BinaryProvisioner.ResumableHttpDownloader(factory)
                .download(DL_URL, dest, new RecordingProgress());

        assertEquals(1, factory.opens);
        assertEquals(20L, factory.lastRangeStart);
        assertEquals(416, factory.lastStatus);
        assertTrue(Arrays.equals(data, Files.readAllBytes(dest.toPath())));
        assertEquals("20", readMeta(dest).getProperty("total"));
    }

    @Test
    public void resumableMidStreamFailureKeepsPartialAndSidecarThenResumes()
            throws Exception {
        byte[] data = bytes("0123456789abcdefghij");
        File dest = downloadDest();

        FakeConnectionFactory factory =
                new FakeConnectionFactory(data, "v1", DL_LAST_MODIFIED);
        factory.failAfterBytes = 8;
        BinaryProvisioner.ResumableHttpDownloader dl =
                new BinaryProvisioner.ResumableHttpDownloader(factory);

        boolean thrown = false;
        try {
            dl.download(DL_URL, dest, new RecordingProgress());
        } catch (IOException expected) {
            thrown = true;
        }
        assertTrue(thrown);
        assertEquals(8L, dest.length());
        assertTrue(Arrays.equals(Arrays.copyOf(data, 8),
                Files.readAllBytes(dest.toPath())));

        Properties meta = readMeta(dest);
        assertEquals(DL_URL, meta.getProperty("url"));
        assertEquals("v1", meta.getProperty("etag"));
        assertEquals("20", meta.getProperty("total"));

        RecordingProgress secondProgress = new RecordingProgress();
        dl.download(DL_URL, dest, secondProgress);
        assertEquals(8L, factory.lastRangeStart);
        assertEquals(206, factory.lastStatus);
        assertTrue(Arrays.equals(data, Files.readAllBytes(dest.toPath())));
        assertEquals(20L, secondProgress.lastDownloaded());
    }

    @Test
    public void resumableSidecarUrlMismatchTruncatesAndRestarts() throws Exception {
        byte[] data = bytes("0123456789abcdefghij");
        File dest = downloadDest();
        writeBytes(dest, bytes("XXXXXXXX"));
        writeMeta(dest, "https://example.invalid/other.zip", "v1",
                DL_LAST_MODIFIED, 999L);

        FakeConnectionFactory factory =
                new FakeConnectionFactory(data, "v1", DL_LAST_MODIFIED);
        new BinaryProvisioner.ResumableHttpDownloader(factory)
                .download(DL_URL, dest, new RecordingProgress());

        assertEquals(0L, factory.lastRangeStart);
        assertNull(factory.lastValidator);
        assertTrue(Arrays.equals(data, Files.readAllBytes(dest.toPath())));
        assertEquals(DL_URL, readMeta(dest).getProperty("url"));
    }

    @Test
    public void resumable416WithOffsetBeyondTotalRetriesFromZero()
            throws Exception {
        byte[] data = bytes("0123456789");
        File dest = downloadDest();
        writeBytes(dest, bytes("0123456789ABCDE"));
        writeMeta(dest, DL_URL, "v1", DL_LAST_MODIFIED, data.length);

        FakeConnectionFactory factory =
                new FakeConnectionFactory(data, "v1", DL_LAST_MODIFIED);
        new BinaryProvisioner.ResumableHttpDownloader(factory)
                .download(DL_URL, dest, new RecordingProgress());

        assertEquals(2, factory.opens);
        assertEquals(0L, factory.lastRangeStart);
        assertEquals(10L, dest.length());
        assertTrue(Arrays.equals(data, Files.readAllBytes(dest.toPath())));
    }

    // ---- helpers ----

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private File downloadDest() {
        return new File(root, "download.bin");
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        File parent = f.getParentFile();
        if (parent != null) parent.mkdirs();
        OutputStream out = new FileOutputStream(f);
        try {
            out.write(data);
        } finally {
            out.close();
        }
    }

    private static void writeMeta(File dest, String url, String etag,
                                  String lastModified, long total)
            throws IOException {
        Properties props = new Properties();
        props.setProperty("url", url);
        props.setProperty("etag", etag);
        props.setProperty("lastModified", lastModified);
        props.setProperty("total", Long.toString(total));
        OutputStream out = new FileOutputStream(new File(dest.getPath() + ".meta"));
        try {
            props.store(out, null);
        } finally {
            out.close();
        }
    }

    private static Properties readMeta(File dest) throws IOException {
        Properties props = new Properties();
        InputStream in = new FileInputStream(new File(dest.getPath() + ".meta"));
        try {
            props.load(in);
        } finally {
            in.close();
        }
        return props;
    }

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
