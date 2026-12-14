package com.termux.app.backend;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.function.LongSupplier;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Downloads, verifies, and extracts the pinned bionic OpenCode binary
 * into app-private storage at startup ({@code <runtimeRoot>/}), so the
 * backend spawns it from there with no musl/proxy side-stack.
 *
 * <p>On-disk layout:
 * <pre>
 *   &lt;runtimeRoot&gt;/versions/&lt;version&gt;/bin/opencode
 *   &lt;runtimeRoot&gt;/versions/&lt;version&gt;/lib/opencode/libopencode-crhandler.so
 *   &lt;runtimeRoot&gt;/versions/&lt;version&gt;/stamp.txt      (version + "\n" + zip SHA-256)
 *   &lt;runtimeRoot&gt;/current.txt                        (active version name)
 * </pre>
 * A new pin is downloaded to the deterministic
 * {@code staging-<version>/} dir inside the runtime root, as
 * {@code opencode.zip.part} (plus a {@code .meta} sidecar), so a failed
 * download can resume on the next attempt. It is SHA-256-verified before
 * extraction, extracted with zip-slip confinement, stamped, then renamed
 * into {@code versions/<version>/} before {@code current.txt} is swapped
 * (temp-file + rename). A failed update never touches a working previous
 * install: it is returned as-is.
 *
 * <p>Pure Java (no Android/View dependencies) so it is JVM-testable like
 * the other backend classes; the downloader, SDK level, and free-space
 * probe are injected seams (fakes in tests, real wiring in production).
 */
public final class BinaryProvisioner implements SamuraBackend.BinaryPort {

    /** Hope's bionic binary requires Android API 28+. */
    public static final int MIN_SDK = 28;

    /** Zip (~83 MB) + extracted tree (~332 MB) + slack. */
    public static final long MIN_FREE_BYTES = 600L * 1024L * 1024L;

    /** Sanity bound on the extracted tree; anything larger is rejected. */
    public static final long MAX_EXTRACTED_BYTES = 1024L * 1024L * 1024L;

    private static final int MAX_ENTRIES = 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS = 60_000;

    public static final String BINARY_REL_PATH = "bin/opencode";
    public static final String SHIM_REL_PATH = "lib/opencode/libopencode-crhandler.so";

    /** Receives coarse human-readable progress (wired to BackendListener.onStatus). */
    public interface StatusSink {
        void onStatus(String status);
    }

    /** Progress callback for downloads; {@code totalBytes} is -1 when unknown. */
    public interface ProgressListener {
        void onProgress(long downloadedBytes, long totalBytes);
    }

    /**
     * Structured cumulative-byte progress sink, additionally fed from the
     * internal download progress listener (production wires this to
     * {@code ProvisioningState.downloadProgress}). {@code total} is -1
     * when unknown.
     */
    public interface ProgressSink {
        void onProgress(long downloaded, long total);
    }

    /** Fetches {@code url} into {@code dest}, reporting coarse progress. */
    public interface Downloader {
        void download(String url, File dest, ProgressListener progress) throws IOException;
    }

    public enum Outcome {
        /** The pinned version is installed and verified. */
        READY,
        /** The pin could not be installed; a previous usable version is returned. */
        READY_PREVIOUS_VERSION,
        /** Nothing usable is installed. */
        FAILED
    }

    public static final class Result {
        /** Why an attempted install of the pin failed. */
        public enum FailureKind {
            /** No failure of the attempted install (READY), or unspecified. */
            NONE,
            /** The download itself failed (network/HTTP); partials resume. */
            DOWNLOAD,
            /** Downloaded bytes failed SHA-256 verification. */
            CHECKSUM,
            /** Extraction/install of verified bytes failed. */
            EXTRACT,
            /**
             * Terminal local conditions: SDK too old, insufficient free
             * space, or an invalid pin. Retrying re-runs the check, it
             * does not resume a download.
             */
            TERMINAL
        }

        public final Outcome outcome;
        /** Resolved binary, or null when {@link Outcome#FAILED}. */
        public final File binary;
        /** Version of {@link #binary}, or null when failed. */
        public final String version;
        public final String message;
        /**
         * Why the attempted install failed: {@link FailureKind#NONE} for
         * READY; for READY_PREVIOUS_VERSION it is the failed update's
         * kind (the returned previous binary is still usable).
         */
        public final FailureKind failureKind;

