package com.termux.app.backend;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * NDJSON JSON-RPC transport over stdio pipes. One JSON object per line.
 * Malformed lines are ignored; the reader thread survives them.
 */
public final class AcpTransport {

    public interface NotificationHandler {
        void onNotification(JSONObject params);
    }

    public interface ReverseRequestHandler {
        void onReverseRequest(JSONObject message);
    }

    private static final class Pending {
        final Consumer<JSONObject> onOk;
        final Consumer<JSONObject> onErr;

        Pending(Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
            this.onOk = onOk;
            this.onErr = onErr;
        }
    }

    private final InputStream in;
    private final OutputStream out;
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicLong nextId = new AtomicLong(0);
    private final Object writeLock = new Object();
    private volatile NotificationHandler notificationHandler;
    private volatile ReverseRequestHandler reverseRequestHandler;
    private volatile boolean closed;
    private Thread reader;

    public AcpTransport(InputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
    }

    public void setNotificationHandler(NotificationHandler handler) {
        this.notificationHandler = handler;
    }

    public void setReverseRequestHandler(ReverseRequestHandler handler) {
        this.reverseRequestHandler = handler;
    }

    public synchronized void start() {
        if (reader != null) return;
        reader = new Thread(new Runnable() {
            @Override
            public void run() {
                readLoop();
            }
        }, "samura-acp-reader");
        reader.setDaemon(true);
        reader.start();
    }

    public void sendRequest(String method, JSONObject params,
                            Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        if (closed) {
            if (onErr != null) onErr.accept(errorObject(-32000, "transport closed"));
            return;
        }
        long id = nextId.incrementAndGet();
        pending.put(id, new Pending(onOk, onErr));
        JSONObject msg = base();
        try {
            msg.put("id", id);
            msg.put("method", method);
            msg.put("params", params == null ? new JSONObject() : params);
            sendRaw(msg);
        } catch (Exception e) {
            pending.remove(id);
            if (onErr != null) onErr.accept(errorObject(-32000, String.valueOf(e.getMessage())));
        }
    }

    public void sendNotification(String method, JSONObject params) {
        JSONObject msg = base();
        try {
            msg.put("method", method);
            msg.put("params", params == null ? new JSONObject() : params);
            sendRaw(msg);
        } catch (Exception ignored) {
        }
    }

    public void sendResult(Object rawId, JSONObject result) {
        JSONObject msg = base();
        try {
            msg.put("id", rawId);
            msg.put("result", result);
            sendRaw(msg);
        } catch (Exception ignored) {
        }
    }

    public void close() {
        if (closed) return;
        closed = true;
        failAllPending("transport closed");
        try { in.close(); } catch (IOException ignored) { }
        try { out.close(); } catch (IOException ignored) { }
    }

    private JSONObject base() {
        JSONObject msg = new JSONObject();
        try {
            msg.put("jsonrpc", "2.0");
        } catch (Exception ignored) {
        }
        return msg;
    }

    private void sendRaw(JSONObject msg) throws IOException {
        byte[] bytes = (msg.toString() + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (writeLock) {
            out.write(bytes);
            out.flush();
        }
    }

    private void readLoop() {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                JSONObject msg;
                try {
                    msg = new JSONObject(line);
                } catch (Exception malformed) {
                    continue;
                }
                dispatch(msg);
            }
        } catch (IOException ignored) {
        } finally {
            if (!closed) {
                closed = true;
                failAllPending("transport closed");
            }
        }
    }

    private void dispatch(JSONObject msg) {
        boolean hasMethod = msg.has("method");
        boolean hasId = msg.has("id");
        if (hasMethod && hasId) {
            ReverseRequestHandler h = reverseRequestHandler;
            if (h != null) h.onReverseRequest(msg);
            return;
        }
        if (hasMethod) {
            NotificationHandler h = notificationHandler;
            if (h != null) h.onNotification(msg.optJSONObject("params"));
            return;
        }
        if (hasId) {
            long id = parseId(msg.opt("id"));
            Pending p = pending.remove(id);
            if (p == null) return;
            JSONObject error = msg.optJSONObject("error");
            if (error != null) {
                if (p.onErr != null) p.onErr.accept(error);
            } else {
                JSONObject result = msg.optJSONObject("result");
                if (p.onOk != null) p.onOk.accept(result == null ? new JSONObject() : result);
            }
        }
    }

    private void failAllPending(String reason) {
        for (Map.Entry<Long, Pending> e : pending.entrySet()) {
            pending.remove(e.getKey());
            if (e.getValue().onErr != null) {
                e.getValue().onErr.accept(errorObject(-32000, reason));
            }
        }
    }

    static JSONObject errorObject(int code, String message) {
        JSONObject error = new JSONObject();
        try {
            error.put("code", code);
            error.put("message", message == null ? "" : message);
        } catch (Exception ignored) {
        }
        JSONObject wrapper = new JSONObject();
        try {
            wrapper.put("error", error);
        } catch (Exception ignored) {
        }
        return wrapper;
    }

    private static long parseId(Object raw) {
        if (raw instanceof Number) return ((Number) raw).longValue();
        try {
            return Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException e) {
            return -1L;
        }
    }
}
