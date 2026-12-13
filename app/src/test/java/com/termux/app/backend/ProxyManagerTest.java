package com.termux.app.backend;

import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.net.ServerSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ProxyManagerTest {

    private static String sleepBin() {
        for (String cand : new String[]{"/bin/sleep", "/system/bin/sleep", "/usr/bin/sleep"}) {
            if (new File(cand).canExecute()) return cand;
        }
        return "sleep";
    }

    private static int freePort() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }

    static final class FakeFactory implements ProxyManager.ProcessFactory {
        final List<List<String>> argvList = new CopyOnWriteArrayList<>();
        final List<Map<String, String>> envList = new CopyOnWriteArrayList<>();
        final List<ManagedProcess> spawned = new CopyOnWriteArrayList<>();
        volatile boolean wedgedFirst;
        private ServerSocket listener;

        @Override
        public ManagedProcess start(List<String> argv, Map<String, String> env, File cwd) throws IOException {
            boolean wedged = wedgedFirst && argvList.isEmpty();
            argvList.add(argv);
            envList.add(env);
            int port = Integer.parseInt(env.get("PROXY_PORT"));
            if (!wedged) listener = new ServerSocket(port);
            ManagedProcess p = ManagedProcess.start(
                java.util.Arrays.asList(sleepBin(), "30"), env, cwd, null, null);
            spawned.add(p);
            return p;
        }

        void close() throws IOException {
            if (listener != null) listener.close();
            for (ManagedProcess p : spawned) p.destroyGracefully(500);
        }
    }

    private EnvBuilder builder() {
        String home = "/data/data/dev.samura/files/home";
        return new EnvBuilder("/data/data/dev.samura/files/usr", home, home + "/tmp",
            "UTC", "en_US.UTF-8", "xterm-256color", "0.1.0", "/system",
            System.getenv("PATH") == null ? "/usr/bin:/bin" : System.getenv("PATH"));
    }

    @org.junit.Rule
    public TemporaryFolder tempHome = new TemporaryFolder();

    @Test
    public void spawnsProxyOnceWithCorrectEnvAndArgv() throws Exception {
        int port = freePort();
        FakeFactory factory = new FakeFactory();
        File prefix = tempHome.newFolder("usr");
        File home = tempHome.newFolder("home");
        ProxyManager pm = new ProxyManager(builder(), prefix, home, factory, port, () -> -1);
        try {
            assertFalse(pm.isPortOpen());
            assertTrue(pm.ensureRunning());
            assertTrue(pm.isPortOpen());
            assertEquals(1, factory.argvList.size());
            assertEquals("python3", factory.argvList.get(0).get(0));
            assertTrue(factory.argvList.get(0).get(1).endsWith("/libexec/opencode/proxy.py"));
            Map<String, String> env = factory.envList.get(0);
            assertEquals(String.valueOf(port), env.get("PROXY_PORT"));
            assertEquals("1", env.get("PROXY_DEBUG"));
            assertFalse(env.containsKey("HTTP_PROXY"));
            assertFalse(env.containsKey("LD_PRELOAD"));
            // second call is a no-op while listening
            assertTrue(pm.ensureRunning());
            assertEquals(1, factory.argvList.size());
        } finally {
            pm.stop();
            factory.close();
        }
    }

    @Test
    public void alienListenerOnPortIsNotAdoptedOrSpawnedOver() throws Exception {
        try (ServerSocket alien = new ServerSocket(0)) {
            int port = alien.getLocalPort();
            FakeFactory factory = new FakeFactory();
            File prefix = tempHome.newFolder("usr2");
            File home = tempHome.newFolder("home2");
            ProxyManager pm = new ProxyManager(builder(), prefix, home, factory, port, () -> -1);
            try {
                assertFalse(pm.ensureRunning());
                assertEquals(0, factory.argvList.size());
            } finally {
                pm.stop();
                factory.close();
            }
        }
    }

    @Test
    public void wedgedFirstChildIsDestroyedAndRespawned() throws Exception {
        int port = freePort();
        FakeFactory factory = new FakeFactory();
        factory.wedgedFirst = true;
        File prefix = tempHome.newFolder("usr3");
        File home = tempHome.newFolder("home3");
        ProxyManager pm = new ProxyManager(builder(), prefix, home, factory, port, () -> -1);
        try {
            assertTrue(pm.ensureRunning());
            assertEquals(2, factory.argvList.size());
            assertFalse("first wedged child must be destroyed", factory.spawned.get(0).isAlive());
        } finally {
            pm.stop();
            factory.close();
        }
    }
}
