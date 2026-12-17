package com.termux.app.backend;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Pure policy helpers for the git-over-SSH key layout under {@code ~/.ssh}:
 * status, the marked config block, public key writes, and deletion.
 *
 * <p>{@link #writeText} is package-private so {@code SshKeygenProcess} can
 * stage and atomically move validated key material.
 */
public final class SshKeys {

    public static final String SSH_DIR = ".ssh";
    public static final String PRIVATE_NAME = "id_samura";
    public static final String PUBLIC_NAME = "id_samura.pub";
    public static final String CONFIG_NAME = "config";
    public static final String BEGIN_MARK = "# samura-git-ssh begin";
    public static final String END_MARK = "# samura-git-ssh end";

    public static final class Status {
        public final boolean present;
        public final String publicKey;
        public final String error;

        public Status(boolean present, String publicKey, String error) {
            this.present = present;
            this.publicKey = publicKey == null ? "" : publicKey;
            this.error = error == null ? "" : error;
        }
    }

    public static File sshDir(File homeDir) {
        return new File(homeDir, SSH_DIR);
    }

    public static File privateKey(File homeDir) {
        return new File(sshDir(homeDir), PRIVATE_NAME);
    }

    public static File publicKey(File homeDir) {
        return new File(sshDir(homeDir), PUBLIC_NAME);
    }

    public static File configFile(File homeDir) {
        return new File(sshDir(homeDir), CONFIG_NAME);
    }

    public static Status status(File homeDir) {
        if (homeDir == null) return new Status(false, "", "");
        File priv = privateKey(homeDir);
        if (!priv.isFile()) return new Status(false, "", "");
        String pub = "";
        File pubFile = publicKey(homeDir);
        if (pubFile.isFile()) {
            try {
                pub = new String(Files.readAllBytes(pubFile.toPath()),
                    StandardCharsets.UTF_8).trim();
            } catch (Exception ignored) {
            }
        }
        return new Status(true, pub, "");
    }

    public static String subline(Status status) {
        return status != null && status.present ? "Key ready" : "Not set up";
    }

    public static String configBlock() {
        return BEGIN_MARK + "\n"
            + "Host github.com gitlab.com\n"
            + "  IdentityFile ~/.ssh/" + PRIVATE_NAME + "\n"
            + "  IdentitiesOnly yes\n"
            + "  StrictHostKeyChecking accept-new\n"
            + END_MARK + "\n";
    }

    /**
     * Replaces the marked block when present (or appends one), preserving
     * every unrelated config line and adding at most one blank separator.
     */
    public static String mergeConfig(String existing) {
        String base = existing == null ? "" : existing;
        String block = configBlock();
        int begin = base.indexOf(BEGIN_MARK);
        if (begin >= 0) {
            int end = base.indexOf(END_MARK);
            int endLine;
            if (end > begin) {
                endLine = base.indexOf('\n', end);
                if (endLine < 0) endLine = base.length();
                else endLine++;
            } else {
                endLine = base.length();
            }
            return base.substring(0, begin) + block + base.substring(endLine);
        }
        if (!base.isEmpty() && !base.endsWith("\n")) base += "\n";
        if (!base.isEmpty() && !base.endsWith("\n\n")) base += "\n";
        return base + block;
    }

    /**
     * Removes the marked block and one preceding blank separator line,
     * leaving unrelated config lines untouched.
     */
    public static String removeConfigBlock(String existing) {
        String base = existing == null ? "" : existing;
        int begin = base.indexOf(BEGIN_MARK);
        if (begin < 0) return base;
        int end = base.indexOf(END_MARK);
        int endLine;
        if (end > begin) {
            endLine = base.indexOf('\n', end);
            if (endLine < 0) endLine = base.length();
            else endLine++;
        } else {
            endLine = base.length();
        }
        String before = base.substring(0, begin);
        String after = base.substring(endLine);
        if (before.endsWith("\n\n")) {
            before = before.substring(0, before.length() - 1);
        }
        return before + after;
    }

    public static boolean applyConfig(File homeDir) {
        if (homeDir == null) return false;
        File config = configFile(homeDir);
        return writeText(config, mergeConfig(readText(config)), true);
    }

    public static boolean removeConfig(File homeDir) {
        if (homeDir == null) return false;
        File config = configFile(homeDir);
        if (!config.isFile()) return true;
        String next = removeConfigBlock(readText(config));
        if (next.trim().isEmpty()) return config.delete();
        return writeText(config, next, true);
    }

    public static boolean writePublicKey(File homeDir, String publicKey) {
        if (homeDir == null || publicKey == null) return false;
        String trimmed = publicKey.trim();
        if (trimmed.isEmpty()) return false;
        return writeText(publicKey(homeDir), trimmed + "\n", false);
    }

    public static boolean delete(File homeDir) {
        if (homeDir == null) return false;
        boolean ok = true;
        File priv = privateKey(homeDir);
        if (priv.isFile() && !priv.delete()) ok = false;
        File pub = publicKey(homeDir);
        if (pub.isFile() && !pub.delete()) ok = false;
        File temp = new File(sshDir(homeDir), PRIVATE_NAME + ".import.tmp");
        if (temp.isFile() && !temp.delete()) ok = false;
        if (!removeConfig(homeDir)) ok = false;
        return ok;
    }

    static boolean writeText(File file, String text, boolean privateFile) {
        if (file == null || text == null) return false;
        try {
            File parent = file.getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return false;
            byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
            File tmp = parent == null
                ? new File(file.getName() + ".tmp")
                : new File(parent, file.getName() + ".tmp");
            Files.write(tmp.toPath(), bytes);
            if (privateFile) restrict(tmp);
            if (!tmp.renameTo(file)) {
                Files.write(file.toPath(), bytes);
                tmp.delete();
            }
            if (privateFile) restrict(file);
            else relax(file);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String readText(File file) {
        if (file == null || !file.isFile()) return "";
        try {
            return new String(Files.readAllBytes(file.toPath()),
                StandardCharsets.UTF_8);
        } catch (Exception e) {
            return "";
        }
    }

    private static void restrict(File file) {
        file.setReadable(false, false);
        file.setWritable(false, false);
        file.setExecutable(false, false);
        file.setReadable(true, true);
        file.setWritable(true, true);
    }

    private static void relax(File file) {
        file.setExecutable(false, false);
        file.setReadable(true, false);
        file.setWritable(true, true);
    }

    private SshKeys() {
    }
}
