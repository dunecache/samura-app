package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
public class AcpClientTest {

    static final class RecordingListener implements BackendListener {
        final ConcurrentLinkedQueue<JSONObject> updates = new ConcurrentLinkedQueue<>();
        final CountDownLatch permissionLatch = new CountDownLatch(1);
        volatile String permissionRequestId;
        volatile JSONArray permissionOptions;

        @Override public void onStatus(String status) { }
        @Override public void onUpdate(JSONObject params) { updates.add(params); }
        @Override public void onPermissionRequest(String requestId, String sessionId,
                                                  JSONArray options, JSONObject raw) {
            permissionRequestId = requestId;
            permissionOptions = options;
            permissionLatch.countDown();
        }
        @Override public void onPromptFinished(String sessionId, String stopReasonOrError) { }
        @Override public void onConfigChanged(String sessionId,
                                              java.util.List<ConfigOptionInfo> options) { }
        @Override public void onConfigFailed(String sessionId, String configId,
                                             String message) { }
        @Override public void onAgentSessionsRefreshed(
                java.util.List<AgentSessionInfo> sessions) { }
    }

    /** Scripted fake ACP server on the other end of the pipes. */
    static final class FakeServer implements Runnable {
        final BufferedReader in;
        final Writer out;
        final ConcurrentLinkedQueue<JSONObject> received = new ConcurrentLinkedQueue<>();
        volatile Thread thread;
        volatile boolean unknownReverse;
        volatile JSONObject lastErrorReply;

        FakeServer(PipedInputStream serverIn, PipedOutputStream serverOut) {
            this.in = new BufferedReader(new InputStreamReader(serverIn, StandardCharsets.UTF_8));
            this.out = new OutputStreamWriter(serverOut, StandardCharsets.UTF_8);
        }

        void start() {
            thread = new Thread(this, "fake-acp-server");
            thread.setDaemon(true);
            thread.start();
        }

        private JSONObject read() throws Exception {
            String line = in.readLine();
            if (line == null) throw new AssertionError("EOF");
            JSONObject msg = new JSONObject(line);
            received.add(msg);
            return msg;
        }

        private void send(String line) throws Exception {
            out.write(line + "\n");
            out.flush();
        }

