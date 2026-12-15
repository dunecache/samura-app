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

    private static final String RUNTIME = "/data/data/dev.samura/files/opencode";

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void findStaleExcludesSelfAndNonNumeric() throws Exception {
        File stale = new File(tmp.getRoot(), "1111");
        stale.mkdir();
        writeCmdline(stale, RUNTIME + "/versions/2.3.2/bin/opencode\0acp\0");
        File self = new File(tmp.getRoot(), "999999");
        self.mkdir();
        writeCmdline(self, RUNTIME + "/versions/2.3.2/bin/opencode\0acp\0");
        File stray = new File(tmp.getRoot(), "2222");
        stray.mkdir();
        writeCmdline(stray, "sleep\0300\0");
        File notProc = new File(tmp.getRoot(), "self");
        notProc.mkdir();

        List<Integer> found = StartupSweep.findStaleProvisioned(tmp.getRoot(), RUNTIME, 999999);
        assertEquals(1, found.size());
        assertEquals(Integer.valueOf(1111), found.get(0));
    }

    @Test
    public void matchesProvisionedBinaryOnly() {
        assertTrue(StartupSweep.isProvisionedCmdline(
            RUNTIME + "/versions/2.3.2/bin/opencode acp", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            "/data/data/com.termux/files/usr/bin/opencode acp", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            "grep -r " + RUNTIME + "/versions/2.3.2/bin/opencode /tmp/log", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            RUNTIME + "/versions/../bin/opencode acp", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            RUNTIME + "/versions//bin/opencode acp", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            RUNTIME + "/staging-abc/bin/opencode acp", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            RUNTIME + "/versions/2.3.2/bin/opencode1 acp", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            RUNTIME + "/versions/2.3.2/lib/opencode/libopencode-crhandler.so", RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(null, RUNTIME));
        assertFalse(StartupSweep.isProvisionedCmdline(
            RUNTIME + "/versions/2.3.2/bin/opencode acp", null));
    }

    @Test
    public void sweepProvisionedTermsThenKillsRemaining() throws Exception {
        File stale = new File(tmp.getRoot(), "5150");
        stale.mkdir();
        writeCmdline(stale, RUNTIME + "/versions/2.3.2/bin/opencode\0acp\0");
        java.util.List<String> signals = new java.util.ArrayList<>();
        StartupSweep.Killer killer = (pid, force) -> signals.add(pid + (force ? ":KILL" : ":TERM"));
        int killed = StartupSweep.sweepProvisioned(tmp.getRoot(), RUNTIME, -1, killer);
        assertEquals(1, killed);
        assertEquals(java.util.Arrays.asList("5150:TERM", "5150:KILL"), signals);
    }

    private void writeCmdline(File procDir, String cmdline) throws Exception {
        try (FileWriter w = new FileWriter(new File(procDir, "cmdline"))) {
            w.write(cmdline);
        }
    }
}
