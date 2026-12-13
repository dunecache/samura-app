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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
public class AcpTransportTest {

    private static AcpTransport transport(String serverLines, ByteArrayOutputStream sent) {
        AcpTransport t = new AcpTransport(
            new ByteArrayInputStream(serverLines.getBytes(StandardCharsets.UTF_8)), sent);
        t.start();
        return t;
    }

    @Test
    public void correlatesResponsesAndIgnoresGarbage() throws Exception {
        String lines =
            "this is not json\n"
            + "{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{\"ok\":1}}\n"
            + "{\"jsonrpc\":\"2.0\",\"id\":2,\"error\":{\"code\":-1,\"message\":\"boom\"}}\n";
        ByteArrayOutputStream sent = new ByteArrayOutputStream();
        AcpTransport t = transport(lines, sent);
        CountDownLatch okLatch = new CountDownLatch(1);
        CountDownLatch errLatch = new CountDownLatch(1);
        AtomicReference<JSONObject> okRef = new AtomicReference<>();
        AtomicReference<JSONObject> errRef = new AtomicReference<>();
        t.sendRequest("initialize", new JSONObject(), r -> { okRef.set(r); okLatch.countDown(); },
            e -> fail("unexpected error callback"));
        t.sendRequest("session/new", new JSONObject(), r -> fail("unexpected ok callback"),
            e -> { errRef.set(e); errLatch.countDown(); });
        assertTrue(okLatch.await(5, TimeUnit.SECONDS));
        assertTrue(errLatch.await(5, TimeUnit.SECONDS));
        assertEquals(1, okRef.get().getInt("ok"));
        assertEquals("boom", errRef.get().getJSONObject("error").getString("message"));
    }

    @Test
    public void routesNotificationsAndReverseRequests() throws Exception {
        String lines =
            "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{\"sessionId\":\"s1\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\"}}}\n"
            + "{\"jsonrpc\":\"2.0\",\"id\":0,\"method\":\"session/request_permission\",\"params\":{}}\n";
        AcpTransport t = transport(lines, new ByteArrayOutputStream());
        CountDownLatch noteLatch = new CountDownLatch(1);
        CountDownLatch revLatch = new CountDownLatch(1);
        AtomicReference<JSONObject> noteRef = new AtomicReference<>();
        AtomicReference<JSONObject> revRef = new AtomicReference<>();
        t.setNotificationHandler(p -> { noteRef.set(p); noteLatch.countDown(); });
        t.setReverseRequestHandler(m -> { revRef.set(m); revLatch.countDown(); });
        assertTrue(noteLatch.await(5, TimeUnit.SECONDS));
        assertTrue(revLatch.await(5, TimeUnit.SECONDS));
        assertEquals("s1", noteRef.get().getString("sessionId"));
        assertEquals("session/request_permission", revRef.get().getString("method"));
        assertNotNull(revRef.get().get("id"));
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