        Result(Outcome outcome, File binary, String version, String message,
               FailureKind failureKind) {
            this.outcome = outcome;
            this.binary = binary;
            this.version = version;
            this.message = message;
            this.failureKind = failureKind == null ? FailureKind.NONE : failureKind;
        }

        public boolean isReady() {
            return binary != null;
        }
    }

    /**
     * Resumable HttpURLConnection downloader. {@code dest} is the partial
     * file path: on entry it may hold bytes from a previous attempt, on
     * success it holds the complete file, and on {@link IOException} it
     * keeps whatever bytes were safely written. A {@code .meta} sidecar
     * next to it ({@code url}/{@code etag}/{@code lastModified}/
     * {@code total}) lets a later call resume with a {@code Range} request
     * guarded by {@code If-Range}.
     */
    public static final class ResumableHttpDownloader implements Downloader {

        /** Minimal connection seam so tests can fake HTTP without sockets. */
        public interface Connection {
            int statusCode();
            long contentLength();
            String header(String name);
            InputStream body() throws IOException;
            void disconnect();
        }

        /** Opens a GET for {@code url}, optionally ranged from {@code rangeStart}. */
        public interface ConnectionFactory {
            Connection open(String url, long rangeStart, String ifRangeValidator)
                    throws IOException;
        }

        private final ConnectionFactory factory;

        public ResumableHttpDownloader() {
            this(new HttpConnectionFactory());
        }

        public ResumableHttpDownloader(ConnectionFactory factory) {
            if (factory == null) {
                throw new IllegalArgumentException("factory == null");
            }
            this.factory = factory;
        }

