package com.termux.app.backend;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Ignore;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
public class AcpClientTest {

    static final class RecordingListener implements BackendListener {
        final ConcurrentLinkedQueue<JSONObject> updates = new ConcurrentLinkedQueue<>();
        final ConcurrentLinkedQueue<String> statuses = new ConcurrentLinkedQueue<>();
        final CountDownLatch permissionLatch = new CountDownLatch(1);
        volatile String permissionRequestId;
        volatile JSONArray permissionOptions;
        final CountDownLatch elicitationLatch = new CountDownLatch(1);
        volatile String elicitationRequestId;
        volatile String elicitationSessionId;
        volatile JSONObject elicitationSchema;

        @Override public void onStatus(String status) { statuses.add(status); }
        @Override public void onUpdate(JSONObject params) { updates.add(params); }
        @Override public void onPermissionRequest(String requestId, String sessionId,
                                                  JSONArray options, JSONObject raw) {
            permissionRequestId = requestId;
            permissionOptions = options;
            permissionLatch.countDown();
        }
        @Override public void onElicitationRequest(String requestId, String sessionId,
                                                   JSONObject schema, JSONObject raw) {
            elicitationRequestId = requestId;
            elicitationSessionId = sessionId;
            elicitationSchema = schema;
            elicitationLatch.countDown();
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
                assertTrue(ip.getJSONObject("clientCapabilities")
                    .getJSONObject("elicitation").has("form"));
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

    @Test
    public void discardPendingPermissionsBySessionAndAll() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        RecordingListener listener = new RecordingListener();
        AcpClient client = new AcpClient(transport, listener);
        transport.start();
        serverOut.write(("{"
            + "\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"session/request_permission\",\"params\":"
            + "{\"sessionId\":\"ses_a\",\"options\":[{\"optionId\":\"once\"}]}}\n"
            + "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"session/request_permission\",\"params\":"
            + "{\"sessionId\":\"ses_b\",\"options\":[{\"optionId\":\"once\"}]}}\n"
            + "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"session/request_permission\",\"params\":"
            + "{\"sessionId\":\"ses_a\",\"options\":[{\"optionId\":\"once\"}]}}\n")
            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        serverOut.flush();
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline && client.pendingPermissionCount() != 3) {
            Thread.sleep(25);
        }
        assertEquals(3, client.pendingPermissionCount());
        assertEquals(2, client.discardPendingPermissions("ses_a"));
        assertEquals(1, client.pendingPermissionSnapshots().size());
        assertEquals("ses_b", client.pendingPermissionSnapshots().get(0)
            .optString("sessionId"));
        assertEquals(1, client.discardPendingPermissions(null));
        assertEquals(0, client.pendingPermissionCount());
        transport.close();
        serverOut.close();
        serverIn.close();
    }

