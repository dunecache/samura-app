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
 * A new pin is downloaded to {@code staging-<unique>/} inside the runtime
 * root, SHA-256-verified before extraction, extracted with zip-slip
 * confinement, stamped, then renamed into {@code versions/<version>/}
 * before {@code current.txt} is swapped (temp-file + rename). A failed
 * update never touches a working previous install: it is returned as-is.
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
        public final Outcome outcome;
        /** Resolved binary, or null when {@link Outcome#FAILED}. */
        public final File binary;
        /** Version of {@link #binary}, or null when failed. */
        public final String version;
        public final String message;

        Result(Outcome outcome, File binary, String version, String message) {
            this.outcome = outcome;
            this.binary = binary;
            this.version = version;
            this.message = message;
        }

        public boolean isReady() {
            return binary != null;
        }
    }

    /** Production downloader: HttpURLConnection, timeouts, redirects. */
    public static final class HttpDownloader implements Downloader {
        @Override
        public void download(String url, File dest, ProgressListener progress)
                throws IOException {
            File parent = dest.getParentFile();
            if (parent != null) parent.mkdirs();
            HttpURLConnection conn =
                    (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            try {
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    throw new IOException("HTTP " + code + " for " + url);
                }
                long total = conn.getContentLengthLong();
                InputStream in = conn.getInputStream();
                try {
                    OutputStream out =
                            new BufferedOutputStream(new FileOutputStream(dest));
                    try {
                        byte[] buf = new byte[8192];
                        long done = 0;
                        int n;
                        while ((n = in.read(buf)) != -1) {
                            out.write(buf, 0, n);
                            done += n;
                            if (progress != null) {
                                progress.onProgress(done, total);
                            }
                        }
                    } finally {
                        out.close();
                    }
                } finally {
                    in.close();
                }
            } finally {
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
     * Production constructor: HttpURLConnection downloader, statuses
     * forwarded to the backend listener. The caller supplies the SDK
     * level and a free-space probe (e.g. StatFs usable bytes) because
     * this class stays free of Android dependencies.
     */
    public BinaryProvisioner(File runtimeRoot, String version, String downloadUrl,
                             String expectedSha256Hex, final BackendListener listener,
                             int sdkInt, LongSupplier freeBytesSupplier) {
        this(runtimeRoot, version, downloadUrl, expectedSha256Hex,
                new HttpDownloader(),
                new StatusSink() {
                    @Override public void onStatus(String status) {
                        if (listener != null) listener.onStatus(status);
                    }
                },
                sdkInt, freeBytesSupplier);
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
            return new Result(Outcome.FAILED, null, null, msg);
        }

        File warm = installedBinaryIfCurrent();
        if (warm != null) {
            return new Result(Outcome.READY, warm, version,
                    "opencode " + version + " already installed");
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
                return fallbackOrFail("insufficient free space");
            }
        }

        if (!isHex64(expectedSha256Hex)) {
            status("opencode download checksum is not configured");
            return fallbackOrFail("checksum not configured");
        }

        if (!versionsDir().isDirectory()) {
            versionsDir().mkdirs();
        }
        File stagingDir =
                new File(runtimeRoot, "staging-" + UUID.randomUUID().toString());
        if (!stagingDir.mkdirs()) {
            status("opencode install failed: cannot create staging dir");
            return fallbackOrFail("cannot create staging dir");
        }
        File payloadDir = new File(stagingDir, "payload");
        File zipFile = new File(stagingDir, "opencode.zip");

        status("downloading opencode " + version + " ...");
        try {
            downloader.download(downloadUrl, zipFile, progressListener());
        } catch (IOException e) {
            status("opencode download failed: " + e.getMessage());
            deleteRecursive(stagingDir);
            return fallbackOrFail("download failed: " + e.getMessage());
        }

        String actualSha;
        try {
            actualSha = sha256HexOf(zipFile);
        } catch (IOException e) {
            status("opencode download failed: " + e.getMessage());
            deleteRecursive(stagingDir);
            return fallbackOrFail("download unreadable: " + e.getMessage());
        }
        if (!actualSha.equals(expectedSha256Hex)) {
            status("opencode download checksum mismatch");
            deleteRecursive(stagingDir);
            return fallbackOrFail("checksum mismatch");
        }
        status("opencode " + version + " download verified");

        try {
            extractZip(zipFile, payloadDir);
        } catch (IOException e) {
            status("opencode extract failed: " + e.getMessage());
            deleteRecursive(stagingDir);
            return fallbackOrFail("extract failed: " + e.getMessage());
        }

        File binary = new File(payloadDir, BINARY_REL_PATH);
        File shim = new File(payloadDir, SHIM_REL_PATH);
        if (!binary.isFile() || !shim.isFile()) {
            status("opencode extract failed: missing " + BINARY_REL_PATH
                    + " or " + SHIM_REL_PATH);
            deleteRecursive(stagingDir);
            return fallbackOrFail("extracted layout incomplete");
        }
        // Zip entry modes do not survive ZipInputStream; set explicitly.
        binary.setExecutable(true);
        binary.setReadable(true);
        if (!binary.canExecute()) {
            status("opencode extract failed: binary is not executable");
            deleteRecursive(stagingDir);
            return fallbackOrFail("binary not executable");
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
            return fallbackOrFail("install failed: " + e.getMessage());
        }

        deleteRecursive(stagingDir);
        File installed = new File(versionDir(version), BINARY_REL_PATH);
        status("opencode " + version + " installed");
        return new Result(Outcome.READY, installed, version,
                "opencode " + version + " installed");
    }

    private ProgressListener progressListener() {
        return new ProgressListener() {
            private int lastStep = -1;
            private boolean unknownEmitted;

            @Override public void onProgress(long downloaded, long total) {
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
    private Result fallbackOrFail(String reason) {
        File prev = findPreviousUsableBinary();
        if (prev != null) {
            String prevVersion = prev.getParentFile().getParentFile().getName();
            status("opencode update failed (" + reason
                    + "); using previous version " + prevVersion);
            return new Result(Outcome.READY_PREVIOUS_VERSION, prev, prevVersion,
                    "update failed: " + reason);
        }
        return new Result(Outcome.FAILED, null, null, reason);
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
        for (File kid : kids) {
            if (kid.isDirectory() && kid.getName().startsWith("staging-")) {
                deleteRecursive(kid);
            }
        }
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
