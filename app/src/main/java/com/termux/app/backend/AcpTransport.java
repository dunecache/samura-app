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
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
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
        final String method;
        final Consumer<JSONObject> onOk;
        final Consumer<JSONObject> onErr;
        ScheduledFuture<?> timeoutFuture;

        Pending(String method, Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
            this.method = method;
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
    private volatile Runnable closeListener;
    private volatile boolean closed;
    private Thread reader;
    // Single daemon thread expiring timed requests; created eagerly but
    // the thread only starts on first use, and cancelled futures are
    // dropped promptly (removeOnCancelPolicy). Shut down on close/EOF.
    private final ScheduledThreadPoolExecutor timeoutScheduler;

    public AcpTransport(InputStream in, OutputStream out) {
        this.in = in;
        this.out = out;
        this.timeoutScheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
            Thread t = new Thread(runnable, "samura-acp-timeouts");
            t.setDaemon(true);
            return t;
        });
        this.timeoutScheduler.setRemoveOnCancelPolicy(true);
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

    /** Unbounded request (used for {@code session/prompt}). */
    public void sendRequest(String method, JSONObject params,
                            Consumer<JSONObject> onOk, Consumer<JSONObject> onErr) {
        sendRequest(method, params, onOk, onErr, 0L);
    }

    /**
     * Request with a timeout: if no matching response arrives within
     * {@code timeoutMs} (<= 0 means unbounded), the pending entry is
     * removed and {@code onErr} fires with a timeout error, exactly as
     * if the peer had returned an error. A late response is then ignored
     * (the pending entry is already gone).
     */
    public void sendRequest(final String method, JSONObject params,
                            Consumer<JSONObject> onOk, Consumer<JSONObject> onErr,
                            long timeoutMs) {
        if (closed) {
            if (onErr != null) onErr.accept(errorObject(-32000, "transport closed"));
            return;
        }
        final long id = nextId.incrementAndGet();
        Pending p = new Pending(method, onOk, onErr);
        pending.put(id, p);
        if (timeoutMs > 0) {
            try {
                p.timeoutFuture = timeoutScheduler.schedule(new Runnable() {
                    @Override public void run() {
                        expirePending(id);
                    }
                }, timeoutMs, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException e) {
                // Scheduler shut down concurrently with close(): fail now
                // rather than leak a never-expiring pending entry.
                expirePending(id);
                return;
            }
        }
        JSONObject msg = base();
        try {
            msg.put("id", id);
            msg.put("method", method);
            msg.put("params", params == null ? new JSONObject() : params);
            sendRaw(msg);
        } catch (Exception e) {
            // Only the remover of the pending entry invokes a callback, so
            // a timeout that already fired cannot double-report here.
            if (pending.remove(id, p)) {
                cancelTimeout(p);
                if (onErr != null) onErr.accept(errorObject(-32000, String.valueOf(e.getMessage())));
            }
        }
    }

    private void expirePending(long id) {
        Pending p = pending.remove(id);
        if (p == null || p.onErr == null) return;
        try {
            p.onErr.accept(errorObject(-32000, "request timed out: " + p.method));
        } catch (RuntimeException ignored) {
            // A throwing error callback must never kill the scheduler thread.
        }
    }

    private static void cancelTimeout(Pending p) {
        ScheduledFuture<?> f = p.timeoutFuture;
        if (f != null) f.cancel(false);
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

    public boolean sendResult(Object rawId, JSONObject result) {
        JSONObject msg = base();
        try {
            msg.put("id", rawId);
            msg.put("result", result);
            sendRaw(msg);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendError(Object rawId, JSONObject error) {
        JSONObject msg = base();
        try {
            msg.put("id", rawId);
            msg.put("error", error);
            sendRaw(msg);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public void setCloseListener(Runnable listener) {
        this.closeListener = listener;
    }

    public void close() {
        if (closed) return;
        closed = true;
        notifyClosed();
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
                notifyClosed();
                failAllPending("transport closed");
            }
        }
    }

    private void notifyClosed() {
        Runnable l = closeListener;
        if (l != null) {
            try {
                l.run();
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void dispatch(JSONObject msg) {
        boolean hasMethod = msg.has("method");
        boolean hasId = msg.has("id");
        if (hasMethod && hasId) {
            ReverseRequestHandler h = reverseRequestHandler;
            if (h != null) {
                try {
                    h.onReverseRequest(msg);
                } catch (RuntimeException ignored) {
                    // A throwing driver callback must never kill the reader.
                }
            }
            return;
        }
        if (hasMethod) {
            NotificationHandler h = notificationHandler;
            if (h != null) {
                try {
                    h.onNotification(msg.optJSONObject("params"));
                } catch (RuntimeException ignored) {
                }
            }
            return;
        }
        if (hasId) {
            long id = parseId(msg.opt("id"));
            Pending p = pending.remove(id);
            if (p == null) return;
            cancelTimeout(p);
            JSONObject error = msg.optJSONObject("error");
            try {
                if (error != null) {
                    if (p.onErr != null) p.onErr.accept(error);
                } else {
                    JSONObject result = msg.optJSONObject("result");
                    if (p.onOk != null) p.onOk.accept(result == null ? new JSONObject() : result);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    private void failAllPending(String reason) {
        for (Map.Entry<Long, Pending> e : pending.entrySet()) {
            pending.remove(e.getKey());
            cancelTimeout(e.getValue());
            if (e.getValue().onErr != null) {
                try {
                    e.getValue().onErr.accept(errorObject(-32000, reason));
                } catch (RuntimeException ignored) {
                }
            }
        }
        // Transport is dead (close() or reader EOF — the only callers);
        // release the timeout thread instead of leaking it per respawn.
        timeoutScheduler.shutdown();
    }

    /** Error callbacks always receive the JSON-RPC error object itself ({code,message}). */
    static JSONObject errorObject(int code, String message) {
        JSONObject error = new JSONObject();
        try {
            error.put("code", code);
            error.put("message", message == null ? "" : message);
        } catch (Exception ignored) {
        }
        return error;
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
