package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
public class SamuraBackendTest {

    static final class MemStore implements SessionRegistry.StringStore {
        final Map<String, String> map = new HashMap<>();
        @Override public String get(String key) { return map.get(key); }
        @Override public void put(String key, String value) { map.put(key, value); }
    }

    static final class RecordingProxy implements SamuraBackend.ProxyPort {
        final List<String> events;
        volatile boolean stopped;
        RecordingProxy(List<String> events) { this.events = events; }
        volatile boolean ensureResult = true;
        @Override public boolean ensureRunning() { events.add("proxy-ensure"); return ensureResult; }
        @Override public void startMonitor() { events.add("proxy-monitor"); }
        @Override public void stop() { stopped = true; }
        @Override public boolean isPortOpen() { return true; }
    }

    static final class RecordingListener implements BackendListener {
        final List<String> statuses = new CopyOnWriteArrayList<>();
        final List<JSONObject> updates = new CopyOnWriteArrayList<>();
        @Override public void onStatus(String status) { statuses.add(status); }
        @Override public void onUpdate(JSONObject params) { updates.add(params); }
        @Override public void onPermissionRequest(String requestId, String sessionId,
                                                  JSONArray options, JSONObject raw) { }
    }

    static final class FakeServer implements Runnable {
        final BufferedReader in;
        final Writer out;
        final List<String> methods = new CopyOnWriteArrayList<>();
        final boolean promptError;
        final String sessionId;
        volatile boolean initError;

        FakeServer(PipedInputStream in, PipedOutputStream out, boolean promptError, String sessionId) {
            this.in = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            this.out = new OutputStreamWriter(out, StandardCharsets.UTF_8);
            this.promptError = promptError;
            this.sessionId = sessionId;
        }

        void start() {
            Thread t = new Thread(this, "fake-acp");
            t.setDaemon(true);
            t.start();
        }

        private void send(String line) throws Exception {
            out.write(line + "\n");
            out.flush();
        }

