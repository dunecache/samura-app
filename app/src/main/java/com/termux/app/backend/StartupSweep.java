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
 * kills the app process) by exact cmdline under samura's libexec dir,
 * and kills them TERM-then-KILL via {@link Os#kill}. Stock Termux
 * processes never match: matching is on samura's full prefix paths and
 * on the executable position (argv[0] or the proxy.py script argument),
 * not on any mere mention of the path in another process's arguments.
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

    public static boolean isSamuraCmdline(String cmdline, String libexecDir) {
        if (cmdline == null || libexecDir == null) return false;
        String base = libexecDir.endsWith("/") ? libexecDir.substring(0, libexecDir.length() - 1) : libexecDir;
        String[] tokens = cmdline.split("[\\s\\u0000]+");
        for (int i = 0; i < tokens.length; i++) {
            String token = tokens[i];
            if (i == 0 && token.startsWith(base + "/")) return true;
            if (i == 1 && (token.equals(base + "/proxy.py") || token.equals(base + "/proxy-watchdog.sh")
                || token.equals(base + "/opencode-v2-musl.bin"))) return true;
        }
        return false;
    }

    public static List<Integer> findStale(File procRoot, String libexecDir, int selfPid) {
        final String base = libexecDir;
        return findStaleMatching(procRoot, selfPid, new Predicate<String>() {
            @Override public boolean test(String cmdline) { return isSamuraCmdline(cmdline, base); }
        });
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

    /** Kills stale matches TERM-then-KILL; returns count signalled on first pass. */
    public static int sweep(File procRoot, String libexecDir, int selfPid) {
        return sweep(procRoot, libexecDir, selfPid, OS_KILLER);
    }

    public static int sweep(File procRoot, String libexecDir, int selfPid, Killer killer) {
        List<Integer> stale = findStale(procRoot, libexecDir, selfPid);
        for (Integer pid : stale) killer.kill(pid, false);
        for (Integer pid : findStale(procRoot, libexecDir, selfPid)) killer.kill(pid, true);
        return stale.size();
    }

    public static int sweepMatching(File procRoot, int selfPid,
                                    Predicate<String> predicate, Killer killer) {
        List<Integer> stale = findStaleMatching(procRoot, selfPid, predicate);
        for (Integer pid : stale) killer.kill(pid, false);
        for (Integer pid : findStaleMatching(procRoot, selfPid, predicate)) killer.kill(pid, true);
        return stale.size();
    }

    public static int sweepMatching(File procRoot, int selfPid, Predicate<String> predicate) {
        return sweepMatching(procRoot, selfPid, predicate, OS_KILLER);
    }
}
