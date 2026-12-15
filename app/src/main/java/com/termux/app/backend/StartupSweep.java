package com.termux.app.backend;

import android.system.Os;
import android.system.OsConstants;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Finds stale Samura-owned child processes (left behind when Android
 * kills the app process) and kills them TERM-then-KILL via
 * {@link Os#kill}. Matching is on samura's provisioned binary path
 * (argv[0] exactly {@code <runtimeRoot>/versions/<ver>/bin/opencode}):
 * stock Termux processes never match, and a mere mention of the path
 * in another process's arguments never matches either.
 */
public final class StartupSweep {

    public interface Killer {
        void kill(int pid, boolean force);
    }

    private static final Killer OS_KILLER = new Killer() {
        @Override
        public void kill(int pid, boolean force) {
            try {
                Os.kill(pid, force ? OsConstants.SIGKILL : OsConstants.SIGTERM);
            } catch (Exception ignored) {
            }
        }
    };

    private StartupSweep() {
    }

    /**
     * True iff argv[0] is exactly a provisioned samura binary:
     * {@code <runtimeRoot>/versions/<version>/bin/opencode} with a single
     * non-empty, non-traversal version segment. A mention of the path in
     * later arguments (e.g. {@code grep <path>}) never matches.
     */
    public static boolean isProvisionedCmdline(String cmdline, String runtimeRoot) {
        if (cmdline == null || runtimeRoot == null) return false;
        String base = runtimeRoot.endsWith("/")
            ? runtimeRoot.substring(0, runtimeRoot.length() - 1) : runtimeRoot;
        String prefix = base + "/versions/";
        String[] tokens = cmdline.split("[\\s\\u0000]+");
        if (tokens.length == 0) return false;
        String argv0 = tokens[0];
        if (!argv0.startsWith(prefix)) return false;
        String rest = argv0.substring(prefix.length());
        String suffix = "/bin/opencode";
        if (!rest.endsWith(suffix)) return false;
        String version = rest.substring(0, rest.length() - suffix.length());
        if (version.isEmpty() || version.contains("/") || version.contains("\\")
                || version.equals("..") || version.equals(".")) {
            return false;
        }
        return true;
    }

    public static List<Integer> findStaleProvisioned(File procRoot, String runtimeRoot,
                                                     int selfPid) {
        final String base = runtimeRoot;
        return findStaleMatching(procRoot, selfPid, new Predicate<String>() {
            @Override public boolean test(String cmdline) {
                return isProvisionedCmdline(cmdline, base);
            }
        });
    }

    /** Kills stale provisioned matches TERM-then-KILL; returns first-pass count. */
    public static int sweepProvisioned(File procRoot, String runtimeRoot, int selfPid) {
        return sweepProvisioned(procRoot, runtimeRoot, selfPid, OS_KILLER);
    }

    public static int sweepProvisioned(File procRoot, String runtimeRoot, int selfPid,
                                       Killer killer) {
        List<Integer> stale = findStaleProvisioned(procRoot, runtimeRoot, selfPid);
        for (Integer pid : stale) killer.kill(pid, false);
        for (Integer pid : findStaleProvisioned(procRoot, runtimeRoot, selfPid)) {
            killer.kill(pid, true);
        }
        return stale.size();
    }

    public static List<Integer> findStaleMatching(File procRoot, final int selfPid,
                                                  final Predicate<String> predicate) {
        List<Integer> found = new ArrayList<>();
        File[] entries = procRoot.listFiles();
        if (entries == null) return found;
        for (File entry : entries) {
            int pid;
            try {
                pid = Integer.parseInt(entry.getName());
            } catch (NumberFormatException notAProc) {
                continue;
            }
            if (pid == selfPid) continue;
            File cmdlineFile = new File(entry, "cmdline");
            if (!cmdlineFile.isFile()) continue;
            try {
                String cmdline = new String(Files.readAllBytes(cmdlineFile.toPath()),
                    StandardCharsets.UTF_8).replace('\u0000', ' ').trim();
                if (predicate.test(cmdline)) found.add(pid);
            } catch (IOException ignored) {
            }
        }
        return found;
    }

}