        @Override
        public void run() {
            try {
                String line;
                while ((line = in.readLine()) != null) {
                    JSONObject msg = new JSONObject(line);
                    String method = msg.optString("method", "");
                    if (method.isEmpty()) continue; // client result (permission answer)
                    methods.add(method);
                    Object id = msg.get("id");
                    if ("initialize".equals(method)) {
                        if (initError) {
                            send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"error\":{\"code\":-32000,\"message\":\"init boom\"}}");
                        } else {
                            send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":1}}");
                        }
                    } else if ("session/new".equals(method)) {
                        send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"sessionId\":\"" + sessionId + "\"}}");
                    } else if ("session/load".equals(method)) {
                        send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{}}");
                    } else if ("session/prompt".equals(method)) {
                        send("{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":"
                            + "{\"sessionId\":\"" + sessionId + "\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\"}}}");
                        if (promptError) {
                            send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                                + ",\"error\":{\"code\":-32003,\"message\":\"quota test error\"}}");
                        } else {
                            send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"stopReason\":\"end_turn\"}}");
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
    }

    static final class FakeHandle implements SamuraBackend.AcpHandle {
        final AcpClient client;
        final AtomicBoolean alive = new AtomicBoolean(true);
        final FakeServer server;
        volatile boolean destroyed;

        FakeHandle(AcpClient client, FakeServer server) {
            this.client = client;
            this.server = server;
        }

        @Override public AcpClient client() { return client; }
        @Override public boolean isAlive() { return alive.get() && !destroyed; }
        @Override public void destroy() { destroyed = true; alive.set(false); }
    }

    static final class FakeFactory implements SamuraBackend.AcpHandleFactory {
        final List<String> events;
        final List<FakeHandle> handles = new CopyOnWriteArrayList<>();
        final AtomicInteger counter = new AtomicInteger();
        volatile boolean promptError;
        volatile boolean initError;

        FakeFactory(List<String> events) { this.events = events; }

        @Override
        public SamuraBackend.AcpHandle spawn(BackendListener listener) throws Exception {
            events.add("spawn");
            PipedInputStream clientIn = new PipedInputStream();
            PipedOutputStream serverOut = new PipedOutputStream(clientIn);
            PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut);
            String sid = "ses_" + counter.incrementAndGet();
            FakeServer server = new FakeServer(serverIn, serverOut, promptError, sid);
            server.initError = initError;
            server.start();
            AcpTransport transport = new AcpTransport(clientIn, clientOut);
            AcpClient client = new AcpClient(transport, listener);
            transport.start();
            FakeHandle h = new FakeHandle(client, server);
            handles.add(h);
            return h;
        }

        FakeServer server(int i) { return handles.get(i).server; }
    }

    volatile RecordingProxy lastProxy;

    private SamuraBackend backend(List<String> events, FakeFactory factory,
                                  SessionRegistry registry, RecordingListener listener) {
        lastProxy = new RecordingProxy(events);
        return new SamuraBackend(
            lastProxy, factory, registry,
            () -> events.add("sweep"),
            () -> events.add("respawn-sweep"),
            () -> events.add("second-stage"),
            new File("/tmp/sam-bt-home"), listener, 50);
    }

    private static void await(String what, BooleanSupplier cond) throws Exception {
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(25);
        }
        fail("timed out waiting for " + what);
    }

    interface BooleanSupplier { boolean getAsBoolean(); }

    @Test
    public void startOrderAndNewSessionWhenNoActive() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>(Collections.synchronizedList(new ArrayList<String>()));
        // thread-safety not critical for a start-order prefix check
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            assertEquals("sweep", events.get(0));
            assertEquals("second-stage", events.get(1));
            assertEquals("proxy-ensure", events.get(2));
            await("session/new", () -> factory.server(0).methods.contains("session/new"));
            await("registry active", () -> registry.getActiveId() != null);
            assertEquals(new File("/tmp/sam-bt-home").getPath(), registry.list().get(0).cwd);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void startLoadsStoredActiveSession() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.put(new SessionRegistry.SessionInfo("ses_old", "/work/proj", "Old"));
        registry.setActive("ses_old");
        registry.save();
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("session/load", () -> factory.server(0).methods.contains("session/load"));
            assertEquals("ses_old", registry.getActiveId());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void promptErrorSurfacesAsStatusAndBackendStaysAlive() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptError = true;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            backend.sendPrompt(backend.getActiveSessionId(), "hi");
            await("error status", () -> listener.statuses.stream()
                .anyMatch(s -> s.contains("quota test error")));
            assertTrue(factory.handles.get(0).isAlive());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void watcherRestartsDeadAcpAndReloadsSession() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            String firstSid = backend.getActiveSessionId();
            factory.handles.get(0).alive.set(false);
            await("second spawn", () -> factory.handles.size() >= 2);
            await("reload on second server", () -> factory.server(1).methods.contains("session/load"));
            assertEquals(firstSid, backend.getActiveSessionId());
        } finally {
            backend.stop();
        }
        assertTrue(factory.handles.get(1).destroyed);
    }

    @Test
    public void initializeFailureIsRetriedWithAnotherSpawn() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.initError = true;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("second spawn after init failure", () -> factory.handles.size() >= 2);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void proxyFailureSurfacesStatus() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProxy.ensureResult = false;
        try {
            backend.start();
            await("proxy status", () -> listener.statuses.stream()
                .anyMatch(s -> s.contains("proxy")));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void startFailureResetsRunningSoRetryIsPossible() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        AtomicInteger attempts = new AtomicInteger();
        SamuraBackend backend = new SamuraBackend(
            new RecordingProxy(events), factory, new SessionRegistry(new MemStore()),
            () -> { attempts.incrementAndGet(); throw new RuntimeException("sweep boom"); },
            () -> { },
            () -> { }, new File("/tmp/sam-bt-home"), listener, 50);
        for (int i = 0; i < 2; i++) {
            try {
                backend.start();
                fail("start should have thrown");
            } catch (RuntimeException expected) {
                assertEquals("sweep boom", expected.getMessage());
            }
        }
        assertEquals(2, attempts.get());
    }

    @Test
    public void appendLineRotatesAtOneMb() throws Exception {
        File home = java.nio.file.Files.createTempDirectory("samura-log").toFile();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 10000; i++) sb.append('x');
        String filler = sb.toString();
        for (int i = 0; i < 150; i++) SamuraBackend.appendLine(home, "acp.log", filler);
        File log = new File(new File(home, "tmp"), "acp.log");
        assertTrue(log.length() > 0);
        assertTrue("log grew unbounded: " + log.length(), log.length() < 1_200_000);
    }
}