        @Override
        public void download(String url, File dest, ProgressListener progress)
                throws IOException {
            File parent = dest.getParentFile();
            if (parent != null) parent.mkdirs();
            File metaFile = new File(dest.getPath() + ".meta");

            Meta meta = loadMeta(metaFile);
            long offset;
            if (meta == null || !url.equals(meta.url)) {
                // Missing/unreadable sidecar, or one for another URL: any
                // existing bytes cannot be trusted, so start fresh.
                truncate(dest);
                meta = new Meta(url, "", "", -1L);
                offset = 0L;
            } else {
                offset = dest.isFile() ? dest.length() : 0L;
            }

            boolean retriedAfter416 = false;
            while (true) {
                String validator = offset > 0L ? validatorOf(meta) : null;
                Connection conn = factory.open(url, offset, validator);
                try {
                    int code = conn.statusCode();
                    if (code == 416) {
                        if (meta.total >= 0L && offset == meta.total) {
                            // We already hold every byte of the resource.
                            String etag = headerOr(conn, "ETag", meta.etag);
                            String lastModified = headerOr(conn,
                                    "Last-Modified", meta.lastModified);
                            meta = new Meta(url, etag, lastModified, meta.total);
                            persistMeta(metaFile, meta);
                            if (progress != null) {
                                progress.onProgress(offset, meta.total);
                            }
                            return;
                        }
                        if (retriedAfter416) {
                            throw new IOException("HTTP 416 for " + url);
                        }
                        // The partial is not a usable prefix (e.g. longer
                        // than the resource): drop it and retry once from 0.
                        truncate(dest);
                        meta = new Meta(url, "", "", -1L);
                        offset = 0L;
                        retriedAfter416 = true;
                        continue;
                    }
                    if (code != 200 && code != 206) {
                        // Partial on disk (if any) stays put for a later resume.
                        throw new IOException("HTTP " + code + " for " + url);
                    }

                    boolean append = code == 206 && offset > 0L;
                    long offsetBefore = append ? offset : 0L;
                    long contentLength = conn.contentLength();
                    long total;
                    String etag;
                    String lastModified;
                    if (code == 206) {
                        total = contentLength >= 0L
                                ? offset + contentLength : meta.total;
                        etag = headerOr(conn, "ETag", meta.etag);
                        lastModified = headerOr(conn, "Last-Modified",
                                meta.lastModified);
                    } else {
                        // 200: the Range was ignored (or the resource
                        // changed under If-Range); rewrite from scratch.
                        total = contentLength;
                        etag = headerOr(conn, "ETag", "");
                        lastModified = headerOr(conn, "Last-Modified", "");
                    }
                    meta = new Meta(url, etag, lastModified, total);
                    // Persist once the headers are known, so a mid-stream
                    // failure leaves a resumable sidecar behind.
                    persistMeta(metaFile, meta);

                    long written = streamToFile(conn, dest, append,
                            offsetBefore, total, progress, meta, metaFile, url);

                    long finalLength = dest.isFile()
                            ? dest.length() : offsetBefore + written;
                    if (total >= 0L && finalLength != total) {
                        IOException incomplete = new IOException(
                                "incomplete download: expected " + total
                                        + " bytes, got " + finalLength
                                        + " for " + url);
                        try {
                            persistMeta(metaFile, meta);
                        } catch (IOException persistError) {
                            incomplete.addSuppressed(persistError);
                        }
                        throw incomplete;
                    }
                    persistMeta(metaFile, meta);
                    return;
                } finally {
                    try {
                        conn.disconnect();
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }

        /**
         * Copies the body to {@code dest} (appending when resuming),
         * reporting cumulative progress. On {@link IOException} the sidecar
         * is (re-)persisted before the failure propagates, so a later call
         * can resume from the bytes that made it to disk.
         */
        private long streamToFile(Connection conn, File dest, boolean append,
                                  long offsetBefore, long total,
                                  ProgressListener progress, Meta meta,
                                  File metaFile, String url)
                throws IOException {
            long written = 0L;
            InputStream in = null;
            OutputStream out = null;
            IOException failure = null;
            try {
                // Open (and, when not appending, truncate) dest first so a
                // 200 rewrite is already a fresh file even if body() fails.
                out = new BufferedOutputStream(new FileOutputStream(dest, append));
                in = conn.body();
                if (in == null) {
                    throw new IOException("no body for " + url);
                }
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    written += n;
                    if (progress != null) {
                        progress.onProgress(offsetBefore + written,
                                total >= 0L ? total : -1L);
                    }
                }
            } catch (IOException e) {
                failure = e;
            } finally {
                if (out != null) {
                    try {
                        out.close();
                    } catch (IOException closeError) {
                        if (failure == null) {
                            failure = closeError;
                        } else {
                            failure.addSuppressed(closeError);
                        }
                    }
                }
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException closeError) {
                        if (failure == null) {
                            failure = closeError;
                        } else {
                            failure.addSuppressed(closeError);
                        }
                    }
                }
            }
            if (failure != null) {
                try {
                    persistMeta(metaFile, meta);
                } catch (IOException persistError) {
                    failure.addSuppressed(persistError);
                }
                throw failure;
            }
            return written;
        }

        private static String validatorOf(Meta meta) {
            if (meta.etag != null && !meta.etag.isEmpty()) return meta.etag;
            if (meta.lastModified != null && !meta.lastModified.isEmpty()) {
                return meta.lastModified;
            }
            return null;
        }

        private static String headerOr(Connection conn, String name, String fallback) {
            String value = conn.header(name);
            return value != null ? value : fallback;
        }

        private static void truncate(File f) throws IOException {
            File parent = f.getParentFile();
            if (parent != null) parent.mkdirs();
            new FileOutputStream(f, false).close();
        }

        private static final class Meta {
            final String url;
            final String etag;
            final String lastModified;
            final long total;

            Meta(String url, String etag, String lastModified, long total) {
                this.url = url;
                this.etag = etag == null ? "" : etag;
                this.lastModified = lastModified == null ? "" : lastModified;
                this.total = total;
            }
        }

