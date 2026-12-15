package com.termux.app.backend;

import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
public class AcpTransportTest {

    private static final class Pipe {
        final java.io.PipedOutputStream serverSide = new java.io.PipedOutputStream();
        final java.io.PipedInputStream clientSide = new java.io.PipedInputStream(serverSide);
        final ByteArrayOutputStream sent = new ByteArrayOutputStream();
        final AcpTransport transport = new AcpTransport(clientSide, sent);

        Pipe() throws Exception {
            transport.start();
        }

        void serverWrites(String... lines) throws Exception {
            for (String line : lines) {
                serverSide.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                serverSide.flush();
            }
        }
    }

    @Test
    public void correlatesResponsesAndIgnoresGarbage() throws Exception {
        Pipe pipe = new Pipe();
        AcpTransport t = pipe.transport;
        CountDownLatch okLatch = new CountDownLatch(1);
        CountDownLatch errLatch = new CountDownLatch(1);
        AtomicReference<JSONObject> okRef = new AtomicReference<>();
        AtomicReference<JSONObject> errRef = new AtomicReference<>();
        t.sendRequest("initialize", new JSONObject(), r -> { okRef.set(r); okLatch.countDown(); },
            e -> fail("unexpected error callback"));
        t.sendRequest("session/new", new JSONObject(), r -> fail("unexpected ok callback"),
            e -> { errRef.set(e); errLatch.countDown(); });
        pipe.serverWrites(
            "this is not json",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":1}}",
            "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-1,\"message\":\"boom\"}}");
        assertTrue(okLatch.await(5, TimeUnit.SECONDS));
        assertTrue(errLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, okRef.get().getInt("ok"));
        assertEquals("boom", errRef.get().getString("message"));
    }

    @Test
    public void routesNotificationsAndReverseRequests() throws Exception {
        Pipe pipe = new Pipe();
        AcpTransport t = pipe.transport;
        CountDownLatch noteLatch = new CountDownLatch(1);
        CountDownLatch revLatch = new CountDownLatch(1);
        AtomicReference<JSONObject> noteRef = new AtomicReference<>();
        AtomicReference<JSONObject> revRef = new AtomicReference<>();
        t.setNotificationHandler(p -> { noteRef.set(p); noteLatch.countDown(); });
        t.setReverseRequestHandler(m -> { revRef.set(m); revLatch.countDown(); });
        pipe.serverWrites(
            "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"s1\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\"}}}",
            "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"session/request_permission\",\"params\":{}}");
        assertTrue(noteLatch.await(5, TimeUnit.SECONDS));
        assertTrue(revLatch.await(5, TimeUnit.SECONDS));
        assertEquals("s1", noteRef.get().getString("sessionId"));
        assertEquals("session/request_permission", revRef.get().getString("method"));
        assertNotNull(revRef.get().get("id"));
    }

    @Test
    public void throwingHandlerDoesNotKillReader() throws Exception {
        Pipe pipe = new Pipe();
        AcpTransport t = pipe.transport;
        CountDownLatch secondLatch = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        t.setNotificationHandler(p -> {
            if (calls.incrementAndGet() == 1) throw new RuntimeException("driver bug");
            secondLatch.countDown();
        });
        pipe.serverWrites(
            "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"n\":1}}",
            "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"n\":2}}");
        assertTrue(secondLatch.await(5, TimeUnit.SECONDS));
        assertEquals(2, calls.get());
    }

    @Test
    public void sendErrorWritesMethodNotFoundLine() throws Exception {
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        AcpTransport t = new AcpTransport(new java.io.ByteArrayInputStream(new byte[0]), sent);
        org.json.JSONObject err = new org.json.JSONObject();
        err.put("code", -32601);
        err.put("message", "method not found: foo/x");
        t.sendError(99, err);
        String line = sent.toString("UTF-8").trim();
        org.json.JSONObject msg = new org.json.JSONObject(line);
        assertEquals(99, msg.getInt("id"));
        assertEquals(-32601, msg.getJSONObject("error").getInt("code"));
    }

    @Test
    public void timedRequestExpiresWithTimeoutErrorAndLateResponseIgnored() throws Exception {
        Pipe pipe = new Pipe();
        AcpTransport t = pipe.transport;
        CountDownLatch errLatch = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicBoolean okCalled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        AtomicReference<JSONObject> errRef = new AtomicReference<>();
        // Server never answers: the timed request must expire on its own.
        t.sendRequest("initialize", new JSONObject(),
            r -> okCalled.set(true),
            e -> { errRef.set(e); errLatch.countDown(); }, 100);
        assertTrue("timeout error callback must fire", errLatch.await(5, TimeUnit.SECONDS));
        assertNotNull(errRef.get());
        assertTrue(errRef.get().getString("message").contains("timed out"));
        assertTrue(errRef.get().getString("message").contains("initialize"));
        // Late response for the expired id must not fire the ok callback.
        pipe.serverWrites("{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":1}}");
        Thread.sleep(300);
        assertFalse(okCalled.get());
        t.close();
    }

    @Test
    public void untimedRequestDoesNotExpireAndCloseFailsIt() throws Exception {
        Pipe pipe = new Pipe();
        AcpTransport t = pipe.transport;
        CountDownLatch errLatch = new CountDownLatch(1);
        AtomicReference<JSONObject> errRef = new AtomicReference<>();
        // Default (prompt-style) request: no timeout, stays pending.
        t.sendRequest("session/prompt", new JSONObject(), r -> fail("unexpected ok"),
            e -> { errRef.set(e); errLatch.countDown(); });
        Thread.sleep(300);
        assertEquals(1, errLatch.getCount());
        t.close();
        assertTrue(errLatch.await(5, TimeUnit.SECONDS));
        assertNotNull(errRef.get());
    }

    @Test
    public void closeFailsPendingRequests() throws Exception {
        // InputStream with no data and no EOF: use a pipe kept open.
        java.io.PipedOutputStream pos = new java.io.PipedOutputStream();
        java.io.PipedInputStream pis = new java.io.PipedInputStream(pos);
        AcpTransport t = new AcpTransport(pis, new ByteArrayOutputStream());
        t.start();
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<JSONObject> errRef = new AtomicReference<>();
        t.sendRequest("initialize", new JSONObject(), r -> fail("unexpected ok"),
            e -> { errRef.set(e); latch.countDown(); });
        t.close();
        assertTrue(latch.await(5, TimeUnit.SECONDS));
        assertNotNull(errRef.get());
        pos.close();
    }
}
