package com.termux.app.backend;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.FileWriter;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class StartupSweepTest {

    private static final String LIBEXEC = "/data/data/dev.samura/files/usr/libexec/opencode";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void matchesSamuraCmdlinesOnly() {
        assertTrue(StartupSweep.isSamuraCmdline(
            LIBEXEC + "/opencode-v2-musl.bin acp", LIBEXEC));
        assertTrue(StartupSweep.isSamuraCmdline(
            "python3 " + LIBEXEC + "/proxy.py", LIBEXEC));
        assertFalse(StartupSweep.isSamuraCmdline(
            "/data/data/com.termux/files/usr/libexec/opencode/opencode-v2-musl.bin acp", LIBEXEC));
        assertFalse(StartupSweep.isSamuraCmdline(
            "/data/data/com.termux/files/usr/bin/bash -l", LIBEXEC));
        assertFalse(StartupSweep.isSamuraCmdline("sleep 300", LIBEXEC));
    }

    @Test
    public void mentionOfPathInArgsIsNotACmdlineMatch() {
        // grep mentioning the libexec dir must NOT be a kill candidate
        assertFalse(StartupSweep.isSamuraCmdline(
            "grep -r " + LIBEXEC + " /data/data/dev.samura/files/home", LIBEXEC));
        assertFalse(StartupSweep.isSamuraCmdline(
            "bash -c grep " + LIBEXEC + "/opencode-v2-musl.bin logcat", LIBEXEC));
        assertTrue(StartupSweep.isSamuraCmdline(
            "python3 " + LIBEXEC + "/proxy.py", LIBEXEC));
    }

    @Test
    public void sweepTermsThenKillsRemaining() throws Exception {
        File stale = new File(tmp.getRoot(), "4242");
        stale.mkdir();
        writeCmdline(stale, LIBEXEC + "/opencode-v2-musl.bin\0acp\0");
        java.util.List<String> signals = new java.util.ArrayList<>();
        StartupSweep.Killer killer = (pid, force) -> signals.add(pid + (force ? ":KILL" : ":TERM"));
        int killed = StartupSweep.sweep(tmp.getRoot(), LIBEXEC, -1, killer);
        assertEquals(1, killed);
        assertEquals(java.util.Arrays.asList("4242:TERM", "4242:KILL"), signals);
    }

    @Test
    public void findStaleExcludesSelfAndNonNumeric() throws Exception {
        File stale = new File(tmp.getRoot(), "1111");
        stale.mkdir();
        writeCmdline(stale, LIBEXEC + "/opencode-v2-musl.bin\0acp\0");
        File self = new File(tmp.getRoot(), "999999");
        self.mkdir();
        writeCmdline(self, LIBEXEC + "/proxy.py\0");
        File stray = new File(tmp.getRoot(), "2222");
        stray.mkdir();
        writeCmdline(stray, "sleep\0300\0");
        File notProc = new File(tmp.getRoot(), "self");
        notProc.mkdir();

        List<Integer> found = StartupSweep.findStale(tmp.getRoot(), LIBEXEC, 999999);
        assertEquals(1, found.size());
        assertEquals(Integer.valueOf(1111), found.get(0));
    }

    private void writeCmdline(File procDir, String cmdline) throws Exception {
        try (FileWriter w = new FileWriter(new File(procDir, "cmdline"))) {
            w.write(cmdline);
        }
    }
}
