package com.termux.app.backend;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Finds stale Samura-owned child processes (left behind when Android
 * kills the app process) by exact cmdline under samura's libexec dir.
 * Stock Termux processes with identical basenames never match, because
 * matching is on the full samura prefix path.
 */
public final class StartupSweep {

    private StartupSweep() {
    }

    public static boolean isSamuraCmdline(String cmdline, String libexecDir) {
        if (cmdline == null || libexecDir == null) return false;
        String prefix = libexecDir.endsWith("/") ? libexecDir : libexecDir + "/";
        for (String token : cmdline.split("[\\s\\u0000]+")) {
            if (token.startsWith(prefix)) return true;
        }
        return false;
    }

    public static List<Integer> findStale(File procRoot, String libexecDir, int selfPid) {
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
                if (isSamuraCmdline(cmdline, libexecDir)) found.add(pid);
            } catch (IOException ignored) {
            }
        }
        return found;
    }

    /** Kills stale samura children found under {@code procRoot}; returns count signalled. */
    public static int sweep(File procRoot, String libexecDir, int selfPid) {
        int killed = 0;
        for (Integer pid : findStale(procRoot, libexecDir, selfPid)) {
            try {
                Process p = new ProcessBuilder("kill", String.valueOf(pid)).start();
                if (p.waitFor() == 0) killed++;
            } catch (Exception ignored) {
            }
        }
        return killed;
    }
}