        private static Meta loadMeta(File metaFile) {
            if (metaFile == null || !metaFile.isFile()) return null;
            Properties props = new Properties();
            InputStream in = null;
            try {
                in = new FileInputStream(metaFile);
                props.load(in);
            } catch (IOException e) {
                return null;
            } catch (RuntimeException e) {
                return null;
            } finally {
                if (in != null) {
                    try {
                        in.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            String url = props.getProperty("url");
            if (url == null) return null;
            long total = -1L;
            String totalText = props.getProperty("total");
            if (totalText != null) {
                try {
                    total = Long.parseLong(totalText.trim());
                } catch (NumberFormatException ignored) {
                    total = -1L;
                }
            }
            return new Meta(url,
                    props.getProperty("etag", ""),
                    props.getProperty("lastModified", ""),
                    total);
        }

        private static void persistMeta(File metaFile, Meta meta)
                throws IOException {
            Properties props = new Properties();
            props.setProperty("url", meta.url);
            props.setProperty("etag", meta.etag);
            props.setProperty("lastModified", meta.lastModified);
            props.setProperty("total", Long.toString(meta.total));
            File parent = metaFile.getParentFile();
            if (parent != null) parent.mkdirs();
            OutputStream out = new FileOutputStream(metaFile);
            try {
                props.store(out, null);
            } finally {
                out.close();
            }
        }

        /** Production factory: HttpURLConnection with timeouts and redirects. */
        private static final class HttpConnectionFactory implements ConnectionFactory {
            @Override
            public Connection open(String url, long rangeStart,
                                   String ifRangeValidator) throws IOException {
                HttpURLConnection conn =
                        (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
                conn.setReadTimeout(READ_TIMEOUT_MS);
                conn.setInstanceFollowRedirects(true);
                conn.setRequestMethod("GET");
                if (rangeStart > 0L) {
                    conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
                    if (ifRangeValidator != null && !ifRangeValidator.isEmpty()) {
                        conn.setRequestProperty("If-Range", ifRangeValidator);
                    }
                }
                int code = conn.getResponseCode();
                long length = conn.getContentLengthLong();
                return new HttpConnection(conn, code, length);
            }
        }

        private static final class HttpConnection implements Connection {
            private final HttpURLConnection conn;
            private final int code;
            private final long length;

            HttpConnection(HttpURLConnection conn, int code, long length) {
                this.conn = conn;
                this.code = code;
                this.length = length;
            }

            @Override public int statusCode() {
                return code;
            }

            @Override public long contentLength() {
                return length;
            }

            @Override public String header(String name) {
                return conn.getHeaderField(name);
            }

            @Override public InputStream body() throws IOException {
                return conn.getInputStream();
            }

            @Override public void disconnect() {
                conn.disconnect();
            }
        }
    }

    private static final StatusSink NOOP_SINK = new StatusSink() {
        @Override public void onStatus(String status) { }
    };

    private final File runtimeRoot;
    private final String version;
    private final String downloadUrl;
    private final String expectedSha256Hex;
    private final Downloader downloader;
    private final StatusSink statusSink;
    private volatile ProgressSink progressSink;
    private final int sdkInt;
    private final LongSupplier freeBytesSupplier;

    /**
     * Test/fake seam constructor: every collaborator is injected.
     * {@code freeBytesSupplier} may be null (gate skipped).
     */
    public BinaryProvisioner(File runtimeRoot, String version, String downloadUrl,
                             String expectedSha256Hex, Downloader downloader,
                             StatusSink statusSink, int sdkInt,
                             LongSupplier freeBytesSupplier) {
        if (runtimeRoot == null) {
            throw new IllegalArgumentException("runtimeRoot == null");
        }
        if (version == null || version.trim().isEmpty()
                || version.contains("/") || version.contains("\\")
                || version.contains("..")) {
            throw new IllegalArgumentException("bad version: " + version);
        }
        if (downloadUrl == null || downloadUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("downloadUrl empty");
        }
        if (expectedSha256Hex == null || expectedSha256Hex.trim().isEmpty()) {
            throw new IllegalArgumentException("expectedSha256Hex empty");
        }
        if (downloader == null) {
            throw new IllegalArgumentException("downloader == null");
        }
        this.runtimeRoot = runtimeRoot;
        this.version = version.trim();
        this.downloadUrl = downloadUrl;
        this.expectedSha256Hex =
                expectedSha256Hex.trim().toLowerCase(Locale.ENGLISH);
        this.downloader = downloader;
        this.statusSink = statusSink == null ? NOOP_SINK : statusSink;
        this.sdkInt = sdkInt;
        this.freeBytesSupplier = freeBytesSupplier;
    }

    /**
     * Production constructor: resumable HttpURLConnection downloader,
     * statuses forwarded to the backend listener. The caller supplies the
     * SDK level and a free-space probe (e.g. StatFs usable bytes) because
     * this class stays free of Android dependencies.
     */
    public BinaryProvisioner(File runtimeRoot, String version, String downloadUrl,
                             String expectedSha256Hex, final BackendListener listener,
                             int sdkInt, LongSupplier freeBytesSupplier) {
        this(runtimeRoot, version, downloadUrl, expectedSha256Hex,
                new ResumableHttpDownloader(),
                new StatusSink() {
                    @Override public void onStatus(String status) {
                        if (listener != null) listener.onStatus(status);
                    }
                },
                sdkInt, freeBytesSupplier);
    }

    /** Sets the structured progress sink; null disables it. */
    public void setProgressSink(ProgressSink sink) {
        progressSink = sink;
    }

    @Override
    public File runtimeRoot() {
        return runtimeRoot;
    }

    /** Directory holding one installed version ({@code versions/<version>/}). */
    public File versionDirFor(File binary) {
        if (binary == null) return null;
        File binDir = binary.getParentFile();
        return binDir == null ? null : binDir.getParentFile();
    }

    /**
     * The pinned binary if it is already installed and verified
     * (current.txt names the pin, stamp matches version + SHA-256,
     * binary and shim exist, binary is executable). No network.
     */
    public File installedBinaryIfCurrent() {
        String current = readCurrentVersion();
        if (current == null || !current.equals(version)) return null;
        return usableBinary(versionDir(version), true);
    }

    /**
     * Deletes every version dir under {@code versions/} except
     * {@code keepVersionDir} (must be a direct child of it). Best
     * effort: intended to run after a successful spawn/initialize.
     */
    public synchronized void pruneOtherVersions(File keepVersionDir) {
        if (keepVersionDir == null) return;
        File versions = versionsDir();
        File[] kids = versions.listFiles();
        if (kids == null) return;
        String keepPath;
        try {
            keepPath = keepVersionDir.getCanonicalPath();
        } catch (IOException e) {
            return;
        }
        for (File kid : kids) {
            if (!kid.isDirectory()) continue;
            try {
                if (kid.getCanonicalPath().equals(keepPath)) continue;
            } catch (IOException e) {
                continue;
            }
            deleteRecursive(kid);
        }
    }

    /**
     * Ensures the pinned binary is installed (downloading only when the
     * warm stamp check misses). On any install failure a previous usable
     * version is returned untouched; {@code current.txt} is only swapped
     * after the new pin is fully verified.
     */
    public synchronized Result ensureInstalled() {
        if (!runtimeRoot.isDirectory()) {
            runtimeRoot.mkdirs();
        }
        cleanStagingDebris();

        if (sdkInt < MIN_SDK) {
            String msg = "opencode requires Android API " + MIN_SDK
                    + " or newer (found " + sdkInt + ")";
            status(msg);
            return new Result(Outcome.FAILED, null, null, msg,
                    Result.FailureKind.TERMINAL);
        }

        File warm = installedBinaryIfCurrent();
        if (warm != null) {
            return new Result(Outcome.READY, warm, version,
                    "opencode " + version + " already installed",
                    Result.FailureKind.NONE);
        }

        if (freeBytesSupplier != null) {
            long free = -1;
            try {
                free = freeBytesSupplier.getAsLong();
            } catch (RuntimeException ignored) {
            }
            if (free >= 0 && free < MIN_FREE_BYTES) {
                status("not enough free space for opencode download: need "
                        + (MIN_FREE_BYTES / (1024 * 1024)) + " MB, have "
                        + (free / (1024 * 1024)) + " MB");
                return fallbackOrFail("insufficient free space",
                        Result.FailureKind.TERMINAL);
            }
        }

        if (!isHex64(expectedSha256Hex)) {
            status("opencode download checksum is not configured");
            return fallbackOrFail("checksum not configured",
                    Result.FailureKind.TERMINAL);
        }

        if (!versionsDir().isDirectory()) {
            versionsDir().mkdirs();
        }
        File stagingDir = deterministicStagingDir();
        if (!stagingDir.mkdirs() && !stagingDir.isDirectory()) {
            status("opencode install failed: cannot create staging dir");
            return fallbackOrFail("cannot create staging dir",
                    Result.FailureKind.EXTRACT);
        }
        File payloadDir = new File(stagingDir, "payload");
        File zipPartFile = new File(stagingDir, "opencode.zip.part");

        status("downloading opencode " + version + " ...");
        try {
            downloader.download(downloadUrl, zipPartFile, progressListener());
        } catch (IOException e) {
            // Keep the staging dir and its partial (+ sidecar) so the
            // next attempt resumes instead of restarting from zero.
            status("opencode download failed: " + e.getMessage());
            return fallbackOrFail("download failed: " + e.getMessage(),
                    Result.FailureKind.DOWNLOAD);
        }

        String actualSha;
        try {
            actualSha = sha256HexOf(zipPartFile);
        } catch (IOException e) {
            status("opencode download failed: " + e.getMessage());
            deleteRecursive(stagingDir);
            return fallbackOrFail("download unreadable: " + e.getMessage(),
                    Result.FailureKind.DOWNLOAD);
        }
        if (!actualSha.equals(expectedSha256Hex)) {
            status("opencode download checksum mismatch");
            deleteRecursive(stagingDir);
            return fallbackOrFail("checksum mismatch",
                    Result.FailureKind.CHECKSUM);
        }
        status("opencode " + version + " download verified");

        try {
            extractZip(zipPartFile, payloadDir);
        } catch (IOException e) {
            status("opencode extract failed: " + e.getMessage());
            deleteRecursive(stagingDir);
            return fallbackOrFail("extract failed: " + e.getMessage(),
                    Result.FailureKind.EXTRACT);
        }

        File binary = new File(payloadDir, BINARY_REL_PATH);
        File shim = new File(payloadDir, SHIM_REL_PATH);
        if (!binary.isFile() || !shim.isFile()) {
            status("opencode extract failed: missing " + BINARY_REL_PATH
                    + " or " + SHIM_REL_PATH);
            deleteRecursive(stagingDir);
            return fallbackOrFail("extracted layout incomplete",
                    Result.FailureKind.EXTRACT);
        }
        // Zip entry modes do not survive ZipInputStream; set explicitly.
        binary.setExecutable(true);
        binary.setReadable(true);
        if (!binary.canExecute()) {
            status("opencode extract failed: binary is not executable");
            deleteRecursive(stagingDir);
            return fallbackOrFail("binary not executable",
                    Result.FailureKind.EXTRACT);
        }

        try {
            writeText(new File(payloadDir, "stamp.txt"),
                    version + "\n" + expectedSha256Hex + "\n");
            File targetDir = versionDir(version);
            if (targetDir.exists()) {
                deleteRecursive(targetDir);
            }
            moveDirectory(payloadDir, targetDir);
            writeCurrentVersion(version);
        } catch (IOException e) {
            status("opencode install failed: " + e.getMessage());
            deleteRecursive(stagingDir);
            return fallbackOrFail("install failed: " + e.getMessage(),
                    Result.FailureKind.EXTRACT);
        }

        deleteRecursive(stagingDir);
        File installed = new File(versionDir(version), BINARY_REL_PATH);
        status("opencode " + version + " installed");
        return new Result(Outcome.READY, installed, version,
                "opencode " + version + " installed",
                Result.FailureKind.NONE);
    }

    private ProgressListener progressListener() {
        return new ProgressListener() {
            private int lastStep = -1;
            private boolean unknownEmitted;

            @Override public void onProgress(long downloaded, long total) {
                ProgressSink sink = progressSink;
                if (sink != null) {
                    try {
                        sink.onProgress(downloaded, total);
                    } catch (RuntimeException ignored) {
                        // Callback isolation: a throwing sink must never
                        // break provisioning (mirrors status()).
                    }
                }
                if (total <= 0) {
                    if (!unknownEmitted) {
                        unknownEmitted = true;
                        status("downloading opencode " + version + " ...");
                    }
                    return;
                }
                int pct = (int) Math.min(100, downloaded * 100L / total);
                int step = pct / 10 * 10;
                if (step > lastStep) {
                    lastStep = step;
                    status("downloading opencode " + version + ": " + step + "%");
                }
            }
        };
    }

    /** Previous usable install, if any; current.txt's version wins. */
    private Result fallbackOrFail(String reason, Result.FailureKind failureKind) {
        File prev = findPreviousUsableBinary();
        if (prev != null) {
            String prevVersion = prev.getParentFile().getParentFile().getName();
            status("opencode update failed (" + reason
                    + "); using previous version " + prevVersion);
            return new Result(Outcome.READY_PREVIOUS_VERSION, prev, prevVersion,
                    "update failed: " + reason, failureKind);
        }
        return new Result(Outcome.FAILED, null, null, reason, failureKind);
    }

    private File findPreviousUsableBinary() {
        String current = readCurrentVersion();
        if (current != null) {
            File bin = usableBinary(versionDir(current), false);
            if (bin != null) return bin;
        }
        File[] kids = versionsDir().listFiles();
        if (kids == null) return null;
        File best = null;
        long bestMtime = Long.MIN_VALUE;
        for (File kid : kids) {
            if (!kid.isDirectory() || kid.getName().startsWith(".")) continue;
            File bin = usableBinary(kid, false);
            if (bin == null) continue;
            long mtime = bin.lastModified();
            if (best == null || mtime > bestMtime
                    || (mtime == bestMtime
                        && bin.getPath().compareTo(best.getPath()) > 0)) {
                best = bin;
                bestMtime = mtime;
            }
        }
        return best;
    }

    private File usableBinary(File versionDirectory, boolean requirePinnedStamp) {
        if (versionDirectory == null || !versionDirectory.isDirectory()) {
            return null;
        }
        File binary = new File(versionDirectory, BINARY_REL_PATH);
        File shim = new File(versionDirectory, SHIM_REL_PATH);
        if (!binary.isFile() || !shim.isFile() || !binary.canExecute()) {
            return null;
        }
        String[] stamp = readStamp(versionDirectory);
        if (stamp == null || !stamp[0].equals(versionDirectory.getName())) {
            return null;
        }
        if (requirePinnedStamp && !stamp[1].equalsIgnoreCase(expectedSha256Hex)) {
            return null;
        }
        return binary;
    }

    private void extractZip(File zipFile, File destDir) throws IOException {
        if (!destDir.isDirectory()) destDir.mkdirs();
        String destRoot = destDir.getCanonicalPath();
        ZipInputStream zin = new ZipInputStream(
                new BufferedInputStream(new FileInputStream(zipFile)));
        try {
            long totalWritten = 0;
            int entries = 0;
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                entries++;
                if (entries > MAX_ENTRIES) {
                    throw new IOException("too many zip entries");
                }
                String name = entry.getName();
                validateEntryName(name);
                File dest = new File(destDir, name);
                String destPath = dest.getCanonicalPath();
                if (!destPath.equals(destRoot)
                        && !destPath.startsWith(destRoot + File.separator)) {
                    throw new IOException("unsafe zip entry: " + name);
                }
                if (entry.isDirectory()) {
                    if (!dest.isDirectory() && !dest.mkdirs()) {
                        throw new IOException("cannot create dir for " + name);
                    }
                    continue;
                }
                File parent = dest.getParentFile();
                if (parent != null && !parent.isDirectory()) parent.mkdirs();
                OutputStream out =
                        new BufferedOutputStream(new FileOutputStream(dest));
                try {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = zin.read(buf)) != -1) {
                        out.write(buf, 0, n);
                        totalWritten += n;
                        if (totalWritten > MAX_EXTRACTED_BYTES) {
                            throw new IOException(
                                    "extracted size exceeds 1 GB cap");
                        }
                    }
                } finally {
                    out.close();
                }
            }
        } finally {
            zin.close();
        }
    }