        @Override
        public void run() {
            try {
                JSONObject init = read();
                assertEquals("initialize", init.getString("method"));
                JSONObject ip = init.getJSONObject("params");
                assertEquals(1, ip.getInt("protocolVersion"));
                assertEquals(false, ip.getJSONObject("clientCapabilities").getBoolean("terminal"));
                send("{\"jsonrpc\":\"2.0\",\"id\":" + init.get("id")
                    + ",\"result\":{\"protocolVersion\":1}}");

                JSONObject nw = read();
                assertEquals("session/new", nw.getString("method"));
                send("{\"jsonrpc\":\"2.0\",\"id\":" + nw.get("id")
                    + ",\"result\":{\"sessionId\":\"ses_test\"}}");

                JSONObject pr = read();
                assertEquals("session/prompt", pr.getString("method"));
                if (unknownReverse) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":99,\"method\":\"foo/bar\",\"params\":{}}");
                    JSONObject errReply = read();
                    lastErrorReply = errReply;
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + pr.get("id")
                        + ",\"result\":{\"stopReason\":\"end_turn\"}}");
                    return;
                }
                send("{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":"
                    + "{\"sessionId\":\"ses_test\",\"update\":{\"sessionUpdate\":\"tool_call\"}}}");
                send("{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"session/request_permission\",\"params\":"
                    + "{\"sessionId\":\"ses_test\",\"options\":["
                    + "{\"optionId\":\"once\",\"kind\":\"allow_once\",\"name\":\"Allow once\"},"
                    + "{\"optionId\":\"reject\",\"kind\":\"reject_once\",\"name\":\"Reject\"}]}}");
                JSONObject answer = read();
                assertEquals(0, answer.getInt("id"));
                JSONObject outcome = answer.getJSONObject("result").getJSONObject("outcome");
                assertEquals("selected", outcome.getString("outcome"));
                assertEquals("once", outcome.getString("optionId"));
                send("{\"jsonrpc\":\"2.0\",\"id\":" + pr.get("id")
                    + ",\"result\":{\"stopReason\":\"end_turn\"}}");
            } catch (Exception e) {
                e.printStackTrace();
            }
        }
    }

    @Test
    public void fullFlowInitializeNewPromptWithPermission() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);

        FakeServer server = new FakeServer(serverIn, serverOut);
        server.start();

        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        RecordingListener listener = new RecordingListener();
        AcpClient client = new AcpClient(transport, listener);
        transport.start();

        CountDownLatch initLatch = new CountDownLatch(1);
        client.initialize(r -> initLatch.countDown(), e -> fail(e.toString()));
        assertTrue(initLatch.await(10, TimeUnit.SECONDS));

        CountDownLatch newLatch = new CountDownLatch(1);
        AtomicReference<String> sidRef = new AtomicReference<>();
        client.newSession("/tmp", sid -> { sidRef.set(sid); newLatch.countDown(); },
            e -> fail(e.toString()));
        assertTrue(newLatch.await(10, TimeUnit.SECONDS));
        assertEquals("ses_test", sidRef.get());

        CountDownLatch promptLatch = new CountDownLatch(1);
        AtomicReference<JSONObject> promptRef = new AtomicReference<>();
        client.prompt("ses_test", "run echo", r -> { promptRef.set(r); promptLatch.countDown(); },
            e -> fail(e.toString()));

        assertTrue(listener.permissionLatch.await(10, TimeUnit.SECONDS));
        assertNotNull(listener.permissionOptions);
        assertEquals("once", listener.permissionOptions.getJSONObject(0).getString("optionId"));
        client.answerPermission(listener.permissionRequestId, "once");
        // duplicate answer must be a no-op (server would block/fail otherwise)
        client.answerPermission(listener.permissionRequestId, "once");

        assertTrue(promptLatch.await(10, TimeUnit.SECONDS));
        assertEquals("end_turn", promptRef.get().getString("stopReason"));
        assertEquals(1, listener.updates.size());
        client.cancelSession("ses_test");
        transport.close();
        serverOut.close();
    }

    @Test
    public void unknownReverseMethodGetsMethodNotFoundReply() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        FakeServer server = new FakeServer(serverIn, serverOut);
        server.unknownReverse = true;
        server.start();
        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        AcpClient client = new AcpClient(transport, new RecordingListener());
        transport.start();
        CountDownLatch initLatch = new CountDownLatch(1);
        client.initialize(r -> initLatch.countDown(), e -> fail(e.toString()));
        assertTrue(initLatch.await(10, TimeUnit.SECONDS));
        CountDownLatch newLatch = new CountDownLatch(1);
        client.newSession("/tmp", sid -> newLatch.countDown(), e -> fail(e.toString()));
        assertTrue(newLatch.await(10, TimeUnit.SECONDS));
        CountDownLatch promptLatch = new CountDownLatch(1);
        client.prompt("ses_test", "hi", r -> promptLatch.countDown(), e -> fail(e.toString()));
        assertTrue(promptLatch.await(10, TimeUnit.SECONDS));
        assertNotNull(server.lastErrorReply);
        assertEquals(-32601, server.lastErrorReply.getJSONObject("error").getInt("code"));
        transport.close();
        serverOut.close();
    }

    @Test
    public void pendingPermissionsSnapshotAndClearOnClose() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        RecordingListener listener = new RecordingListener();
        AcpClient client = new AcpClient(transport, listener);
        transport.start();
        serverOut.write(("{"
            + "\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"session/request_permission\",\"params\":"
            + "{\"sessionId\":\"ses_x\",\"toolCall\":{\"toolCallId\":\"call_1\",\"name\":\"shell\""
            + ",\"title\":\"echo hi\"},\"options\":[{\"optionId\":\"once\",\"kind\":\"allow_once\"}]}}"
            + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        serverOut.flush();
        assertTrue(listener.permissionLatch.await(10, TimeUnit.SECONDS));
        assertEquals(1, client.pendingPermissionSnapshots().size());
        assertEquals("0", client.pendingPermissionSnapshots().get(0).optString("requestId"));
        assertEquals("echo hi", client.pendingPermissionSnapshots().get(0)
            .getJSONObject("toolCall").getString("title"));
        transport.close();
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline && client.pendingPermissionCount() != 0) {
            Thread.sleep(25);
        }
        assertEquals(0, client.pendingPermissionCount());
        // answering after close is a silent no-op (must not throw or send)
        client.answerPermission("0", "once");
        serverOut.close();
    }
}