    @Test
    public void discardPendingElicitationsBySessionAndAll() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        RecordingListener listener = new RecordingListener();
        AcpClient client = new AcpClient(transport, listener);
        transport.start();
        serverOut.write((elicitationRequest(11, "ses_a", "One").toString() + "\n"
            + elicitationRequest(12, "ses_b", "Two").toString() + "\n")
            .getBytes(StandardCharsets.UTF_8));
        serverOut.flush();
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline && client.pendingElicitationCount() != 2) {
            Thread.sleep(25);
        }
        assertEquals(2, client.pendingElicitationCount());
        assertEquals(1, client.discardPendingElicitations("ses_a"));
        assertEquals(1, client.pendingElicitationCount());
        assertEquals("ses_b", client.pendingElicitationSnapshots().get(0)
            .optString("sessionId"));
        assertEquals(1, client.discardPendingElicitations(""));
        assertEquals(0, client.pendingElicitationCount());
        transport.close();
        serverOut.close();
        serverIn.close();
    }

    private static JSONObject elicitationRequest(int id, String sessionId, String message)
            throws Exception {
        JSONObject req = new JSONObject();
        req.put("jsonrpc", "2.0");
        req.put("id", id);
        req.put("method", "elicitation/create");
        JSONObject params = new JSONObject();
        params.put("mode", "form");
        params.put("sessionId", sessionId);
        params.put("toolCallId", "call_" + id);
        params.put("message", message);
        JSONObject schema = new JSONObject();
        schema.put("type", "object");
        JSONObject props = new JSONObject();
        JSONObject q0 = new JSONObject();
        q0.put("type", "string");
        q0.put("title", "Color");
        JSONArray oneOf = new JSONArray();
        JSONObject red = new JSONObject();
        red.put("const", "Red");
        red.put("title", "Red");
        oneOf.put(red);
        q0.put("oneOf", oneOf);
        props.put("q0", q0);
        JSONObject custom = new JSONObject();
        custom.put("type", "string");
        custom.put("title", "Color (other)");
        props.put("q0_custom", custom);
        schema.put("properties", props);
        params.put("requestedSchema", schema);
        req.put("params", params);
        return req;
    }

    @Test
    public void elicitationReverseAcceptAndSnapshot() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        RecordingListener listener = new RecordingListener();
        AcpClient client = new AcpClient(transport, listener);
        transport.start();
        JSONObject req = elicitationRequest(7, "ses_q", "Questions");
        serverOut.write((req.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        serverOut.flush();
        assertTrue(listener.elicitationLatch.await(10, TimeUnit.SECONDS));
        assertEquals("7", listener.elicitationRequestId);
        assertEquals("ses_q", listener.elicitationSessionId);
        assertNotNull(listener.elicitationSchema);
        assertEquals(1, client.pendingElicitationCount());
        java.util.List<JSONObject> snaps = client.pendingElicitationSnapshots();
        assertEquals(1, snaps.size());
        assertEquals("7", snaps.get(0).optString("requestId"));
        assertEquals("ses_q", snaps.get(0).optString("sessionId"));
        assertEquals("call_7", snaps.get(0).optString("toolCallId"));
        assertEquals("Questions", snaps.get(0).optString("message"));
        assertNotNull(snaps.get(0).optJSONObject("requestedSchema"));

        JSONObject content = new JSONObject();
        content.put("q0", "Red");
        client.answerElicitation("7", true, content);
        // duplicate answer must be a no-op
        client.answerElicitation("7", true, content);
        assertEquals(0, client.pendingElicitationCount());
        BufferedReader replyReader = new BufferedReader(
                new InputStreamReader(serverIn, StandardCharsets.UTF_8));
        JSONObject reply = new JSONObject(replyReader.readLine());
        assertEquals(7, reply.getInt("id"));
        JSONObject result = reply.getJSONObject("result");
        assertEquals("accept", result.getString("action"));
        assertEquals("Red", result.getJSONObject("content").getString("q0"));
        transport.close();
        serverOut.close();
    }

    @Test
    public void elicitationReverseCancelSendsCancelAction() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        RecordingListener listener = new RecordingListener();
        AcpClient client = new AcpClient(transport, listener);
        transport.start();
        JSONObject req = elicitationRequest(8, "ses_q", "Questions");
        serverOut.write((req.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        serverOut.flush();
        assertTrue(listener.elicitationLatch.await(10, TimeUnit.SECONDS));
        client.answerElicitation("8", false, new JSONObject());
        assertEquals(0, client.pendingElicitationCount());
        BufferedReader replyReader = new BufferedReader(
                new InputStreamReader(serverIn, StandardCharsets.UTF_8));
        JSONObject reply = new JSONObject(replyReader.readLine());
        assertEquals(8, reply.getInt("id"));
        JSONObject result = reply.getJSONObject("result");
        assertEquals("cancel", result.getString("action"));
        assertTrue(!result.has("content"));
        transport.close();
        serverOut.close();
    }

    // ---- #55 fork/resume/close + #54 steering + #53 mcpServers params ----

    /** Client end of a pipe pair with the test playing the agent. */
    private static final class Pipes {
        final AcpTransport transport;
        final AcpClient client;
        final PipedInputStream serverIn;
        final PipedOutputStream serverOut;
        final BufferedReader requests;

        Pipes() throws Exception {
            PipedInputStream clientIn = new PipedInputStream();
            PipedOutputStream agentOut = new PipedOutputStream(clientIn);
            PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream agentIn = new PipedInputStream(clientOut);
            serverIn = agentIn;
            serverOut = agentOut;
            transport = new AcpTransport(clientIn, clientOut);
            client = new AcpClient(transport, new RecordingListener());
            transport.start();
            requests = new BufferedReader(
                    new InputStreamReader(serverIn, StandardCharsets.UTF_8));
        }

        JSONObject readRequest() throws Exception {
            return new JSONObject(requests.readLine());
        }

        void reply(JSONObject request, String resultJson) throws Exception {
            serverOut.write(("{\"jsonrpc\":\"2.0\",\"id\":" + request.get("id")
                    + ",\"result\":" + resultJson + "}\n")
                    .getBytes(StandardCharsets.UTF_8));
            serverOut.flush();
        }

        void close() {
            transport.close();
            try { serverOut.close(); } catch (Exception ignored) { }
            try { serverIn.close(); } catch (Exception ignored) { }
        }
    }

    @Test
    public void forkSessionSendsForkParamsAndParsesResult() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<AcpClient.NewSessionResult> ref = new AtomicReference<>();
            pipes.client.forkSession("ses_src", "/work/proj",
                    r -> { ref.set(r); latch.countDown(); },
                    e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("session/fork", req.getString("method"));
            JSONObject params = req.getJSONObject("params");
            assertEquals("ses_src", params.getString("sessionId"));
            assertEquals("/work/proj", params.getString("cwd"));
            assertEquals(0, params.getJSONArray("mcpServers").length());
            pipes.reply(req, "{\"sessionId\":\"ses_fork\",\"configOptions\":[]}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
            assertEquals("ses_fork", ref.get().sessionId);
        } finally {
            pipes.close();
        }
    }

    @Test
    public void forkSessionWithoutSessionIdResultIsError() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<JSONObject> errRef = new AtomicReference<>();
            pipes.client.forkSession("ses_src", "/work/proj",
                    r -> fail("unexpected fork success"),
                    e -> { errRef.set(e); latch.countDown(); });
            JSONObject req = pipes.readRequest();
            pipes.reply(req, "{}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
            assertEquals(-32000, errRef.get().getInt("code"));
        } finally {
            pipes.close();
        }
    }

    @Test
    public void resumeSessionSendsResumeParams() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            pipes.client.resumeSession("ses_src", "/work/proj",
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("session/resume", req.getString("method"));
            JSONObject params = req.getJSONObject("params");
            assertEquals("ses_src", params.getString("sessionId"));
            assertEquals("/work/proj", params.getString("cwd"));
            assertEquals(0, params.getJSONArray("mcpServers").length());
            pipes.reply(req, "{\"configOptions\":[]}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    public void loadSessionWithDirectoriesSendsThem() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            pipes.client.loadSession("ses_src", "/work/proj", null,
                    Arrays.asList("/data/one", "/data/two"),
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("session/load", req.getString("method"));
            JSONObject params = req.getJSONObject("params");
            assertEquals("/data/one",
                    params.getJSONArray("additionalDirectories").getString(0));
            assertEquals("/data/two",
                    params.getJSONArray("additionalDirectories").getString(1));
            pipes.reply(req, "{}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    public void explicitEmptyDirectoriesSentButNullOmitted() throws Exception {
        // #26: a present-but-empty list is how full removal clears the
        // agent-side roots; the no-grants overloads keep the exact
        // pre-#26 wire shape (key absent).
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            pipes.client.resumeSession("ses_src", "/work/proj", null,
                    Collections.<String>emptyList(),
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            JSONObject params = req.getJSONObject("params");
            assertEquals(0,
                    params.getJSONArray("additionalDirectories").length());
            pipes.reply(req, "{}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));

            CountDownLatch latch2 = new CountDownLatch(1);
            pipes.client.resumeSession("ses_src", "/work/proj",
                    r -> latch2.countDown(), e -> fail(e.toString()));
            JSONObject req2 = pipes.readRequest();
            assertFalse(req2.getJSONObject("params")
                    .has("additionalDirectories"));
            pipes.reply(req2, "{}");
            assertTrue(latch2.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    @Ignore("probe-#22")
    public void promptWithAttachmentsBuildsOrderedBlocks() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            java.util.List<Attachment> attachments = Arrays.asList(
                    new Attachment("tok1", "notes.md", AttachmentKind.TEXT,
                            "text/markdown", 42,
                            "/files/opencode/attachments/tok1/notes.md"),
                    // Replay display copy (no local path): never sent.
                    new Attachment("", "ghost.txt", AttachmentKind.TEXT,
                            "text/plain", 7, null),
                    new Attachment("tok2", "data.json", AttachmentKind.TEXT,
                            "application/json", 100,
                            "/files/opencode/attachments/tok2/data.json"));
            pipes.client.prompt("ses_src", "see attached", attachments,
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("session/prompt", req.getString("method"));
            JSONArray prompt = req.getJSONObject("params")
                    .getJSONArray("prompt");
            assertEquals(3, prompt.length());
            assertEquals("text", prompt.getJSONObject(0).getString("type"));
            assertEquals("see attached",
                    prompt.getJSONObject(0).getString("text"));
            JSONObject link1 = prompt.getJSONObject(1);
            assertEquals("resource_link", link1.getString("type"));
            assertEquals("file:///files/opencode/attachments/tok1/notes.md",
                    link1.getString("uri"));
            assertEquals("notes.md", link1.getString("name"));
            assertEquals("text/markdown", link1.getString("mimeType"));
            assertEquals(42, link1.getLong("size"));
            assertEquals("data.json",
                    prompt.getJSONObject(2).getString("name"));
            pipes.reply(req, "{\"stopReason\":\"end_turn\"}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    @Ignore("probe-#22")
    public void attachmentOnlyPromptOmitsTextBlock() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            pipes.client.prompt("ses_src", "",
                    Collections.singletonList(new Attachment("tok9", "a.txt",
                            AttachmentKind.TEXT, "text/plain", 3,
                            "/files/opencode/attachments/tok9/a.txt")),
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            JSONArray prompt = req.getJSONObject("params")
                    .getJSONArray("prompt");
            assertEquals(1, prompt.length());
            assertEquals("resource_link",
                    prompt.getJSONObject(0).getString("type"));
            pipes.reply(req, "{}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    @Ignore("probe-#22")
    public void textOnlyPromptShapeUnchanged() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            pipes.client.prompt("ses_src", "hello",
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            JSONArray prompt = req.getJSONObject("params")
                    .getJSONArray("prompt");
            assertEquals(1, prompt.length());
            assertEquals("text", prompt.getJSONObject(0).getString("type"));
            assertEquals("hello", prompt.getJSONObject(0).getString("text"));
            assertFalse(prompt.getJSONObject(0).has("uri"));
            pipes.reply(req, "{}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    public void closeSessionSendsOnlySessionId() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            pipes.client.closeSession("ses_src",
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("session/close", req.getString("method"));
            JSONObject params = req.getJSONObject("params");
            assertEquals("ses_src", params.getString("sessionId"));
            assertFalse(params.has("cwd"));
            pipes.reply(req, "{}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    public void steerInjectedParsesOutcome() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<AcpClient.SteerResult> ref = new AtomicReference<>();
            pipes.client.steer("ses_1", "also check tests",
                    r -> { ref.set(r); latch.countDown(); },
                    e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("_session/steering", req.getString("method"));
            JSONObject params = req.getJSONObject("params");
            assertEquals("ses_1", params.getString("sessionId"));
            assertEquals("also check tests",
                    params.getJSONArray("prompt").getJSONObject(0).getString("text"));
            assertEquals("text",
                    params.getJSONArray("prompt").getJSONObject(0).getString("type"));
            pipes.reply(req, "{\"outcome\":\"injected\"}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
            assertTrue(ref.get().isInjected());
            assertEquals("injected", ref.get().outcome);
        } finally {
            pipes.close();
        }
    }

    @Test
    public void steerPromptRequiredParsesReason() throws Exception {
        Pipes pipes = new Pipes();
        try {
            CountDownLatch latch = new CountDownLatch(1);
            AtomicReference<AcpClient.SteerResult> ref = new AtomicReference<>();
            pipes.client.steer("ses_1", "hello",
                    r -> { ref.set(r); latch.countDown(); },
                    e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("_session/steering", req.getString("method"));
            pipes.reply(req, "{\"outcome\":\"promptRequired\",\"reason\":\"noRunningTurn\"}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
            assertFalse(ref.get().isInjected());
            assertEquals("promptRequired", ref.get().outcome);
            assertEquals("noRunningTurn", ref.get().reason);
        } finally {
            pipes.close();
        }
    }

    @Test
    public void newSessionFullPassesHttpMcpServerParams() throws Exception {
        Pipes pipes = new Pipes();
        try {
            JSONArray headers = new JSONArray();
            JSONObject header = new JSONObject();
            header.put("name", "Authorization");
            header.put("value", "Bearer test-token");
            headers.put(header);
            JSONObject server = new JSONObject();
            server.put("name", "probe");
            server.put("type", "http");
            server.put("url", "http://127.0.0.1:8123/mcp");
            server.put("headers", headers);
            JSONArray mcpServers = new JSONArray();
            mcpServers.put(server);

            CountDownLatch latch = new CountDownLatch(1);
            pipes.client.newSessionFull("/work/proj", mcpServers,
                    r -> latch.countDown(), e -> fail(e.toString()));
            JSONObject req = pipes.readRequest();
            assertEquals("session/new", req.getString("method"));
            JSONObject sent = req.getJSONObject("params")
                    .getJSONArray("mcpServers").getJSONObject(0);
            assertEquals("probe", sent.getString("name"));
            assertEquals("http", sent.getString("type"));
            assertEquals("http://127.0.0.1:8123/mcp", sent.getString("url"));
            assertEquals("Authorization",
                    sent.getJSONArray("headers").getJSONObject(0).getString("name"));
            pipes.reply(req, "{\"sessionId\":\"ses_mcp\",\"configOptions\":[]}");
            assertTrue(latch.await(10, TimeUnit.SECONDS));
        } finally {
            pipes.close();
        }
    }

    @Test
    public void pendingElicitationsSnapshotAndClearOnClose() throws Exception {
        PipedInputStream clientIn = new PipedInputStream();
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        PipedOutputStream clientOut = new PipedOutputStream();
        PipedInputStream serverIn = new PipedInputStream(clientOut);
        AcpTransport transport = new AcpTransport(clientIn, clientOut);
        RecordingListener listener = new RecordingListener();
        AcpClient client = new AcpClient(transport, listener);
        transport.start();
        JSONObject req = elicitationRequest(9, "ses_q", "Questions");
        serverOut.write((req.toString() + "\n").getBytes(StandardCharsets.UTF_8));
        serverOut.flush();
        assertTrue(listener.elicitationLatch.await(10, TimeUnit.SECONDS));
        assertEquals(1, client.pendingElicitationCount());
        transport.close();
        long deadline = System.currentTimeMillis() + 10000;
        while (System.currentTimeMillis() < deadline
                && client.pendingElicitationCount() != 0) {
            Thread.sleep(25);
        }
        assertEquals(0, client.pendingElicitationCount());
        boolean sawDiscardStatus = false;
        while (System.currentTimeMillis() < deadline && !sawDiscardStatus) {
            for (String status : listener.statuses) {
                if (status != null && status.contains("discarded 1 pending question(s)")) {
                    sawDiscardStatus = true;
                }
            }
            if (!sawDiscardStatus) Thread.sleep(25);
        }
        assertTrue(sawDiscardStatus);
        // answering after close is a silent no-op (must not throw or send)
        client.answerElicitation("9", true, new JSONObject());
        serverOut.close();
        serverIn.close();
    }
}