    private static void validateEntryName(String name) throws IOException {
        if (name == null || name.isEmpty()
                || name.contains("\\")
                || name.startsWith("/")
                || (name.length() >= 2 && name.charAt(1) == ':'
                    && Character.isLetter(name.charAt(0)))) {
            throw new IOException("unsafe zip entry: " + name);
        }
        String[] parts = name.split("/");
        for (String part : parts) {
            if (part.equals("..") || part.equals(".")) {
                throw new IOException("unsafe zip entry: " + name);
            }
        }
        boolean allowed = name.startsWith("bin/")
                || name.equals("bin")
                || name.equals("lib/")
                || name.equals("lib/opencode")
                || name.equals("lib/opencode/")
                || name.startsWith("lib/opencode/");
        if (!allowed) {
            throw new IOException("unexpected zip entry: " + name);
        }
    }

    private void cleanStagingDebris() {
        File[] kids = runtimeRoot.listFiles();
        if (kids == null) return;
        String keepName = deterministicStagingDir().getName();
        for (File kid : kids) {
            if (kid.isDirectory() && kid.getName().startsWith("staging-")
                    && !kid.getName().equals(keepName)) {
                deleteRecursive(kid);
            }
        }
    }

    /**
     * The one staging dir that is allowed to survive between attempts:
     * it holds the resumable {@code opencode.zip.part} partial. Every
     * other {@code staging-*} dir is debris from an older scheme.
     */
    private File deterministicStagingDir() {
        return new File(runtimeRoot, "staging-" + version);
    }

