package com.termux.app.backend;

import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ManagedProcessTest {

    private static String sh() {
        for (String cand : new String[]{"/bin/sh", "/system/bin/sh", "/usr/bin/sh"}) {
            if (new File(cand).canExecute()) return cand;
        }
        return "sh";
    }

    @Test
    public void streamsOutputAndAcceptsInput() throws Exception {
        List<String> out = new CopyOnWriteArrayList<>();
        List<String> err = new CopyOnWriteArrayList<>();
        ManagedProcess p = ManagedProcess.start(
            Arrays.asList(sh(), "-c", "echo from-out; echo from-err >&2; cat"),
            Collections.<String, String>emptyMap(), new File("."),
            out::add, err::add);
        try {
            p.writeLine("hello-stdin");
            long deadline = System.currentTimeMillis() + 10000;
            while (System.currentTimeMillis() < deadline
                && !(out.contains("from-out") && out.contains("hello-stdin") && err.contains("from-err"))) {
                Thread.sleep(50);
            }
            assertTrue(out.toString(), out.contains("from-out"));
            assertTrue(out.toString(), out.contains("hello-stdin"));
            assertTrue(err.toString(), err.contains("from-err"));
            assertTrue(p.isAlive());
        } finally {
            p.destroyGracefully(3000);
        }
        assertFalse(p.isAlive());
    }

    @Test
    public void startAttachedExposesStdoutStream() throws Exception {
        ManagedProcess p = ManagedProcess.startAttached(
            Arrays.asList(sh(), "-c", "cat"),
            Collections.<String, String>emptyMap(), new File("."),
            new ArrayList<String>()::add);
        try {
            p.writeLine("attached-hello");
            java.io.BufferedReader reader = new java.io.BufferedReader(
                new java.io.InputStreamReader(p.stdout(), java.nio.charset.StandardCharsets.UTF_8));
            p.stdout(); // stream must be readable line-wise
            String line = null;
            long deadline = System.currentTimeMillis() + 10000;
            java.io.BufferedReader polling = reader;
            while (System.currentTimeMillis() < deadline && line == null) {
                if (polling.ready()) line = polling.readLine();
                else Thread.sleep(50);
            }
            assertEquals("attached-hello", line);
        } finally {
            p.destroyGracefully(3000);
        }
    }

    @Test
    public void destroyGracefullyKillsStubbornChild() throws Exception {
        ManagedProcess p = ManagedProcess.start(
            Arrays.asList(sh(), "-c", "trap '' TERM; while true; do sleep 1; done"),
            Collections.<String, String>emptyMap(), new File("."),
            new ArrayList<String>()::add, new ArrayList<String>()::add);
        long start = System.currentTimeMillis();
        p.destroyGracefully(1000);
        long elapsed = System.currentTimeMillis() - start;
        assertFalse(p.isAlive());
        assertTrue("took " + elapsed + "ms", elapsed < 15000);
    }
}