    private File versionsDir() {
        return new File(runtimeRoot, "versions");
    }

    private File versionDir(String v) {
        return new File(versionsDir(), v);
    }

    private String readCurrentVersion() {
        List<String> lines = readLines(new File(runtimeRoot, "current.txt"));
        if (lines.isEmpty()) return null;
        String v = lines.get(0).trim();
        if (v.isEmpty() || v.contains("/") || v.contains("\\")
                || v.contains("..")) {
            return null;
        }
        return v;
    }

    private void writeCurrentVersion(String v) throws IOException {
        File tmp = new File(runtimeRoot,
                "current.txt.tmp-" + UUID.randomUUID().toString());
        try {
            writeText(tmp, v + "\n");
            File current = new File(runtimeRoot, "current.txt");
            if (!tmp.renameTo(current)) {
                if (current.exists()) current.delete();
                if (!tmp.renameTo(current)) {
                    throw new IOException("cannot write current.txt");
                }
            }
        } finally {
            if (tmp.exists()) tmp.delete();
        }
    }

    private static String[] readStamp(File versionDirectory) {
        List<String> lines = readLines(new File(versionDirectory, "stamp.txt"));
        if (lines.size() < 2) return null;
        String v = lines.get(0).trim();
        String s = lines.get(1).trim();
        if (v.isEmpty() || s.isEmpty()) return null;
        return new String[] { v, s };
    }

    private static List<String> readLines(File f) {
        List<String> lines = new ArrayList<>();
        if (f == null || !f.isFile()) return lines;
        BufferedReader r = null;
        try {
            r = new BufferedReader(new InputStreamReader(
                    new FileInputStream(f), StandardCharsets.UTF_8));
            String line;
            while ((line = r.readLine()) != null) {
                lines.add(line);
            }
        } catch (IOException ignored) {
        } finally {
            if (r != null) {
                try { r.close(); } catch (IOException ignored) { }
            }
        }
        return lines;
    }

    private static void writeText(File f, String text) throws IOException {
        File parent = f.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        OutputStream out = new FileOutputStream(f);
        try {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        } finally {
            out.close();
        }
    }

    private static void moveDirectory(File src, File dest) throws IOException {
        if (src.renameTo(dest)) return;
        copyRecursive(src, dest);
        deleteRecursive(src);
    }

    private static void copyRecursive(File src, File dest) throws IOException {
        if (src.isDirectory()) {
            if (!dest.isDirectory() && !dest.mkdirs()) {
                throw new IOException("cannot create " + dest);
            }
            File[] kids = src.listFiles();
            if (kids != null) {
                for (File kid : kids) {
                    copyRecursive(kid, new File(dest, kid.getName()));
                }
            }
            return;
        }
        InputStream in = new BufferedInputStream(new FileInputStream(src));
        try {
            OutputStream out =
                    new BufferedOutputStream(new FileOutputStream(dest));
            try {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            } finally {
                out.close();
            }
        } finally {
            in.close();
        }
        if (src.getName().equals("opencode")) dest.setExecutable(true);
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File kid : kids) deleteRecursive(kid);
            }
        }
        f.delete();
    }

    private static String sha256HexOf(File f) throws IOException {
        MessageDigest md = newSha256();
        InputStream in = new BufferedInputStream(new FileInputStream(f));
        try {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        } finally {
            in.close();
        }
        return toHex(md.digest());
    }

    private static MessageDigest newSha256() throws IOException {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 unavailable", e);
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    private static boolean isHex64(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean hex = (c >= '0' && c <= '9')
                    || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!hex) return false;
        }
        return true;
    }

    private void status(String s) {
        try {
            statusSink.onStatus(s);
        } catch (RuntimeException ignored) {
            // A throwing listener must never break provisioning.
        }
    }
}
