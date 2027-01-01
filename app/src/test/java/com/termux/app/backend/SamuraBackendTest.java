package com.termux.app.backend;

import android.database.sqlite.SQLiteDatabase;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.io.BufferedReader;
import java.io.EOFException;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

@RunWith(RobolectricTestRunner.class)
public class SamuraBackendTest {

    static final class MemStore implements SessionRegistry.StringStore {
        final Map<String, String> map = new HashMap<>();
        @Override public String get(String key) { return map.get(key); }
        @Override public void put(String key, String value) { map.put(key, value); }
    }

    static final class RecordingBinaryPort implements SamuraBackend.BinaryPort {
        final List<String> events;
        final File runtimeRoot = new File("/data/data/dev.samura/files/opencode");
        final File binary = new File(runtimeRoot, "versions/2.3.2/bin/opencode");
        final File prevBinary = new File(runtimeRoot, "versions/2.3.1/bin/opencode");
        volatile boolean ready = true;
        volatile boolean previous = false;
        volatile boolean throwOnEnsure = false;
        volatile BinaryProvisioner.Result.FailureKind failureKind =
                BinaryProvisioner.Result.FailureKind.DOWNLOAD;
        final AtomicInteger ensureCalls = new AtomicInteger();
        volatile File prunedDir;
        RecordingBinaryPort(List<String> events) { this.events = events; }
        @Override public BinaryProvisioner.Result ensureInstalled() {
            ensureCalls.incrementAndGet();
            events.add("provision");
            if (throwOnEnsure) {
                throw new RuntimeException("provision boom");
            }
            if (!ready) {
                return new BinaryProvisioner.Result(
                    BinaryProvisioner.Outcome.FAILED, null, null, "no binary", failureKind);
            }
            if (previous) {
                return new BinaryProvisioner.Result(
                    BinaryProvisioner.Outcome.READY_PREVIOUS_VERSION, prevBinary, "2.3.1", "prev",
                    BinaryProvisioner.Result.FailureKind.NONE);
            }
            return new BinaryProvisioner.Result(
                BinaryProvisioner.Outcome.READY, binary, "2.3.2", "ok",
                BinaryProvisioner.Result.FailureKind.NONE);
        }
        @Override public void pruneOtherVersions(File keepVersionDir) {
            prunedDir = keepVersionDir;
            events.add("prune");
        }
        @Override public File runtimeRoot() { return runtimeRoot; }
    }

    /** ensureInstalled() blocks until released, to hold an attempt in flight. */
    static final class BlockingBinaryPort implements SamuraBackend.BinaryPort {
        final File runtimeRoot = new File("/data/data/dev.samura/files/opencode");
        final File binary = new File(runtimeRoot, "versions/2.3.2/bin/opencode");
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicInteger ensureCalls = new AtomicInteger();

        @Override public BinaryProvisioner.Result ensureInstalled() {
            ensureCalls.incrementAndGet();
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new BinaryProvisioner.Result(
                    BinaryProvisioner.Outcome.FAILED, null, null, "interrupted",
                    BinaryProvisioner.Result.FailureKind.DOWNLOAD);
            }
            return new BinaryProvisioner.Result(
                BinaryProvisioner.Outcome.READY, binary, "2.3.2", "ok",
                BinaryProvisioner.Result.FailureKind.NONE);
        }
        @Override public void pruneOtherVersions(File keepVersionDir) { }
        @Override public File runtimeRoot() { return runtimeRoot; }
    }

    static final class RecordingListener implements BackendListener {
        final List<String> statuses = new CopyOnWriteArrayList<>();
        final List<JSONObject> updates = new CopyOnWriteArrayList<>();
        final List<String> promptFinishedSessions = new CopyOnWriteArrayList<>();
        final List<String> promptFinishedReasons = new CopyOnWriteArrayList<>();
        final List<BackendListener.PromptOutcome> promptOutcomes =
                new CopyOnWriteArrayList<>();
        final AtomicInteger handleLostCount = new AtomicInteger();
        final List<String> configChangedSessions = new CopyOnWriteArrayList<>();
        final List<List<ConfigOptionInfo>> configChangedOptions = new CopyOnWriteArrayList<>();
        @Override public void onStatus(String status) { statuses.add(status); }
        @Override public void onUpdate(JSONObject params) { updates.add(params); }
        @Override public void onPermissionRequest(String requestId, String sessionId,
                                                  JSONArray options, JSONObject raw) { }
        @Override public void onPromptFinished(String sessionId, String stopReasonOrError) {
            promptFinishedSessions.add(sessionId);
            promptFinishedReasons.add(stopReasonOrError);
        }
        @Override public void onPromptFinished(String sessionId, String stopReasonOrError,
                                               PromptOutcome outcome) {
            promptOutcomes.add(outcome);
            onPromptFinished(sessionId, stopReasonOrError);
        }
        @Override public void onBackendHandleLost() {
            handleLostCount.incrementAndGet();
        }
        @Override public void onConfigChanged(String sessionId,
                                              List<ConfigOptionInfo> options) {
            configChangedSessions.add(sessionId);
            configChangedOptions.add(options);
        }
        final List<String> configFailedSessions = new CopyOnWriteArrayList<>();
        final List<String> configFailedIds = new CopyOnWriteArrayList<>();
        final List<String> configFailedMessages = new CopyOnWriteArrayList<>();
        @Override public void onConfigFailed(String sessionId, String configId,
                                             String message) {
            configFailedSessions.add(sessionId);
            configFailedIds.add(configId);
            configFailedMessages.add(message);
        }
        final List<List<AgentSessionInfo>> agentSessionsRefreshed =
                new CopyOnWriteArrayList<>();
        @Override public void onAgentSessionsRefreshed(
                List<AgentSessionInfo> sessions) {
            agentSessionsRefreshed.add(sessions);
        }
        // #20 transient status events as "sessionId|status" ("|" + "" when
        // cleared, so a clear is distinguishable from never-set).
        final List<String> sessionStatusEvents = new CopyOnWriteArrayList<>();
        @Override public void onSessionStatus(String sessionId, String status) {
            sessionStatusEvents.add(sessionId + "|"
                    + (status == null ? "" : status));
        }
        // #67 queued-follow-up transitions as "sessionId|true|false".
        final List<String> queuedChangedEvents = new CopyOnWriteArrayList<>();
        @Override public void onQueuedPromptChanged(String sessionId, boolean queued) {
            queuedChangedEvents.add(sessionId + "|" + queued);
        }
    }

    static final class FakeServer implements Runnable {
        final BufferedReader in;
        final Writer out;
        final List<String> methods = new CopyOnWriteArrayList<>();
        final List<JSONObject> setConfigParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> newSessionParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> listParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> deleteParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> forkParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> resumeParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> loadParamsJson = new CopyOnWriteArrayList<>();
        final List<JSONObject> closeParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> steeringParams = new CopyOnWriteArrayList<>();
        final List<JSONObject> promptParams = new CopyOnWriteArrayList<>();
        // #55/#54 fake toggles (set directly on factory.server(0)).
        volatile boolean forkError;
        volatile boolean resumeError;
        volatile boolean closeError;
        volatile boolean steerError;
        volatile String steerOutcome = "injected";
        /** Agent-side session store behind session/list + session/delete. */
        final List<JSONObject> agentSessions = new CopyOnWriteArrayList<>();
        final AtomicInteger newSeq = new AtomicInteger();
        final boolean promptError;
        final String sessionId;
        volatile String promptStopReason = "end_turn";
        volatile boolean initError;
        volatile boolean silentInit;
        /** When set (#24), a prompt stamps this semantic title onto the
         *  prompted session's agent-side list entry before completing,
         *  mimicking the agent generating a title after prompting. */
        volatile String promptTitle;
        /** #40 gate: when non-null, the prompt result is withheld
         *  until the test releases it (the prompt stays in flight
         *  while promptTitle is already stamped agent-side), and
         *  {@link #promptEntered} counts down once the gated prompt
         *  has been received and held. */
        volatile CountDownLatch promptGate;
        volatile CountDownLatch promptEntered;
        volatile boolean setConfigError;
        volatile boolean listError;
        volatile boolean listPage2Error;
        volatile boolean deleteError;
        volatile int listPageSize = 1000;
        /** Interleaving holds for the refresh-vs-delete test: when
         *  non-null, the matching list response waits on the latch
         *  (bounded, so a failed test cannot wedge the suite). */
        volatile CountDownLatch listFirstPageGate;
        volatile CountDownLatch listPage2Gate;
        String modelValue = "google/gemini-3.5-flash-lite";
        String effortValue = "default";
        String modeValue = "build";
        volatile boolean alive;
        volatile Throwable death;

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

        // Synchronized (#40): a gated prompt's result is sent from
        // its releaser thread while the main loop keeps answering
        // session/list, so lines must never interleave mid-write.
        private synchronized void send(String line) throws Exception {
            out.write(line + "\n");
            out.flush();
        }

        void sendLine(String line) throws Exception {
            send(line);
        }

        /** Spike-#18-shaped refreshed list for the server's current values. */
        private String configOptionsJson() {
            return "["
                + "{\"id\":\"model\",\"name\":\"Model\",\"category\":\"model\","
                + "\"type\":\"select\",\"currentValue\":\"" + modelValue + "\",\"options\":["
                + "{\"value\":\"google/gemini-3.5-flash-lite\",\"name\":\"google/Gemini 3.5 Flash Lite\"},"
                + "{\"value\":\"google/gemini-2.5-flash-lite\",\"name\":\"google/Gemini 2.5 Flash-Lite\"}]},"
                + "{\"id\":\"effort\",\"name\":\"Effort\",\"category\":\"thought_level\","
                + "\"type\":\"select\",\"currentValue\":\"" + effortValue + "\",\"options\":["
                + "{\"value\":\"minimal\",\"name\":\"Minimal\"},"
                + "{\"value\":\"low\",\"name\":\"Low\"},"
                + "{\"value\":\"medium\",\"name\":\"Medium\"},"
                + "{\"value\":\"high\",\"name\":\"High\"},"
                + "{\"value\":\"default\",\"name\":\"Default\"}]},"
                + "{\"id\":\"mode\",\"name\":\"Session Mode\",\"category\":\"mode\","
                + "\"type\":\"select\",\"currentValue\":\"" + modeValue + "\",\"options\":["
                + "{\"value\":\"build\",\"name\":\"Build\"},"
                + "{\"value\":\"plan\",\"name\":\"Plan\"}]}"
                + "]";
        }

        /** Adds an untitled agent-side entry (as a never-prompted
         *  session lists) unless the id already exists. */
        private void addAgentSessionIfAbsent(String id, String cwd) {
            if (id == null || id.isEmpty()) return;
            for (JSONObject e : agentSessions) {
                if (id.equals(e.optString("sessionId", ""))) return;
            }
            JSONObject entry = new JSONObject();
            try {
                entry.put("sessionId", id);
                entry.put("cwd", cwd == null || cwd.isEmpty()
                        ? "/tmp/sam-bt-home" : cwd);
                entry.put("updatedAt", "2026-12-15T10:08:02.000Z");
            } catch (Exception ignored) {
            }
            agentSessions.add(entry);
        }

        private static void awaitGate(CountDownLatch latch) {
            if (latch == null) return;
            try {
                latch.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        /** Fake opaque cursor: {@code offset:<n>} (client passes it back). */
        private static int parseCursorOffset(String cursor) {
            if (cursor == null || !cursor.startsWith("offset:")) return 0;
            try {
                return Math.max(0,
                        Integer.parseInt(cursor.substring("offset:".length())));
            } catch (NumberFormatException e) {
                return 0;
            }
        }

        @Override
        public void run() {
            alive = true;
            try {
                while (true) {
                    String line;
                    try {
                        line = in.readLine();
                    } catch (Throwable t) {
                        // Includes "Write end dead"/"Pipe closed" once
                        // the writer side is gone: record and stop —
                        // retrying a dead pipe would just spin.
                        death = t;
                        System.err.println("FakeServer died: " + t);
                        t.printStackTrace();
                        break;
                    }
                    if (line == null) {
                        death = new EOFException("FakeServer readLine returned null (EOF)");
                        break;
                    }
                    try {
                        handleLine(line);
                    } catch (Throwable t) {
                        // One bad iteration (malformed line, failed
                        // send) must not kill the server: record it
                        // and keep serving subsequent requests.
                        death = t;
                        System.err.println("FakeServer iteration failed (continuing): " + t);
                        t.printStackTrace();
                    }
                }
            } finally {
                alive = false;
            }
        }

        private void handleLine(String line) throws Exception {
            JSONObject msg = new JSONObject(line);
            String method = msg.optString("method", "");
            if (method.isEmpty()) return; // client result (permission answer)
            methods.add(method);
            Object id = msg.get("id");
            if ("initialize".equals(method)) {
                if (silentInit) {
                    // Wedged-but-alive: record the method, never reply.
                } else if (initError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32000,\"message\":\"init boom\"}}");
                } else {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"protocolVersion\":1}}");
                }
            } else if ("session/new".equals(method)) {
                // Distinct id per call after the first, so deleting
                // the active session observably lands on a fresh one.
                int seq = newSeq.incrementAndGet();
                String newId = seq == 1 ? sessionId : sessionId + "_n" + seq;
                JSONObject newParams = msg.optJSONObject("params");
                if (newParams != null) {
                    try { newSessionParams.add(new JSONObject(newParams.toString())); }
                    catch (Exception ignored) {}
                }
                addAgentSessionIfAbsent(newId,
                        newParams == null ? "" : newParams.optString("cwd", ""));
                send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"sessionId\":\""
                    + newId + "\",\"configOptions\":" + configOptionsJson() + "}}");
            } else if ("session/load".equals(method)) {
                JSONObject loadParams = msg.optJSONObject("params");
                if (loadParams != null) {
                    try {
                        loadParamsJson.add(new JSONObject(loadParams.toString()));
                    } catch (Exception ignored) {
                    }
                }
                addAgentSessionIfAbsent(
                        loadParams == null ? "" : loadParams.optString("sessionId", ""),
                        loadParams == null ? "" : loadParams.optString("cwd", ""));
                send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                    + ",\"result\":{\"configOptions\":" + configOptionsJson() + "}}");
            } else if ("session/list".equals(method)) {
                JSONObject recorded = msg.optJSONObject("params");
                if (recorded != null) {
                    try {
                        listParams.add(new JSONObject(recorded.toString()));
                    } catch (Exception ignored) {
                    }
                }
                String cursor = recorded == null ? ""
                        : recorded.optString("cursor", "");
                awaitGate(cursor.isEmpty() ? listFirstPageGate : listPage2Gate);
                if (listError || (listPage2Error && !cursor.isEmpty())) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32000,\"message\":\""
                        + (listPage2Error && !cursor.isEmpty()
                                ? "list page 2 boom" : "list boom") + "\"}}");
                } else {
                    int offset = parseCursorOffset(cursor);
                    int from = Math.min(offset, agentSessions.size());
                    int pageSize = listPageSize <= 0
                            ? agentSessions.size() : listPageSize;
                    int to = Math.min(from + pageSize, agentSessions.size());
                    StringBuilder sessionsJson = new StringBuilder("[");
                    for (int i = from; i < to; i++) {
                        if (i > from) sessionsJson.append(",");
                        sessionsJson.append(agentSessions.get(i).toString());
                    }
                    sessionsJson.append("]");
                    String nextCursor = to < agentSessions.size()
                            ? ",\"nextCursor\":\"offset:" + to + "\"" : "";
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"sessions\":" + sessionsJson + nextCursor + "}}");
                }
            } else if ("session/delete".equals(method)) {
                JSONObject recorded = msg.optJSONObject("params");
                if (recorded != null) {
                    try {
                        deleteParams.add(new JSONObject(recorded.toString()));
                    } catch (Exception ignored) {
                    }
                }
                if (deleteError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32000,\"message\":\"delete boom\"}}");
                } else {
                    String deleteId = recorded == null ? ""
                            : recorded.optString("sessionId", "");
                    for (JSONObject entry : agentSessions) {
                        if (deleteId.equals(entry.optString("sessionId", ""))) {
                            agentSessions.remove(entry);
                        }
                    }
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{}}");
                }
            } else if ("session/set_config_option".equals(method)) {
                JSONObject recorded = msg.optJSONObject("params");
                if (recorded != null) {
                    try {
                        setConfigParams.add(new JSONObject(recorded.toString()));
                    } catch (Exception ignored) {
                    }
                }
                if (setConfigError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32000,\"message\":\"set_config boom\"}}");
                } else {
                    JSONObject params = msg.optJSONObject("params");
                    String configId = params == null ? "" : params.optString("configId", "");
                    String value = params == null ? "" : params.optString("value", "");
                    if ("model".equals(configId)) modelValue = value;
                    else if ("effort".equals(configId)) effortValue = value;
                    else if ("mode".equals(configId)) modeValue = value;
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"configOptions\":" + configOptionsJson() + "}}");
                }
            } else if ("session/fork".equals(method)) {
                JSONObject recorded = msg.optJSONObject("params");
                if (recorded != null) {
                    try {
                        forkParams.add(new JSONObject(recorded.toString()));
                    } catch (Exception ignored) {
                    }
                }
                if (forkError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32602,\"message\":\"fork boom\"}}");
                } else {
                    String sourceId = recorded == null ? ""
                            : recorded.optString("sessionId", "");
                    String forkId = sourceId + "_fork";
                    addAgentSessionIfAbsent(forkId,
                            recorded == null ? "" : recorded.optString("cwd", ""));
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{\"sessionId\":\""
                        + forkId + "\",\"configOptions\":" + configOptionsJson() + "}}");
                }
            } else if ("session/resume".equals(method)) {
                JSONObject recorded = msg.optJSONObject("params");
                if (recorded != null) {
                    try {
                        resumeParams.add(new JSONObject(recorded.toString()));
                    } catch (Exception ignored) {
                    }
                }
                if (resumeError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32602,\"message\":\"resume boom\"}}");
                } else {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"configOptions\":" + configOptionsJson() + "}}");
                }
            } else if ("session/close".equals(method)) {
                JSONObject recorded = msg.optJSONObject("params");
                if (recorded != null) {
                    try {
                        closeParams.add(new JSONObject(recorded.toString()));
                    } catch (Exception ignored) {
                    }
                }
                if (closeError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32602,\"message\":\"close boom\"}}");
                } else {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{}}");
                }
            } else if ("_session/steering".equals(method)) {
                JSONObject recorded = msg.optJSONObject("params");
                if (recorded != null) {
                    try {
                        steeringParams.add(new JSONObject(recorded.toString()));
                    } catch (Exception ignored) {
                    }
                }
                if (steerError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32603,\"message\":\"steer boom\"}}");
                } else if ("promptRequired".equals(steerOutcome)) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"outcome\":\"promptRequired\",\"reason\":\"noRunningTurn\"}}");
                } else {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"outcome\":\"injected\"}}");
                }
            } else if ("session/prompt".equals(method)) {
                JSONObject recordedPrompt = msg.optJSONObject("params");
                if (recordedPrompt != null) {
                    try {
                        promptParams.add(new JSONObject(recordedPrompt.toString()));
                    } catch (Exception ignored) {
                    }
                }
                if (promptTitle != null) {
                    JSONObject promptParams = msg.optJSONObject("params");
                    String promptedId = promptParams == null ? ""
                            : promptParams.optString("sessionId", "");
                    if (promptedId.isEmpty()) promptedId = sessionId;
                    for (JSONObject entry : agentSessions) {
                        if (promptedId.equals(entry.optString("sessionId", ""))) {
                            entry.put("title", promptTitle);
                        }
                    }
                }
                send("{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":"
                    + "{\"sessionId\":\"" + sessionId + "\",\"update\":{\"sessionUpdate\":\"agent_message_chunk\"}}}");
                if (promptGate != null) {
                    // #40: hold the prompt in flight -- return to the
                    // read loop (so session/list stays answerable)
                    // and let a releaser thread send the result only
                    // once the test opens the gate. promptTitle was
                    // already stamped above, i.e. the title is
                    // semantic at prompt start, before completion.
                    if (promptEntered != null) promptEntered.countDown();
                    final Object promptId = id;
                    final boolean error = promptError;
                    final CountDownLatch gate = promptGate;
                    Thread releaser = new Thread(new Runnable() {
                        @Override public void run() {
                            awaitGate(gate);
                            try {
                                if (error) {
                                    send("{\"jsonrpc\":\"2.0\",\"id\":" + promptId
                                        + ",\"error\":{\"code\":-32003,\"message\":\"quota test error\"}}");
                                } else {
                                    send("{\"jsonrpc\":\"2.0\",\"id\":" + promptId
                                        + ",\"result\":{\"stopReason\":\""
                                        + promptStopReason + "\"}}");
                                }
                            } catch (Exception ignored) {
                                // Backend gone (test teardown): nothing
                                // to deliver the result to.
                            }
                        }
                    }, "fake-acp-prompt-gate");
                    releaser.setDaemon(true);
                    releaser.start();
                } else if (promptError) {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"error\":{\"code\":-32003,\"message\":\"quota test error\"}}");
                } else {
                    send("{\"jsonrpc\":\"2.0\",\"id\":" + id
                        + ",\"result\":{\"stopReason\":\"" + promptStopReason + "\"}}");
                }
            }
        }
    }

    static final class FakeHandle implements SamuraBackend.AcpHandle {
        final AcpClient client;
        final AcpTransport transport;
        final AtomicBoolean alive = new AtomicBoolean(true);
        final FakeServer server;
        volatile boolean destroyed;

        FakeHandle(AcpClient client, AcpTransport transport, FakeServer server) {
            this.client = client;
            this.transport = transport;
            this.server = server;
        }

        @Override public AcpClient client() { return client; }
        @Override public boolean isAlive() { return alive.get() && !destroyed; }

        // Closing the transport EOFs the reader thread, shuts down its
        // timeout scheduler, and EOFs the fake server's stdin so its
        // thread exits too. Without this every spawn leaks both threads
        // for the JVM's life (hundreds across the full suite).
        @Override public synchronized void destroy() {
            if (destroyed) return;
            destroyed = true;
            alive.set(false);
            transport.close();
        }
    }

    static final class FakeFactory implements SamuraBackend.AcpHandleFactory {
        final List<String> events;
        final List<FakeHandle> handles = new CopyOnWriteArrayList<>();
        final List<File> binaries = new CopyOnWriteArrayList<>();
        final AtomicInteger counter = new AtomicInteger();
        volatile boolean promptError;
        volatile String promptStopReason = "end_turn";
        volatile String promptTitle;
        /** #40: forwarded to each spawned FakeServer (see there). */
        volatile CountDownLatch promptGate;
        volatile CountDownLatch promptEntered;
        volatile boolean initError;
        volatile boolean silentInit;
        volatile boolean spawnThrows;
        volatile long requestTimeoutMs = AcpClient.DEFAULT_REQUEST_TIMEOUT_MS;
        volatile boolean listError;
        volatile boolean listPage2Error;
        volatile int listPageSize = 1000;
        final List<JSONObject> seedListSessions = new CopyOnWriteArrayList<>();

        FakeFactory(List<String> events) { this.events = events; }

        @Override
        public SamuraBackend.AcpHandle spawn(BackendListener listener, File binary)
                throws Exception {
            events.add("spawn");
            binaries.add(binary);
            if (spawnThrows) {
                throw new Exception("spawn boom");
            }
            PipedInputStream clientIn = new PipedInputStream();
            PipedOutputStream serverOut = new PipedOutputStream(clientIn);
            PipedOutputStream clientOut = new PipedOutputStream();
            PipedInputStream serverIn = new PipedInputStream(clientOut);
            String sid = "ses_" + counter.incrementAndGet();
            FakeServer server = new FakeServer(serverIn, serverOut, promptError, sid);
            server.promptTitle = promptTitle;
            server.promptStopReason = promptStopReason;
            server.promptGate = promptGate;
            server.promptEntered = promptEntered;
            server.initError = initError;
            server.silentInit = silentInit;
            server.listError = listError;
            server.listPage2Error = listPage2Error;
            server.listPageSize = listPageSize;
            for (JSONObject seed : seedListSessions) {
                try {
                    server.agentSessions.add(new JSONObject(seed.toString()));
                } catch (Exception ignored) {
                }
            }
            server.start();
            AcpTransport transport = new AcpTransport(clientIn, clientOut);
            AcpClient client = new AcpClient(transport, listener, requestTimeoutMs);
            transport.start();
            FakeHandle h = new FakeHandle(client, transport, server);
            handles.add(h);
            return h;
        }

        FakeServer server(int i) { return handles.get(i).server; }
    }

    volatile RecordingBinaryPort lastProvisioner;
    volatile ProvisioningState lastState;

    private SamuraBackend backend(List<String> events, FakeFactory factory,
                                  SessionRegistry registry, RecordingListener listener) {
        return backend(events, factory, registry, listener, 50);
    }

    private SamuraBackend backend(List<String> events, FakeFactory factory,
                                  SessionRegistry registry, RecordingListener listener,
                                  long provisionRetryMs) {
        lastProvisioner = new RecordingBinaryPort(events);
        lastState = new ProvisioningState();
        return new SamuraBackend(
            lastProvisioner, factory, registry,
            () -> events.add("sweep"),
            () -> events.add("respawn-sweep"),
            () -> events.add("second-stage"),
            new File("/tmp/sam-bt-home"), listener, 50, provisionRetryMs, lastState);
    }

    private static void await(String what, BooleanSupplier cond) throws Exception {
        long startMs = System.currentTimeMillis();
        long deadline = startMs + 30000;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            Thread.sleep(25);
        }
        long elapsedMs = System.currentTimeMillis() - startMs;
        System.err.println("await timed out after " + elapsedMs + "ms waiting for: " + what);
        fail("timed out waiting for " + what + " after " + elapsedMs + "ms");
    }

    interface BooleanSupplier { boolean getAsBoolean(); }

    private static long initFailureCount(RecordingListener listener) {
        return listener.statuses.stream()
                .filter(s -> s.contains("acp initialize failed")).count();
    }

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
            assertEquals("provision", events.get(2));
            await("spawn with provisioned binary", () -> !factory.binaries.isEmpty());
            assertEquals(lastProvisioner.binary, factory.binaries.get(0));
            await("prune after initialize", () -> lastProvisioner.prunedDir != null);
            assertEquals(new File(lastProvisioner.runtimeRoot, "versions/2.3.2"),
                lastProvisioner.prunedDir);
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
    public void promptSuccessFiresOnPromptFinishedWithStopReason() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            String sessionId = backend.getActiveSessionId();
            backend.sendPrompt(sessionId, "hi");
            await("prompt finished", () -> listener.promptFinishedReasons.contains("end_turn"));
            assertTrue(listener.promptFinishedSessions.contains(sessionId));
            assertTrue(listener.promptOutcomes.contains(
                    BackendListener.PromptOutcome.SUCCESS));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void promptCancelStopReasonFiresCancelledOutcome() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptStopReason = "cancel";
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            backend.sendPrompt(backend.getActiveSessionId(), "hi");
            await("cancelled outcome", () -> listener.promptOutcomes.contains(
                    BackendListener.PromptOutcome.CANCELLED));
            assertTrue(listener.promptFinishedReasons.contains("cancel"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void nonNormalStopReasonFiresFailedOutcome() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptStopReason = "max_tokens";
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            backend.sendPrompt(backend.getActiveSessionId(), "hi");
            await("failed outcome", () -> listener.promptOutcomes.contains(
                    BackendListener.PromptOutcome.FAILED));
            assertTrue(listener.promptFinishedReasons.contains("max_tokens"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void promptTerminalDiscardsPendingPermissionsForSession() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            String sessionId = backend.getActiveSessionId();
            FakeServer server = factory.server(0);
            server.sendLine("{\"jsonrpc\":\"2.0\",\"id\":101,"
                + "\"method\":\"session/request_permission\",\"params\":"
                + "{\"sessionId\":\"" + sessionId + "\",\"options\":[]}}");
            server.sendLine("{\"jsonrpc\":\"2.0\",\"id\":102,"
                + "\"method\":\"session/request_permission\",\"params\":"
                + "{\"sessionId\":\"ses_other\",\"options\":[]}}");
            await("pending snapshots", () -> backend.pendingPermissionSnapshots().size() == 2);

            backend.sendPrompt(sessionId, "hi");
            await("prompt finished", () -> listener.promptFinishedSessions.contains(sessionId));
            List<JSONObject> snaps = backend.pendingPermissionSnapshots();
            assertEquals(1, snaps.size());
            assertEquals("ses_other", snaps.get(0).optString("sessionId"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void promptCompletionRefreshesGeneratedTitleWithoutManualRefresh()
            throws Exception {
        // #24: the fake agent generates a semantic title while handling
        // the prompt; prompt completion alone (no manual refresh, no
        // sheet) must schedule a session/list refresh that merges the
        // new title into the registry and fires onAgentSessionsRefreshed.
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptTitle = "Model identifier check";
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        // Injected short delays keep the test off the production 2s/10s.
        backend.titleRefreshDelaysMs = new long[]{100L, 300L};
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            await("initial refresh settled untitled", () ->
                    backend.getAgentSessions().stream()
                            .anyMatch(i -> sessionId.equals(i.sessionId))
                            && registry.get(sessionId) != null
                            && registry.get(sessionId).title == null);
            final int refreshedBeforePrompt = listener.agentSessionsRefreshed.size();

            backend.sendPrompt(sessionId, "hi");

            await("prompt finished", () -> listener.promptFinishedReasons.contains("end_turn"));
            // No refreshAgentSessions() call anywhere in this test: the
            // title can only reach the registry via the scheduled
            // post-prompt refresh's apply path.
            await("registry title refreshed after prompt", () -> {
                SessionRegistry.SessionInfo info = registry.get(sessionId);
                return info != null && "Model identifier check".equals(info.title);
            });
            assertTrue("onAgentSessionsRefreshed must fire after the prompt",
                    listener.agentSessionsRefreshed.size() > refreshedBeforePrompt);
            assertTrue("a post-prompt snapshot must carry the generated title",
                    listener.agentSessionsRefreshed.stream().anyMatch(s -> {
                        Integer idx = indexOfSession(s, sessionId);
                        return idx != null
                                && "Model identifier check".equals(s.get(idx).title);
                    }));
            assertEquals("Model identifier check",
                    backend.getAgentSessions().stream()
                            .filter(i -> sessionId.equals(i.sessionId))
                            .findFirst().get().title);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void promptStartRefreshLandsTitleBeforePromptCompletion() throws Exception {
        // #40: the fake agent stamps the semantic title as soon as it
        // receives the prompt but withholds the prompt result behind
        // a gate, so the prompt is still in flight when the title
        // becomes available. The during-prompt refresh (scheduled at
        // prompt start) must land the title in the registry and fire
        // onAgentSessionsRefreshed BEFORE any prompt-completion
        // callback -- with the finish-time backstop pushed 60s out,
        // it cannot be the thing that lands the title here.
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptTitle = "Mid generation title";
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        backend.titleRefreshInFlightDelaysMs = new long[]{100L, 500L};
        backend.titleRefreshDelaysMs = new long[]{60000L};
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            await("initial refresh settled untitled", () ->
                    backend.getAgentSessions().stream()
                            .anyMatch(i -> sessionId.equals(i.sessionId))
                            && registry.get(sessionId) != null
                            && registry.get(sessionId).title == null);
            final int refreshedBeforePrompt = listener.agentSessionsRefreshed.size();

            backend.sendPrompt(sessionId, "hi");

            assertTrue("gated prompt received and held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));
            await("registry title during generation", () -> {
                SessionRegistry.SessionInfo info = registry.get(sessionId);
                return info != null && "Mid generation title".equals(info.title);
            });
            assertTrue("title landed while the prompt is still in flight: "
                            + "no prompt-completion callback may have fired yet",
                    listener.promptFinishedSessions.isEmpty());
            assertTrue("onAgentSessionsRefreshed must fire before prompt completion",
                    listener.agentSessionsRefreshed.size() > refreshedBeforePrompt);
            assertTrue("a during-prompt snapshot must carry the generated title",
                    listener.agentSessionsRefreshed.stream().anyMatch(s -> {
                        Integer idx = indexOfSession(s, sessionId);
                        return idx != null
                                && "Mid generation title".equals(s.get(idx).title);
                    }));

            // Releasing the gate lets the prompt finish normally; the
            // finish-time lifecycle is untouched by the early refresh.
            factory.promptGate.countDown();
            await("prompt finished after gate release",
                    () -> listener.promptFinishedReasons.contains("end_turn"));
            assertTrue(listener.promptFinishedSessions.contains(sessionId));
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void promptErrorFiresOnPromptFinishedAndStillEmitsStatus() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptError = true;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            String sessionId = backend.getActiveSessionId();
            backend.sendPrompt(sessionId, "hi");
            await("prompt finished with error", () ->
                listener.promptFinishedReasons.contains("quota test error"));
            assertTrue(listener.promptFinishedSessions.contains(sessionId));
            assertTrue(listener.promptOutcomes.contains(
                    BackendListener.PromptOutcome.FAILED));
            // Existing contract: the error also surfaces as a status line.
            assertTrue(listener.statuses.stream()
                .anyMatch(s -> s.contains("prompt error") && s.contains("quota test error")));
            assertTrue(factory.handles.get(0).isAlive());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void sendPromptWhenAcpNotRunningFiresOnPromptFinished() throws Exception {
        // Handle is null (backend never started): the dead-handle branch
        // must still finish the prompt lifecycle so the screen cannot
        // wedge in the in-flight state.
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, new SessionRegistry(new MemStore()), listener);
        backend.sendPrompt("ses_dead", "hi");
        assertTrue(listener.promptFinishedSessions.contains("ses_dead"));
        assertTrue(listener.promptFinishedReasons.contains("acp not running"));
        assertTrue(listener.promptOutcomes.contains(
                BackendListener.PromptOutcome.FAILED));
        assertTrue(listener.statuses.stream()
            .anyMatch(s -> s.contains("acp not running")));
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
            assertTrue("watcher signals handle loss", listener.handleLostCount.get() >= 1);
            assertTrue("respawn must re-provision", lastProvisioner.ensureCalls.get() >= 2);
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
    public void provisionFailureSurfacesStatusAndDoesNotSpawn() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProvisioner.ready = false;
        try {
            backend.start();
            await("binary unavailable status", () -> listener.statuses.stream()
                .anyMatch(s -> s.contains("opencode binary unavailable")));
            assertTrue(factory.handles.isEmpty());
            await("provision retried by watcher", () -> lastProvisioner.ensureCalls.get() >= 2);
            assertTrue(factory.handles.isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void downloadFailurePausesThenSuccessBecomesReady() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProvisioner.ready = false;
        lastProvisioner.failureKind = BinaryProvisioner.Result.FailureKind.DOWNLOAD;
        try {
            backend.start();
            await("paused download state", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.OPENCODE_DOWNLOAD
                        && s.paused
                        && "Waiting for connection…".equals(s.detail);
            });
            assertTrue(factory.handles.isEmpty());
            lastProvisioner.ready = true;
            await("READY after successful spawn/initialize",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void checksumFailuresHaltAfterThreeUntilRetryProvisioning() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProvisioner.ready = false;
        lastProvisioner.failureKind = BinaryProvisioner.Result.FailureKind.CHECKSUM;
        try {
            backend.start();
            await("FAILED after three checksum failures", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.FAILED
                        && s.retryable
                        && "Download keeps failing verification".equals(s.detail);
            });
            assertEquals(3, lastProvisioner.ensureCalls.get());
            Thread.sleep(400);
            assertEquals("halted backend must not provision again",
                    3, lastProvisioner.ensureCalls.get());
            assertTrue(factory.handles.isEmpty());
            lastProvisioner.ready = true;
            backend.retryProvisioning();
            await("READY after retryProvisioning",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            assertTrue(lastProvisioner.ensureCalls.get() >= 4);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void initializeFailuresHaltAfterFiveUntilRetryProvisioning() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.initError = true;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("FAILED after five initialize failures", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.FAILED
                        && s.retryable
                        && "OpenCode keeps failing to start".equals(s.detail);
            });
            Thread.sleep(400);
            assertEquals(5, factory.handles.size());
            assertEquals(5, lastProvisioner.ensureCalls.get());
            factory.initError = false;
            backend.retryProvisioning();
            await("READY after retryProvisioning",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            assertTrue(factory.handles.size() >= 6);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void successResetsChecksumCounter() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        // 300 ms provision retry widens the observation windows below
        // (watcher natural retries accumulate the counter; retryProvisioning
        // is not used to drive attempts, it would reset the counter itself).
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener, 300);
        lastProvisioner.ready = false;
        lastProvisioner.failureKind = BinaryProvisioner.Result.FailureKind.CHECKSUM;
        try {
            backend.start();
            await("two checksum failures paused", () ->
                    lastProvisioner.ensureCalls.get() >= 2
                            && lastState.snapshot().paused
                            && "Download verification failed — retrying"
                                    .equals(lastState.snapshot().detail));
            lastProvisioner.ready = true;
            await("READY after success",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            await("active session", () -> backend.getActiveSessionId() != null);
            int ensureBeforeKill = lastProvisioner.ensureCalls.get();
            lastProvisioner.ready = false;
            factory.handles.get(factory.handles.size() - 1).alive.set(false);
            await("first checksum failure after success is paused, not FAILED", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return lastProvisioner.ensureCalls.get() > ensureBeforeKill
                        && s.phase == ProvisioningState.Phase.OPENCODE_DOWNLOAD
                        && s.paused
                        && "Download verification failed — retrying".equals(s.detail);
            });
            assertEquals(ProvisioningState.Phase.OPENCODE_DOWNLOAD,
                    lastState.snapshot().phase);
            lastProvisioner.ready = true;
            await("READY again",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void initializeSuccessResetsInitFailureCounter() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.initError = true;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("two initialize failures",
                    () -> initFailureCount(listener) >= 2);
            factory.initError = false;
            await("READY after initialize success",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            await("active session", () -> backend.getActiveSessionId() != null);
            long errorsBeforeKill = initFailureCount(listener);
            factory.initError = true;
            factory.handles.get(factory.handles.size() - 1).alive.set(false);
            await("three initialize failures after success",
                    () -> initFailureCount(listener) >= errorsBeforeKill + 3);
            // Without the reset on initialize success the counter would be
            // >= 5 here and the state FAILED/halted.
            assertEquals(ProvisioningState.Phase.PREPARING,
                    lastState.snapshot().phase);
            factory.initError = false;
            backend.retryProvisioning();
            await("READY again",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void retryDuringBlockingProvisionSpawnsExactlyOnce() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        BlockingBinaryPort provisioner = new BlockingBinaryPort();
        ProvisioningState state = new ProvisioningState();
        SamuraBackend backend = new SamuraBackend(
            provisioner, factory, new SessionRegistry(new MemStore()),
            () -> { }, () -> { }, () -> { },
            new File("/tmp/sam-bt-home"), listener, 50, 50, state);
        // backend.start() spawns the fake pipes on this thread, which
        // java.io pipes register as the writer thread for both
        // directions; it must stay alive for the whole test or reads
        // fail "Write end dead" once a buffer drains. Parked after
        // start() returns (holding no backend locks: start() has
        // returned and the watcher is a separate thread), released in
        // finally after backend.stop().
        CountDownLatch keepAlive = new CountDownLatch(1);
        Thread starter = new Thread(() -> {
            backend.start();
            try {
                keepAlive.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }, "samura-test-start");
        starter.start();
        try {
            assertTrue("blocking ensureInstalled entered within 30s",
                    provisioner.entered.await(30, TimeUnit.SECONDS));
            // Retries while the attempt is in flight (blocked in ensure on
            // the starter thread) must return promptly and coalesce: no
            // second ensure/spawn may be initiated from the retry path.
            Thread retryer = new Thread(() -> {
                backend.retryProvisioning();
                backend.retryProvisioning();
                backend.retryProvisioning();
            }, "samura-test-retry");
            retryer.start();
            retryer.join(5000);
            assertFalse("retryProvisioning must not block on in-flight provisioning",
                    retryer.isAlive());
            assertEquals(1, provisioner.ensureCalls.get());
            assertTrue(factory.handles.isEmpty());

            provisioner.release.countDown();
            await("READY after release",
                    () -> state.snapshot().phase == ProvisioningState.Phase.READY);
            long activeDeadline = System.currentTimeMillis() + 30000;
            while (backend.getActiveSessionId() == null
                    && System.currentTimeMillis() < activeDeadline) {
                Thread.sleep(25);
            }
            if (backend.getActiveSessionId() == null) {
                Object server0Methods = factory.handles.isEmpty()
                    ? "<no handles>" : factory.server(0).methods;
                Object server0Alive = factory.handles.isEmpty()
                    ? "<no handles>" : factory.server(0).alive;
                Object server0Death = factory.handles.isEmpty()
                    ? "<no handles>" : factory.server(0).death;
                fail("timed out waiting for active session after 30000ms"
                    + " statuses=" + listener.statuses
                    + " server0Methods=" + server0Methods
                    + " serverAlive=" + server0Alive
                    + " serverDeath=" + server0Death
                    + " ensureCalls=" + provisioner.ensureCalls.get()
                    + " statePhase=" + state.snapshot().phase
                    + " stateDetail=" + state.snapshot().detail
                    + " handles=" + factory.handles.size());
            }
            assertEquals(1, factory.handles.size());
            assertEquals(1, provisioner.ensureCalls.get());

            // Double-tap while the handle is alive: still no second spawn.
            backend.retryProvisioning();
            backend.retryProvisioning();
            Thread.sleep(400);
            assertEquals(1, factory.handles.size());
            assertEquals(1, provisioner.ensureCalls.get());
        } finally {
            provisioner.release.countDown();
            backend.stop();
            keepAlive.countDown();
            starter.join(5000);
        }
    }

    @Test
    public void provisionFailureAfterPreparingPublishesPausedDownloadState() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.initError = true;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("PREPARING after initialize failure", () ->
                    lastState.snapshot().phase == ProvisioningState.Phase.PREPARING
                            && initFailureCount(listener) >= 1);
            // Next attempt enters from PREPARING (entry guard skips
            // beginDownload) and now fails provisioning: the paused state
            // must still be published in the OPENCODE_DOWNLOAD phase.
            lastProvisioner.ready = false;
            lastProvisioner.failureKind = BinaryProvisioner.Result.FailureKind.DOWNLOAD;
            await("OPENCODE_DOWNLOAD paused after provision failure", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.OPENCODE_DOWNLOAD
                        && s.paused
                        && "Waiting for connection…".equals(s.detail);
            });
            lastProvisioner.ready = true;
            factory.initError = false;
            await("READY after recovery",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void previousVersionBinaryIsSpawnedWhenPinUnavailable() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProvisioner.previous = true;
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            assertEquals(lastProvisioner.prevBinary, factory.binaries.get(0));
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
            new RecordingBinaryPort(events), factory, new SessionRegistry(new MemStore()),
            () -> { attempts.incrementAndGet(); throw new RuntimeException("sweep boom"); },
            () -> { },
            () -> { }, new File("/tmp/sam-bt-home"), listener, 50, new ProvisioningState());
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
    public void startCreatesMissingHomeAndTmp() throws Exception {
        // Fresh installs have no $HOME; second-stage and acp spawns use it
        // as cwd and ProcessBuilder.start() throws error=2 if missing.
        File home = new File("/tmp/sam-bt-home-fix-test");
        deleteRecursive(home);
        assertFalse(home.exists());
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = new SamuraBackend(
            new RecordingBinaryPort(events), factory, new SessionRegistry(new MemStore()),
            () -> events.add("sweep"),
            () -> events.add("respawn-sweep"),
            () -> events.add("second-stage"),
            home, listener, 50, 50, new ProvisioningState());
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            assertTrue(home.isDirectory());
            assertTrue(new File(home, "tmp").isDirectory());
        } finally {
            backend.stop();
        }
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) {
            for (File kid : kids) deleteRecursive(kid);
        }
        f.delete();
    }

    @Test
    public void provisionRuntimeExceptionPausesThenSuccessBecomesReady() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        // Wide retry window so the paused state is observable before any retry.
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener, 500);
        lastProvisioner.throwOnEnsure = true;
        try {
            backend.start();
            await("paused download state after provisioner RuntimeException", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.OPENCODE_DOWNLOAD
                        && s.paused
                        && "Waiting for connection…".equals(s.detail);
            });
            assertTrue(listener.statuses.stream()
                .anyMatch(s -> s.contains("opencode provisioning failed")
                        && s.contains("provision boom")));
            assertTrue(factory.handles.isEmpty());
            lastProvisioner.throwOnEnsure = false;
            await("READY after provisioner stops throwing",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void provisionRuntimeExceptionsHaltAfterThreeUntilRetryProvisioning() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProvisioner.throwOnEnsure = true;
        try {
            backend.start();
            await("FAILED after three provisioner RuntimeExceptions", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.FAILED
                        && s.retryable
                        && "OpenCode download keeps failing".equals(s.detail)
                        && s.failedPhase == null;
            });
            assertEquals(3, lastProvisioner.ensureCalls.get());
            Thread.sleep(400);
            assertEquals("halted backend must not provision again",
                    3, lastProvisioner.ensureCalls.get());
            assertTrue(factory.handles.isEmpty());
            lastProvisioner.throwOnEnsure = false;
            backend.retryProvisioning();
            await("READY after retryProvisioning",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            assertTrue(lastProvisioner.ensureCalls.get() >= 4);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void terminalFailureHaltsImmediatelyUntilRetryProvisioning() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProvisioner.ready = false;
        lastProvisioner.failureKind = BinaryProvisioner.Result.FailureKind.TERMINAL;
        try {
            backend.start();
            await("FAILED immediately on TERMINAL failure", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.FAILED
                        && s.retryable
                        && "no binary".equals(s.detail);
            });
            assertEquals(1, lastProvisioner.ensureCalls.get());
            Thread.sleep(400);
            assertEquals("halted backend must not provision again",
                    1, lastProvisioner.ensureCalls.get());
            assertTrue(factory.handles.isEmpty());
            lastProvisioner.ready = true;
            backend.retryProvisioning();
            await("READY after retryProvisioning",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            assertTrue(lastProvisioner.ensureCalls.get() >= 2);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void extractFailurePausesThenSuccessBecomesReady() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        lastProvisioner.ready = false;
        lastProvisioner.failureKind = BinaryProvisioner.Result.FailureKind.EXTRACT;
        try {
            backend.start();
            await("paused download state on EXTRACT failure", () -> {
                ProvisioningState.Snapshot s = lastState.snapshot();
                return s.phase == ProvisioningState.Phase.OPENCODE_DOWNLOAD
                        && s.paused
                        && "no binary".equals(s.detail);
            });
            assertTrue(factory.handles.isEmpty());
            lastProvisioner.ready = true;
            await("READY after successful spawn/initialize",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void spawnFailureCountsAndRecoversWhenSpawnSucceeds() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.spawnThrows = true;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("repeated spawn failures surface as status", () ->
                    listener.statuses.stream()
                        .filter(s -> s.contains("acp spawn failed")
                                && s.contains("spawn boom")).count() >= 2);
            assertEquals(ProvisioningState.Phase.PREPARING,
                    lastState.snapshot().phase);
            assertTrue(factory.handles.isEmpty());
            factory.spawnThrows = false;
            await("READY after spawn succeeds",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void initializeTimeoutFiresErrorAndCountsAsInitFailure() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        // Wedged-but-alive server: never answers initialize.
        factory.silentInit = true;
        factory.requestTimeoutMs = 200;
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("initialize timeout error callback fires", () ->
                    listener.statuses.stream().anyMatch(s ->
                        s.contains("acp initialize failed") && s.contains("timed out")));
            // Init-failure counting proceeds: the watcher respawns.
            await("second spawn after initialize timeout",
                    () -> factory.handles.size() >= 2);
            factory.silentInit = false;
            await("READY after server answers initialize again",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
        } finally {
            backend.stop();
        }
    }

    private static String currentValueOf(List<ConfigOptionInfo> options, String id) {
        ConfigOptionInfo info = ConfigOptionInfo.findById(options, id);
        return info == null ? null : info.currentValue;
    }

    @Test
    public void configOptionsCapturedFromNewSession() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("config options captured from session/new",
                    () -> !backend.getConfigOptions(sid).isEmpty());
            List<ConfigOptionInfo> options = backend.getConfigOptions(sid);
            assertEquals(3, options.size());
            assertEquals("google/gemini-3.5-flash-lite", currentValueOf(options, "model"));
            assertEquals("default", currentValueOf(options, "effort"));
            assertEquals("build", currentValueOf(options, "mode"));
            ConfigOptionInfo model = ConfigOptionInfo.findById(options, "model");
            assertEquals("thought_level",
                    ConfigOptionInfo.findById(options, "effort").category);
            assertEquals(2, model.options.size());
            assertEquals("google/Gemini 3.5 Flash Lite", model.labelForCurrent());
            assertTrue(backend.getConfigOptions(null).isEmpty());
            assertTrue(backend.getConfigOptions("ses_unknown").isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void configOptionsCapturedFromLoadSession() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        SessionRegistry registry = new SessionRegistry(new MemStore());
        registry.put(new SessionRegistry.SessionInfo("ses_old", "/work/proj", "Old"));
        registry.setActive("ses_old");
        registry.save();
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("config options captured from session/load",
                    () -> !backend.getConfigOptions("ses_old").isEmpty());
            assertEquals("build", currentValueOf(
                    backend.getConfigOptions("ses_old"), "mode"));
            await("config changed fired for loaded session",
                    () -> listener.configChangedSessions.contains("ses_old"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void setConfigOptionSuccessUpdatesStateAndFiresOnConfigChanged() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial config changed callback",
                    () -> listener.configChangedSessions.contains(sid));
            final int before = listener.configChangedSessions.size();
            backend.setConfigOption(sid, "mode", "plan");
            await("config changed callback for set", () ->
                    listener.configChangedSessions.size() > before
                        && "plan".equals(currentValueOf(
                            listener.configChangedOptions
                                .get(listener.configChangedOptions.size() - 1), "mode")));
            assertTrue(factory.server(0).methods.contains("session/set_config_option"));
            assertEquals(1, factory.server(0).setConfigParams.size());
            JSONObject forwarded = factory.server(0).setConfigParams.get(0);
            assertEquals(sid, forwarded.optString("sessionId", ""));
            assertEquals("mode", forwarded.optString("configId", ""));
            assertEquals("plan", forwarded.optString("value", ""));
            assertEquals("plan", currentValueOf(backend.getConfigOptions(sid), "mode"));
            assertEquals("Plan", ConfigOptionInfo.findById(
                    backend.getConfigOptions(sid), "mode").labelForCurrent());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void manualModelSwitchConfirmedRemembersModelForNewSessions()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial config changed callback",
                    () -> listener.configChangedSessions.contains(sid));
            assertNull(registry.getRememberedModelId());
            backend.setConfigOption(sid, "model", "google/gemini-2.5-flash-lite");
            await("remembered model after confirmed switch", () ->
                    "google/gemini-2.5-flash-lite".equals(
                            registry.getRememberedModelId()));
            assertEquals("google/gemini-2.5-flash-lite",
                    store.map.get("sessions.rememberedModel.v1"));
            backend.setConfigOption(sid, "mode", "plan");
            await("mode switch confirmed", () ->
                    "plan".equals(currentValueOf(backend.getConfigOptions(sid), "mode")));
            assertEquals("google/gemini-2.5-flash-lite",
                    registry.getRememberedModelId());
            backend.setConfigOption(sid, "model", "google/gemini-3.5-flash-lite");
            await("remembered model updated by later manual switch", () ->
                    "google/gemini-3.5-flash-lite".equals(
                            registry.getRememberedModelId()));
            assertEquals("google/gemini-3.5-flash-lite",
                    store.map.get("sessions.rememberedModel.v1"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void manualModelSwitchFailureLeavesRememberedModelUnchanged()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial config changed callback",
                    () -> listener.configChangedSessions.contains(sid));
            factory.server(0).setConfigError = true;
            backend.setConfigOption(sid, "model", "google/gemini-2.5-flash-lite");
            await("model switch failure status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/set_config_option failed [")
                            && s.contains(sid)
                            && s.contains("set_config boom")));
            Thread.sleep(250);
            assertNull(registry.getRememberedModelId());
            assertNull(store.map.get("sessions.rememberedModel.v1"));
            assertEquals("google/gemini-3.5-flash-lite",
                    currentValueOf(backend.getConfigOptions(sid), "model"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void newSessionAppliesRememberedModelAndConfirmsChip()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            await("initial config captured",
                    () -> !backend.getConfigOptions(
                            backend.getActiveSessionId()).isEmpty());
            registry.setRememberedModelId("google/gemini-2.5-flash-lite");
            factory.server(0).modelValue = "google/gemini-3.5-flash-lite";
            final int setConfigBefore = factory.server(0).setConfigParams.size();
            backend.newSession("/tmp/sam-bt-home");
            await("new active session", () -> {
                String active = backend.getActiveSessionId();
                return active != null && !active.equals("ses_1");
            });
            final String newSid = backend.getActiveSessionId();
            await("remembered model applied to new session", () ->
                    "google/gemini-2.5-flash-lite".equals(
                            currentValueOf(backend.getConfigOptions(newSid),
                                    "model")));
            await("apply confirmed via onConfigChanged", () ->
                    listener.configChangedSessions.contains(newSid)
                            && "google/gemini-2.5-flash-lite".equals(
                                    currentValueOf(
                                            listener.configChangedOptions.get(
                                                    listener.configChangedOptions.size() - 1),
                                            "model")));
            List<JSONObject> sent = factory.server(0).setConfigParams;
            assertEquals(setConfigBefore + 1, sent.size());
            JSONObject forwarded = sent.get(sent.size() - 1);
            assertEquals(newSid, forwarded.optString("sessionId", ""));
            assertEquals("model", forwarded.optString("configId", ""));
            assertEquals("google/gemini-2.5-flash-lite",
                    forwarded.optString("value", ""));
            assertTrue(listener.configFailedIds.isEmpty());
            assertEquals("google/gemini-2.5-flash-lite",
                    registry.getRememberedModelId());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void confirmedModelSwitchRecordsRecent() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial config captured",
                    () -> !backend.getConfigOptions(sid).isEmpty());
            backend.setConfigOption(sid, "model", "google/gemini-2.5-flash-lite");
            await("confirmed switch", () -> "google/gemini-2.5-flash-lite"
                    .equals(currentValueOf(backend.getConfigOptions(sid), "model")));
            backend.setConfigOption(sid, "model", "google/gemini-3.5-flash-lite");
            await("second confirmed switch", () -> "google/gemini-3.5-flash-lite"
                    .equals(currentValueOf(backend.getConfigOptions(sid), "model")));
            assertEquals(Arrays.asList("google/gemini-3.5-flash-lite",
                    "google/gemini-2.5-flash-lite"),
                    registry.getRecentModelIds());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void failedModelSwitchDoesNotRecordRecent() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial config captured",
                    () -> !backend.getConfigOptions(sid).isEmpty());
            factory.server(0).setConfigError = true;
            backend.setConfigOption(sid, "model", "google/gemini-2.5-flash-lite");
            await("switch failed", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/set_config_option failed")));
            Thread.sleep(250);
            assertTrue(registry.getRecentModelIds().isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void rememberedModelApplyOnCreateDoesNotReorderRecent()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            await("initial config captured",
                    () -> !backend.getConfigOptions(
                            backend.getActiveSessionId()).isEmpty());
            registry.recordRecentModel("google/gemini-2.5-flash-lite");
            registry.setRememberedModelId("google/gemini-2.5-flash-lite");
            factory.server(0).modelValue = "google/gemini-3.5-flash-lite";
            backend.newSession("/tmp/sam-bt-home");
            await("remembered model applied", () -> "google/gemini-2.5-flash-lite"
                    .equals(currentValueOf(backend.getConfigOptions(
                            backend.getActiveSessionId()), "model")));
            Thread.sleep(250);
            // The internal #36 apply must not reorder last-used Recent:
            // only confirmed manual switches record.
            assertEquals(Arrays.asList("google/gemini-2.5-flash-lite"),
                    registry.getRecentModelIds());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void newSessionWithUnavailableRememberedModelStaysOnServerDefault()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            await("initial config captured",
                    () -> !backend.getConfigOptions(
                            backend.getActiveSessionId()).isEmpty());
            registry.setRememberedModelId("vendor/missing-model");
            factory.server(0).modelValue = "google/gemini-3.5-flash-lite";
            final int setConfigBefore = factory.server(0).setConfigParams.size();
            backend.newSession("/tmp/sam-bt-home");
            await("unavailable status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains(
                            "remembered model unavailable: vendor/missing-model")));
            await("new active session usable", () -> {
                String active = backend.getActiveSessionId();
                return active != null && !active.equals("ses_1")
                        && !backend.getConfigOptions(active).isEmpty();
            });
            final String newSid = backend.getActiveSessionId();
            Thread.sleep(250);
            assertEquals(setConfigBefore, factory.server(0).setConfigParams.size());
            assertEquals("google/gemini-3.5-flash-lite",
                    currentValueOf(backend.getConfigOptions(newSid), "model"));
            assertEquals("vendor/missing-model", registry.getRememberedModelId());
            assertTrue(listener.configFailedIds.isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void newSessionWithRememberedModelAlreadyCurrentSkipsApply()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            await("initial config captured",
                    () -> !backend.getConfigOptions(
                            backend.getActiveSessionId()).isEmpty());
            registry.setRememberedModelId("google/gemini-3.5-flash-lite");
            factory.server(0).modelValue = "google/gemini-3.5-flash-lite";
            final int setConfigBefore = factory.server(0).setConfigParams.size();
            backend.newSession("/tmp/sam-bt-home");
            await("new active session", () -> {
                String active = backend.getActiveSessionId();
                return active != null && !active.equals("ses_1")
                        && !backend.getConfigOptions(active).isEmpty();
            });
            final String newSid = backend.getActiveSessionId();
            Thread.sleep(250);
            assertEquals(setConfigBefore, factory.server(0).setConfigParams.size());
            assertEquals("google/gemini-3.5-flash-lite",
                    currentValueOf(backend.getConfigOptions(newSid), "model"));
            assertFalse(listener.statuses.stream().anyMatch(s ->
                    s.contains("remembered model unavailable")));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void newSessionApplyFailureStaysOnServerDefaultWithStatus()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            await("initial config captured",
                    () -> !backend.getConfigOptions(
                            backend.getActiveSessionId()).isEmpty());
            registry.setRememberedModelId("google/gemini-2.5-flash-lite");
            factory.server(0).modelValue = "google/gemini-3.5-flash-lite";
            factory.server(0).setConfigError = true;
            backend.newSession("/tmp/sam-bt-home");
            await("apply failure status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/set_config_option failed [")
                            && s.contains("set_config boom")));
            await("new active session", () -> {
                String active = backend.getActiveSessionId();
                return active != null && !active.equals("ses_1");
            });
            final String newSid = backend.getActiveSessionId();
            Thread.sleep(250);
            assertEquals("google/gemini-3.5-flash-lite",
                    currentValueOf(backend.getConfigOptions(newSid), "model"));
            assertTrue(listener.configFailedIds.isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void setConfigOptionErrorLeavesStateUnchanged() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial config changed callback",
                    () -> listener.configChangedSessions.contains(sid));
            assertEquals("build", currentValueOf(backend.getConfigOptions(sid), "mode"));
            factory.server(0).setConfigError = true;
            final int before = listener.configChangedSessions.size();
            backend.setConfigOption(sid, "mode", "plan");
            await("set error surfaces as status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/set_config_option failed [")
                            && s.contains(sid)
                            && s.contains("set_config boom")));
            await("set error fires correlated failure callback", () ->
                    listener.configFailedSessions.contains(sid)
                            && listener.configFailedIds.contains("mode")
                            && listener.configFailedMessages.contains("set_config boom"));
            Thread.sleep(250);
            assertEquals("state must not change on error (no silent divergence)",
                    before, listener.configChangedSessions.size());
            assertEquals("build", currentValueOf(backend.getConfigOptions(sid), "mode"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void setConfigOptionForwardsModelAndEffortParams() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial config changed callback",
                    () -> listener.configChangedSessions.contains(sid));

            backend.setConfigOption(sid, "model", "google/gemini-2.5-flash-lite");
            await("model switch confirmed", () ->
                    "google/gemini-2.5-flash-lite".equals(
                            currentValueOf(backend.getConfigOptions(sid), "model")));
            backend.setConfigOption(sid, "effort", "high");
            await("effort switch confirmed", () ->
                    "high".equals(
                            currentValueOf(backend.getConfigOptions(sid), "effort")));

            List<JSONObject> sent = factory.server(0).setConfigParams;
            assertEquals(2, sent.size());
            assertEquals(sid, sent.get(0).optString("sessionId", ""));
            assertEquals("model", sent.get(0).optString("configId", ""));
            assertEquals("google/gemini-2.5-flash-lite",
                    sent.get(0).optString("value", ""));
            assertEquals(sid, sent.get(1).optString("sessionId", ""));
            assertEquals("effort", sent.get(1).optString("configId", ""));
            assertEquals("high", sent.get(1).optString("value", ""));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void setConfigOptionWhenAcpNotRunningFiresConfigFailed() throws Exception {
        // Dead-handle path: must emit the correlated failure (status prefix
        // + callback) so the driver's latch can never wedge.
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
            new SessionRegistry(new MemStore()), listener);
        backend.setConfigOption("ses_dead", "mode", "plan");
        assertTrue(listener.statuses.stream()
                .anyMatch(s -> s.contains(
                        "session/set_config_option failed [ses_dead]: acp not running")));
        assertTrue(listener.configFailedSessions.contains("ses_dead"));
        assertTrue(listener.configFailedIds.contains("mode"));
        assertTrue(listener.configFailedMessages.contains("acp not running"));
        assertTrue(backend.getConfigOptions("ses_dead").isEmpty());
    }

    private static JSONObject listEntry(String id, String cwd, String title)
            throws Exception {
        JSONObject entry = new JSONObject();
        entry.put("sessionId", id);
        if (cwd != null) entry.put("cwd", cwd);
        if (title != null) entry.put("title", title);
        entry.put("updatedAt", "2026-12-15T10:08:02.566Z");
        return entry;
    }

    private static Integer indexOfSession(List<AgentSessionInfo> sessions,
                                          String sessionId) {
        for (int i = 0; i < sessions.size(); i++) {
            if (sessionId.equals(sessions.get(i).sessionId)) return i;
        }
        return null;
    }

    @Test
    public void refreshPopulatesRegistryTitlesAndAgentCache() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.seedListSessions.add(listEntry("ses_1", "/work/alpha", "Alpha title"));
        factory.seedListSessions.add(listEntry("ses_other", "/work/other", "Other title"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            // Auto-refresh after initialize/newSession lands the
            // agent titles in both the cache and the registry.
            await("agent sessions refreshed", () ->
                    backend.getAgentSessions().size() == 2
                            && !listener.agentSessionsRefreshed.isEmpty()
                            && registry.get("ses_1") != null
                            && "Alpha title".equals(registry.get("ses_1").title));
            List<AgentSessionInfo> cached = backend.getAgentSessions();
            assertEquals("ses_1", cached.get(0).sessionId);
            assertEquals("Alpha title", cached.get(0).title);
            assertEquals("/work/alpha", cached.get(0).cwd);
            assertEquals("ses_other", cached.get(1).sessionId);
            assertEquals("Alpha title", registry.get("ses_1").title);
            assertEquals("/work/alpha", registry.get("ses_1").cwd);
            // Agent-only sessions are merged into the registry too.
            assertEquals("Other title", registry.get("ses_other").title);
            assertEquals("/work/other", registry.get("ses_other").cwd);
            // The snapshot handed to listeners carries the same titles.
            List<AgentSessionInfo> notified =
                    listener.agentSessionsRefreshed.get(
                            listener.agentSessionsRefreshed.size() - 1);
            assertEquals("Alpha title", notified.get(0).title);
            // Defensive copy: clearing the result must not shrink the cache.
            cached.clear();
            assertEquals(2, backend.getAgentSessions().size());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void deleteNonActiveRemovesFromRegistryCacheAndAgent() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.seedListSessions.add(listEntry("ses_1", "/work/alpha", "Alpha title"));
        factory.seedListSessions.add(listEntry("ses_other", "/work/other", "Other title"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sid = backend.getActiveSessionId();
            await("initial refresh", () -> backend.getAgentSessions().size() == 2);
            await("config captured", () -> !backend.getConfigOptions(sid).isEmpty());

            backend.deleteSession("ses_other");

            await("registry entry removed", () -> registry.get("ses_other") == null);
            await("cache entry removed", () ->
                    indexOfSession(backend.getAgentSessions(), "ses_other") == null);
            await("agent-side entry removed", () -> factory.server(0).agentSessions.stream()
                    .noneMatch(e -> "ses_other".equals(e.optString("sessionId", ""))));
            assertEquals(1, factory.server(0).deleteParams.size());
            assertEquals("ses_other",
                    factory.server(0).deleteParams.get(0).optString("sessionId", ""));
            assertTrue(listener.agentSessionsRefreshed.stream().anyMatch(s ->
                    indexOfSession(s, "ses_other") == null && s.size() == 1));
            // Non-active delete: active session and its config stay put.
            assertEquals(sid, backend.getActiveSessionId());
            assertFalse(backend.getConfigOptions(sid).isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void deleteActiveLeavesNoSessionAndSuppressesAutoCreate() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String deleted = backend.getActiveSessionId();
            await("config captured for active session",
                    () -> !backend.getConfigOptions(deleted).isEmpty());

            backend.deleteSession(deleted);

            await("deleted session evicted", () -> registry.get(deleted) == null);
            await("No session status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("No session")));
            // True no-session state: nothing becomes active and no
            // replacement session/new is ever sent.
            Thread.sleep(400);
            assertNull(backend.getActiveSessionId());
            assertNull(registry.getActiveId());
            assertEquals(1, factory.server(0).methods.stream()
                    .filter("session/new"::equals).count());
            assertEquals(deleted,
                    factory.server(0).deleteParams.get(0).optString("sessionId", ""));
            // Stored config options for the deleted session are evicted.
            assertTrue(backend.getConfigOptions(deleted).isEmpty());
            // Suppression is set in memory and persisted.
            assertTrue(registry.isSuppressAutoCreate());
            SessionRegistry reloaded = new SessionRegistry(store);
            reloaded.load();
            assertTrue(reloaded.isSuppressAutoCreate());
            assertNull(reloaded.getActiveId());
            await("refreshed list no longer has deleted", () ->
                    indexOfSession(backend.getAgentSessions(), deleted) == null);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void suppressedAutoCreateSkipsSessionNewAndStillReachesReady() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.setSuppressAutoCreate(true);
        registry.save();
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            // READY is published by the initialize-ok consumer
            // regardless of loadOrNew having created nothing.
            await("READY despite suppression",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            Thread.sleep(400);
            assertNull(backend.getActiveSessionId());
            assertEquals(0, factory.server(0).methods.stream()
                    .filter("session/new"::equals).count());
            assertTrue(registry.isSuppressAutoCreate());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void loadSessionAndExplicitNewSessionClearSuppression() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        registry.put(new SessionRegistry.SessionInfo("ses_other", "/work/other", "Other"));
        registry.setSuppressAutoCreate(true);
        registry.save();
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("READY despite suppression",
                    () -> lastState.snapshot().phase == ProvisioningState.Phase.READY);
            assertNull(backend.getActiveSessionId());

            // Explicit load clears suppression on confirmed setActive.
            backend.loadSession("ses_other");
            await("loaded session active", () ->
                    "ses_other".equals(backend.getActiveSessionId()));
            assertFalse(registry.isSuppressAutoCreate());

            // Explicit newSession clears it on confirmed creation.
            registry.setSuppressAutoCreate(true);
            registry.save();
            backend.newSession("/tmp/sam-bt-home");
            await("explicit new session active", () -> {
                String now = backend.getActiveSessionId();
                return now != null && !now.equals("ses_other");
            });
            assertFalse(registry.isSuppressAutoCreate());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void deleteErrorLeavesRegistryAndCacheUnchanged() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.seedListSessions.add(listEntry("ses_1", "/work/alpha", "Alpha title"));
        factory.seedListSessions.add(listEntry("ses_other", "/work/other", "Other title"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            await("initial refresh", () -> backend.getAgentSessions().size() == 2);
            Thread.sleep(300);
            final int refreshedBefore = listener.agentSessionsRefreshed.size();

            factory.server(0).deleteError = true;
            backend.deleteSession("ses_other");

            await("delete error surfaces as status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/delete failed [ses_other]")
                            && s.contains("delete boom")));
            Thread.sleep(300);
            assertEquals("Other title", registry.get("ses_other").title);
            assertEquals("ses_1", backend.getActiveSessionId());
            assertEquals(2, backend.getAgentSessions().size());
            assertEquals("no refresh notification on failed delete",
                    refreshedBefore, listener.agentSessionsRefreshed.size());
        } finally {
            backend.stop();
        }
    }

    // ---- #55 fork/resume/close ----

    @Test
    public void forkSessionRegistersForkWithoutSwitchingActive() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sourceId = backend.getActiveSessionId();
            final String sourceCwd = registry.get(sourceId).cwd;

            backend.forkSession(sourceId);

            await("fork registered", () -> registry.get(sourceId + "_fork") != null);
            assertEquals(sourceId, backend.getActiveSessionId());
            assertEquals(sourceCwd, registry.get(sourceId + "_fork").cwd);
            assertTrue(factory.server(0).forkParams.stream().anyMatch(p ->
                    sourceId.equals(p.optString("sessionId", ""))
                            && sourceCwd.equals(p.optString("cwd", ""))));
            assertTrue(listener.configChangedSessions.contains(sourceId + "_fork"));
            await("fork in refreshed agent list", () -> backend.getAgentSessions()
                    .stream().anyMatch(i -> (sourceId + "_fork").equals(i.sessionId)));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void forkErrorLeavesRegistryUnchanged() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sourceId = backend.getActiveSessionId();
            final int registrySize = registry.list().size();

            factory.server(0).forkError = true;
            backend.forkSession(sourceId);

            await("fork error surfaces as status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/fork failed [" + sourceId + "]")
                            && s.contains("fork boom")));
            Thread.sleep(300);
            assertNull(registry.get(sourceId + "_fork"));
            assertEquals(registrySize, registry.list().size());
            assertEquals(sourceId, backend.getActiveSessionId());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void forkWithoutHandleReportsStatus() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        backend.forkSession("ses_x");
        assertTrue(listener.statuses.stream().anyMatch(s ->
                s.contains("session/fork failed [ses_x]: acp not running")));
    }

    @Test
    public void resumeSessionSetsActiveAndStoresConfig() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        registry.put(new SessionRegistry.SessionInfo("ses_other", "/work/other", "Other"));
        registry.setActive("ses_other");
        registry.save();
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            // Wait for the startup load to fully land before creating a
            // new session, so load/new completion order cannot race.
            await("initial load config", () ->
                    listener.configChangedSessions.contains("ses_other"));
            backend.newSession("/tmp/sam-bt-home");
            await("new session active", () ->
                    !"ses_other".equals(backend.getActiveSessionId()));

            backend.resumeSession("ses_other");

            await("resumed session active", () ->
                    "ses_other".equals(backend.getActiveSessionId()));
            assertTrue(factory.server(0).resumeParams.stream().anyMatch(p ->
                    "ses_other".equals(p.optString("sessionId", ""))
                            && "/work/other".equals(p.optString("cwd", ""))));
            assertTrue(listener.configChangedSessions.contains("ses_other"));
        } finally {
            backend.stop();
        }
    }

    // --- additional directories (#26) ---

    private static boolean paramsHaveDirs(JSONObject params, List<String> expected) {
        if (params == null || !params.has("additionalDirectories")) return false;
        JSONArray dirs = params.optJSONArray("additionalDirectories");
        if (dirs == null || dirs.length() != expected.size()) return false;
        for (int i = 0; i < dirs.length(); i++) {
            if (!expected.get(i).equals(dirs.optString(i, ""))) return false;
        }
        return true;
    }

    @Test
    public void additionalDirectoriesValidatedPersistedAndSentOnLoad() throws Exception {
        String grant = Files.createTempDirectory("samura-grant").toFile()
                .getCanonicalPath();
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        MemStore store = new MemStore();
        SessionRegistry registry = new SessionRegistry(store);
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            // Messy spelling ("<dir>/.") is canonicalized.
            assertNull(backend.setAdditionalDirectories(sessionId,
                    Collections.singletonList(grant + "/.")));
            await("grant active via resume", () -> factory.server(0).resumeParams
                    .stream().anyMatch(p -> paramsHaveDirs(p,
                            Collections.singletonList(grant))));
            await("grant read back", () -> backend
                    .getAdditionalDirectories(sessionId)
                    .equals(Collections.singletonList(grant)));

            // Persisted per session across registry reload.
            SessionRegistry reloaded = new SessionRegistry(store);
            reloaded.load();
            assertEquals(Collections.singletonList(grant),
                    reloaded.getAdditionalDirectories(sessionId));

            // Stored grants ride every load (replace semantics).
            int loadsBefore = factory.server(0).loadParamsJson.size();
            backend.loadSession(sessionId);
            await("load carries grants", () -> factory.server(0).loadParamsJson
                    .stream().skip(loadsBefore).anyMatch(p -> paramsHaveDirs(p,
                            Collections.singletonList(grant))));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void additionalDirectoriesInvalidRejectedReadably() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            String relative = backend.setAdditionalDirectories(sessionId,
                    Collections.singletonList("relative/dir"));
            assertNotNull(relative);
            assertTrue(relative.contains("absolute"));
            String missing = backend.setAdditionalDirectories(sessionId,
                    Collections.singletonList("/no/such/path/here"));
            assertNotNull(missing);
            assertTrue(missing.contains("does not exist"));
            assertTrue(backend.getAdditionalDirectories(sessionId).isEmpty());

            // Nothing was persisted or sent as a grant: the next load
            // carries an explicit empty list, never the rejected paths.
            int loadsBefore = factory.server(0).loadParamsJson.size();
            backend.loadSession(sessionId);
            await("load after rejection", () -> factory.server(0).loadParamsJson
                    .stream().skip(loadsBefore).anyMatch(p ->
                            p.has("additionalDirectories")
                            && p.optJSONArray("additionalDirectories").length() == 0));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void additionalDirectoriesActivationFailureRestoresPrevious() throws Exception {
        String first = Files.createTempDirectory("samura-grant1").toFile()
                .getCanonicalPath();
        String second = Files.createTempDirectory("samura-grant2").toFile()
                .getCanonicalPath();
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            assertNull(backend.setAdditionalDirectories(sessionId,
                    Collections.singletonList(first)));
            await("first grant activated", () -> factory.server(0).resumeParams
                    .stream().anyMatch(p -> paramsHaveDirs(p,
                            Collections.singletonList(first))));

            factory.server(0).resumeError = true;
            assertNull("optimistic save; failure surfaces async",
                    backend.setAdditionalDirectories(sessionId,
                            Collections.singletonList(second)));
            final String prefix = "additional directories failed [" + sessionId + "]";
            await("failure reported", () -> listener.statuses.stream()
                    .anyMatch(s -> s.startsWith(prefix)
                            && s.contains("previous grants restored")));
            await("previous grants restored", () -> backend
                    .getAdditionalDirectories(sessionId)
                    .equals(Collections.singletonList(first)));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void additionalDirectoriesFullRemovalSendsExplicitEmpty() throws Exception {
        String grant = Files.createTempDirectory("samura-grant3").toFile()
                .getCanonicalPath();
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            assertNull(backend.setAdditionalDirectories(sessionId,
                    Collections.singletonList(grant)));
            await("grant activated", () -> factory.server(0).resumeParams
                    .stream().anyMatch(p -> paramsHaveDirs(p,
                            Collections.singletonList(grant))));

            // Removing the last grant must reach the agent (explicit
            // empty list), or the old root would keep working.
            final int resumesBefore = factory.server(0).resumeParams.size();
            assertNull(backend.setAdditionalDirectories(sessionId,
                    Collections.<String>emptyList()));
            await("empty grant list sent", () -> factory.server(0).resumeParams
                    .stream().skip(resumesBefore).anyMatch(p -> paramsHaveDirs(p,
                            Collections.<String>emptyList())));
            assertTrue(backend.getAdditionalDirectories(sessionId).isEmpty());
        } finally {
            backend.stop();
        }
    }

    // --- composer attachments (#22) ---

    private static Attachment stagedTextAttachment(String token, String name) {
        return new Attachment(token, name, AttachmentKind.TEXT, "text/plain",
                42, "/files/opencode/attachments/" + token + "/" + name);
    }

    private static boolean promptHasLink(JSONObject promptParams, String name) {
        JSONArray prompt = promptParams.optJSONArray("prompt");
        if (prompt == null) return false;
        for (int i = 0; i < prompt.length(); i++) {
            JSONObject block = prompt.optJSONObject(i);
            if (block != null && "resource_link".equals(block.optString("type", ""))
                    && name.equals(block.optString("name", ""))) {
                return true;
            }
        }
        return false;
    }

    @Test
    public void sendPromptWithAttachmentsReachesAgentAsLinks() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            backend.sendPrompt(sessionId, "see attached",
                    Collections.singletonList(
                            stagedTextAttachment("tok1", "notes.md")));
            await("prompt recorded", () -> factory.server(0).promptParams
                    .stream().anyMatch(p -> promptHasLink(p, "notes.md")));
            JSONObject params = factory.server(0).promptParams.stream()
                    .filter(p -> promptHasLink(p, "notes.md"))
                    .findFirst().get();
            JSONArray prompt = params.getJSONArray("prompt");
            assertEquals(2, prompt.length());
            assertEquals("text", prompt.getJSONObject(0).getString("type"));
            assertEquals("see attached",
                    prompt.getJSONObject(0).getString("text"));
            JSONObject link = prompt.getJSONObject(1);
            assertEquals("file:///files/opencode/attachments/tok1/notes.md",
                    link.getString("uri"));
            assertEquals(42, link.getLong("size"));
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void attachmentOnlyPromptSendsWithoutTextBlock() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            backend.sendPrompt(sessionId, "",
                    Collections.singletonList(
                            stagedTextAttachment("tok2", "only.txt")));
            await("attachment-only prompt recorded",
                    () -> factory.server(0).promptParams.stream()
                            .anyMatch(p -> promptHasLink(p, "only.txt")));
            JSONObject params = factory.server(0).promptParams.stream()
                    .filter(p -> promptHasLink(p, "only.txt"))
                    .findFirst().get();
            JSONArray prompt = params.getJSONArray("prompt");
            assertEquals("no empty text block", 1, prompt.length());
            assertEquals("resource_link",
                    prompt.getJSONObject(0).getString("type"));
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void queuedAttachmentPromptDeliversWithLinksAndSkipsSteer()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            backend.sendPrompt(sessionId, "first");
            assertTrue("first prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);
            backend.sendPromptOrSteer(sessionId, "follow up",
                    Collections.singletonList(
                            stagedTextAttachment("tok3", "queued.txt")),
                    d -> {
                        dispatched[0] = d;
                        latch.countDown();
                    });

            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.QUEUED, dispatched[0]);
            assertTrue("attachments never ride the steering extension",
                    factory.server(0).steeringParams.isEmpty());
            assertTrue(backend.hasQueuedPrompt(sessionId));

            factory.promptGate.countDown();
            await("queued prompt delivered with link",
                    () -> factory.server(0).promptParams.size() >= 2
                            && promptHasLink(
                                    factory.server(0).promptParams.get(1),
                                    "queued.txt"));
            await("delivered prompt finished",
                    () -> listener.promptFinishedSessions.contains(sessionId));
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void closeActiveSessionSuppressesAutoCreateButKeepsEntry() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            backend.closeSession(sessionId);

            await("close confirmed (suppression set)",
                    () -> registry.isSuppressAutoCreate());
            assertNotNull(registry.get(sessionId));
            assertTrue(factory.server(0).closeParams.stream().anyMatch(p ->
                    sessionId.equals(p.optString("sessionId", ""))));
            await("No session status", () -> listener.statuses.contains("No session"));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void closeErrorLeavesStateUnchanged() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            factory.server(0).closeError = true;
            backend.closeSession(sessionId);

            await("close error surfaces as status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/close failed [" + sessionId + "]")
                            && s.contains("close boom")));
            Thread.sleep(300);
            assertFalse(registry.isSuppressAutoCreate());
            assertEquals(sessionId, backend.getActiveSessionId());
        } finally {
            backend.stop();
        }
    }

    // ---- #54 steering semantics ----

    private static String promptTextOf(JSONObject params) {
        JSONArray prompt = params == null ? null : params.optJSONArray("prompt");
        if (prompt == null || prompt.length() == 0) return "";
        return prompt.optJSONObject(0).optString("text", "");
    }

    @Test
    public void sendPromptOrSteerWhenIdleSendsDirectly() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);

            backend.sendPromptOrSteer(sessionId, "hello", d -> {
                dispatched[0] = d;
                latch.countDown();
            });

            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.SENT, dispatched[0]);
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            assertEquals(1, factory.server(0).promptParams.size());
            assertTrue(factory.server(0).steeringParams.isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void steerInjectedDoesNotQueueOrReprompt() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            backend.sendPrompt(sessionId, "first");
            assertTrue("first prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);
            backend.sendPromptOrSteer(sessionId, "second", d -> {
                dispatched[0] = d;
                latch.countDown();
            });

            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.STEERED, dispatched[0]);
            assertFalse(backend.hasQueuedPrompt(sessionId));
            assertEquals(1, factory.server(0).steeringParams.size());
            assertEquals("second",
                    promptTextOf(factory.server(0).steeringParams.get(0)));
            assertEquals(sessionId,
                    factory.server(0).steeringParams.get(0).optString("sessionId", ""));

            factory.promptGate.countDown();
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            Thread.sleep(300);
            assertEquals("injected steer must not produce a second prompt",
                    1, factory.server(0).promptParams.size());
            assertEquals(1, listener.promptFinishedSessions.size());
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void steeringPromptRequiredQueuesAndDeliversExactlyOnce() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            factory.server(0).steerOutcome = "promptRequired";

            backend.sendPrompt(sessionId, "first");
            assertTrue("first prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);
            backend.sendPromptOrSteer(sessionId, "follow up", d -> {
                dispatched[0] = d;
                latch.countDown();
            });

            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.QUEUED, dispatched[0]);
            assertTrue(backend.hasQueuedPrompt(sessionId));

            // Releasing the first prompt delivers the queued message as
            // the next prompt, with no completion callback in between.
            factory.promptGate.countDown();
            await("queued prompt delivered", () ->
                    factory.server(0).promptParams.size() == 2);
            assertEquals(sessionId, factory.server(0).promptParams.get(1)
                    .optString("sessionId", ""));
            assertEquals("follow up",
                    promptTextOf(factory.server(0).promptParams.get(1)));
            assertFalse(backend.hasQueuedPrompt(sessionId));

            await("final prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            Thread.sleep(300);
            assertEquals("exactly one completion callback for the whole turn",
                    1, listener.promptFinishedSessions.size());
            assertEquals(2, factory.server(0).promptParams.size());
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void queuedPromptDiscardedOnCancel() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            factory.server(0).steerOutcome = "promptRequired";

            backend.sendPrompt(sessionId, "first");
            assertTrue("first prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);
            backend.sendPromptOrSteer(sessionId, "follow up", d -> {
                dispatched[0] = d;
                latch.countDown();
            });
            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.QUEUED, dispatched[0]);

            backend.cancelPrompt(sessionId);
            assertFalse("Stop discards the queued message",
                    backend.hasQueuedPrompt(sessionId));

            factory.promptGate.countDown();
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            Thread.sleep(300);
            assertEquals("cancelled queue must never deliver",
                    1, factory.server(0).promptParams.size());
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void queuedChangedFiresOnQueueAndDeliver() throws Exception {
        // #67: the driver-facing queue signal fires true when the
        // follow-up queues and false exactly when it is delivered as
        // the next prompt — never twice for one transition.
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            factory.server(0).steerOutcome = "promptRequired";

            backend.sendPrompt(sessionId, "first");
            assertTrue("first prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);
            backend.sendPromptOrSteer(sessionId, "follow up", d -> {
                dispatched[0] = d;
                latch.countDown();
            });
            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.QUEUED, dispatched[0]);
            await("queued=true transition", () -> listener.queuedChangedEvents
                    .contains(sessionId + "|true"));

            factory.promptGate.countDown();
            await("queued prompt delivered", () ->
                    factory.server(0).promptParams.size() == 2);
            await("queued=false transition on delivery", () ->
                    listener.queuedChangedEvents.contains(sessionId + "|false"));
            await("final prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            Thread.sleep(300);
            assertEquals("one true and one false, in order",
                    Arrays.asList(sessionId + "|true", sessionId + "|false"),
                    new ArrayList<>(listener.queuedChangedEvents));
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void discardQueuedPromptFiresFalseAndNeverDelivers() throws Exception {
        // #67 chip Remove: discarding the queued follow-up fires
        // false, leaves the running turn untouched, and the message
        // never delivers; a second discard is a no-op (false, no event).
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            factory.server(0).steerOutcome = "promptRequired";

            backend.sendPrompt(sessionId, "first");
            assertTrue("first prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);
            backend.sendPromptOrSteer(sessionId, "follow up", d -> {
                dispatched[0] = d;
                latch.countDown();
            });
            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.QUEUED, dispatched[0]);
            await("queued=true transition", () -> listener.queuedChangedEvents
                    .contains(sessionId + "|true"));

            assertTrue("discard reports the removed queue",
                    backend.discardQueuedPrompt(sessionId));
            await("queued=false transition on discard", () ->
                    listener.queuedChangedEvents.contains(sessionId + "|false"));
            assertFalse(backend.hasQueuedPrompt(sessionId));
            assertFalse("second discard is a no-op",
                    backend.discardQueuedPrompt(sessionId));

            factory.promptGate.countDown();
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            Thread.sleep(300);
            assertEquals("discarded queue must never deliver",
                    1, factory.server(0).promptParams.size());
            assertEquals("no extra transition from the second discard",
                    Arrays.asList(sessionId + "|true", sessionId + "|false"),
                    new ArrayList<>(listener.queuedChangedEvents));
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void queuedChangedFiresFalseWhenStopDiscards() throws Exception {
        // #67: Stop (cancelPrompt) discards the queue and fires the
        // false transition so the chip hides without waiting for the
        // cancelled finish.
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            factory.server(0).steerOutcome = "promptRequired";

            backend.sendPrompt(sessionId, "first");
            assertTrue("first prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            final SamuraBackend.PromptDispatch[] dispatched =
                    new SamuraBackend.PromptDispatch[1];
            final CountDownLatch latch = new CountDownLatch(1);
            backend.sendPromptOrSteer(sessionId, "follow up", d -> {
                dispatched[0] = d;
                latch.countDown();
            });
            assertTrue(latch.await(30, TimeUnit.SECONDS));
            assertEquals(SamuraBackend.PromptDispatch.QUEUED, dispatched[0]);
            await("queued=true transition", () -> listener.queuedChangedEvents
                    .contains(sessionId + "|true"));

            backend.cancelPrompt(sessionId);
            await("queued=false transition on stop discard", () ->
                    listener.queuedChangedEvents.contains(sessionId + "|false"));

            factory.promptGate.countDown();
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            Thread.sleep(300);
            assertEquals("stopped queue must never deliver",
                    1, factory.server(0).promptParams.size());
            assertEquals(Arrays.asList(sessionId + "|true", sessionId + "|false"),
                    new ArrayList<>(listener.queuedChangedEvents));
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void sendPromptOrSteerWithoutHandleFails() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        final SamuraBackend.PromptDispatch[] dispatched =
                new SamuraBackend.PromptDispatch[1];
        backend.sendPromptOrSteer("ses_x", "hi", d -> dispatched[0] = d);
        assertEquals(SamuraBackend.PromptDispatch.FAILED, dispatched[0]);
        assertTrue(listener.promptFinishedSessions.contains("ses_x"));
        assertTrue(listener.promptOutcomes.contains(
                BackendListener.PromptOutcome.FAILED));
    }

    @Test
    public void agentSessionListPaginationMergesPages() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.listPageSize = 2;
        factory.seedListSessions.add(listEntry("ses_1", "/work/a", "A"));
        factory.seedListSessions.add(listEntry("ses_2", "/work/b", "B"));
        factory.seedListSessions.add(listEntry("ses_3", "/work/c", "C"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("all pages merged into cache",
                    () -> backend.getAgentSessions().size() == 3
                            && registry.get("ses_3") != null
                            && "C".equals(registry.get("ses_3").title));
            List<AgentSessionInfo> cached = backend.getAgentSessions();
            assertEquals("ses_1", cached.get(0).sessionId);
            assertEquals("ses_2", cached.get(1).sessionId);
            assertEquals("ses_3", cached.get(2).sessionId);
            assertEquals("C", registry.get("ses_3").title);
            // Page 2 was requested with the opaque cursor from page 1.
            assertTrue(factory.server(0).listParams.stream().anyMatch(p ->
                    !p.optString("cursor", "").isEmpty()));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void agentSessionListPage2ErrorKeepsFirstPage() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.listPageSize = 2;
        factory.listPage2Error = true;
        factory.seedListSessions.add(listEntry("ses_1", "/work/a", "A"));
        factory.seedListSessions.add(listEntry("ses_2", "/work/b", "B"));
        factory.seedListSessions.add(listEntry("ses_3", "/work/c", "C"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("pagination failure keeps applied first page", () ->
                    listener.statuses.stream().anyMatch(s ->
                            s.contains("session/list pagination failed"))
                            && backend.getAgentSessions().size() == 2
                            && registry.get("ses_2") != null
                            && "B".equals(registry.get("ses_2").title));
            assertEquals("ses_1", backend.getAgentSessions().get(0).sessionId);
            assertEquals("ses_2", backend.getAgentSessions().get(1).sessionId);
            assertEquals("B", registry.get("ses_2").title);
            // Page 2 never merged: ses_3 stays unknown locally.
            assertNull(registry.get("ses_3"));
            // Still notified (first-page results kept, not a failed refresh).
            assertTrue(listener.agentSessionsRefreshed.stream()
                    .anyMatch(s -> s.size() == 2));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void agentSessionListFirstPageErrorKeepsPreviousSnapshot() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.listError = true;
        factory.seedListSessions.add(listEntry("ses_1", "/work/a", "A"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("list failure status", () -> listener.statuses.stream()
                    .anyMatch(s -> s.contains("session/list failed")
                            && s.contains("list boom")));
            assertTrue(backend.getAgentSessions().isEmpty());
            assertTrue(listener.agentSessionsRefreshed.isEmpty());
            // Local session still exists (from session/new); its title
            // was never merged because no list page succeeded.
            assertNull(registry.get("ses_1").title);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void refreshAndDeleteWhenAcpNotRunningSurfaceStatus() {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SamuraBackend backend = backend(events, factory,
                new SessionRegistry(new MemStore()), listener);
        backend.refreshAgentSessions();
        assertTrue(listener.statuses.stream()
                .anyMatch(s -> s.contains("session/list failed: acp not running")));
        backend.deleteSession("ses_dead");
        assertTrue(listener.statuses.stream().anyMatch(
                s -> s.contains("session/delete failed [ses_dead]: acp not running")));
        assertTrue(backend.getAgentSessions().isEmpty());
    }

    @Test
    public void pruneOnCompleteRefreshRemovesRegistryOnlyEntry() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        // Session the agent no longer reports (deleted elsewhere):
        // a complete (exhausted, error-free) refresh must prune it.
        registry.put(new SessionRegistry.SessionInfo(
                "ses_ghost", "/work/ghost", "Ghost"));
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            await("ghost pruned by complete refresh",
                    () -> registry.get("ses_ghost") == null);
            assertEquals("ses_1", backend.getActiveSessionId());
            assertTrue(registry.get("ses_1") != null);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void noPruneOnTruncatedRefreshKeepsRegistryOnlyEntry() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.listPageSize = 1;
        factory.seedListSessions.add(listEntry("ses_1", "/work/a", "A"));
        factory.seedListSessions.add(listEntry("ses_2", "/work/b", "B"));
        factory.seedListSessions.add(listEntry("ses_3", "/work/c", "C"));
        factory.seedListSessions.add(listEntry("ses_4", "/work/d", "D"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        registry.put(new SessionRegistry.SessionInfo(
                "ses_ghost", "/work/ghost", "Ghost"));
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            // 4 sessions at page size 1 exceeds the 3-page guard:
            // truncated snapshot must not prune what it did not reach.
            await("truncated refresh applied first pages", () ->
                    listener.statuses.stream().anyMatch(s ->
                            s.contains("session/list truncated"))
                            && backend.getAgentSessions().size() == 3);
            Thread.sleep(300);
            assertEquals("Ghost", registry.get("ses_ghost").title);
            assertEquals("ses_1", backend.getAgentSessions().get(0).sessionId);
            assertEquals("ses_3", backend.getAgentSessions().get(2).sessionId);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void noPruneOnPaginationErrorRefreshKeepsRegistryOnlyEntry()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.listPageSize = 2;
        factory.listPage2Error = true;
        factory.seedListSessions.add(listEntry("ses_1", "/work/a", "A"));
        factory.seedListSessions.add(listEntry("ses_2", "/work/b", "B"));
        factory.seedListSessions.add(listEntry("ses_3", "/work/c", "C"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        registry.put(new SessionRegistry.SessionInfo(
                "ses_ghost", "/work/ghost", "Ghost"));
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("pagination failure keeps applied first page", () ->
                    listener.statuses.stream().anyMatch(s ->
                            s.contains("session/list pagination failed"))
                            && backend.getAgentSessions().size() == 2);
            Thread.sleep(300);
            // Incomplete refresh: registry-only entries survive.
            assertEquals("Ghost", registry.get("ses_ghost").title);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void refreshStartedBeforeDeleteCannotResurrectDeletedSession()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.listPageSize = 2;
        factory.seedListSessions.add(listEntry("ses_1", "/work/a", "A"));
        factory.seedListSessions.add(listEntry("ses_other", "/work/other", "Other"));
        factory.seedListSessions.add(listEntry("ses_3", "/work/c", "C"));
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("initial complete refresh",
                    () -> backend.getAgentSessions().size() == 3);
            Thread.sleep(300);
            FakeServer server = factory.server(0);
            server.listFirstPageGate = new CountDownLatch(1);
            server.listPage2Gate = new CountDownLatch(1);
            final int baseline = server.listParams.size();

            // Refresh R1 starts; its page 1 (containing ses_other)
            // is held at the server gate.
            backend.refreshAgentSessions();
            await("R1 first page reached server",
                    () -> server.listParams.size() > baseline);

            // Delete queues behind R1 page 1; releasing gate 1 lets
            // the server answer page 1, then process the delete.
            backend.deleteSession("ses_other");
            server.listFirstPageGate.countDown();
            await("delete eviction applied",
                    () -> registry.get("ses_other") == null);
            // R1 continues to page 2, held at gate 2 — by now the
            // delete has superseded R1's generation.
            await("R1 second page reached server",
                    () -> server.listParams.size() > baseline + 1);
            server.listPage2Gate.countDown();

            // The post-delete refresh applies the clean list; the
            // stale R1 page 2 must not resurrect ses_other.
            await("post-delete refresh applied", () ->
                    backend.getAgentSessions().size() == 2
                            && indexOfSession(backend.getAgentSessions(),
                                    "ses_3") != null);
            Thread.sleep(300);
            assertNull(registry.get("ses_other"));
            assertNull(indexOfSession(backend.getAgentSessions(), "ses_other"));
            assertEquals("ses_1", backend.getActiveSessionId());
        } finally {
            backend.stop();
        }
    }

    private static final String TEST_HOME = "/tmp/sam-bt-home";

    private static File uniqueProject(String name) {
        File dir = new File(new File(TEST_HOME, "projects"),
                name + "-" + System.nanoTime());
        assertTrue(dir.mkdirs());
        return dir;
    }

    @Test
    public void coldStartAutoCreatedSessionUsesActiveProject() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        File project = uniqueProject("cold");
        try {
            registry.setActiveProjectPath(project.getAbsolutePath());
            SamuraBackend backend = backend(events, factory, registry, listener);
            try {
                backend.start();
                await("active session", () -> backend.getActiveSessionId() != null);
                assertEquals(1, factory.server(0).newSessionParams.size());
                assertEquals(project.getAbsolutePath(),
                        factory.server(0).newSessionParams.get(0).optString("cwd", ""));
                assertNull(backend.takeActiveProjectNotice());
            } finally { backend.stop(); }
        } finally { project.delete(); new File(TEST_HOME, "projects").delete(); }
    }

    @Test
    public void newSessionForwardsActiveProjectCwd() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        File project = uniqueProject("sheet");
        try {
            registry.setActiveProjectPath(project.getAbsolutePath());
            SamuraBackend backend = backend(events, factory, registry, listener);
            try {
                backend.start();
                await("active session", () -> backend.getActiveSessionId() != null);
                backend.newSession(backend.activeProjectCwd());
                await("second session", () -> {
                    String a = backend.getActiveSessionId();
                    return a != null && !a.equals("ses_1");
                });
                List<JSONObject> sent = factory.server(0).newSessionParams;
                assertEquals(project.getAbsolutePath(),
                        sent.get(sent.size() - 1).optString("cwd", ""));
            } finally { backend.stop(); }
        } finally { project.delete(); new File(TEST_HOME, "projects").delete(); }
    }

    @Test
    public void missingActiveProjectFallsBackToHomeWithOneShotNotice()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        String gone = new File(new File(TEST_HOME, "projects"),
                "gone-" + System.nanoTime()).getAbsolutePath();
        registry.setActiveProjectPath(gone);
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            assertEquals(TEST_HOME,
                    factory.server(0).newSessionParams.get(0).optString("cwd", ""));
            assertEquals(SamuraBackend.PROJECT_UNAVAILABLE_NOTICE,
                    backend.takeActiveProjectNotice());
            assertNull(backend.takeActiveProjectNotice());
            assertNull(registry.getActiveProjectPath());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void setActiveProjectRejectsUnselectableKeepingPrevious()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        File project = uniqueProject("sel");
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            assertTrue(backend.setActiveProject(project.getAbsolutePath()));
            assertEquals(project.getAbsolutePath(), backend.getActiveProjectPath());
            assertFalse(backend.setActiveProject("/tmp/outside-" + System.nanoTime()));
            assertEquals(project.getAbsolutePath(), backend.getActiveProjectPath());
            assertTrue(backend.setActiveProject(TEST_HOME));
            assertNull(backend.getActiveProjectPath());
            List<Projects.Entry> listed = backend.listProjects();
            assertTrue(listed.get(0).home);
            boolean hasProject = false;
            for (Projects.Entry e : listed) {
                if (e.path.equals(project.getAbsolutePath())) hasProject = true;
            }
            assertTrue(hasProject);
            boolean hasRejected = false;
            for (Projects.Entry e : backend.listProjects()) {
                hasRejected |= e.path.contains("outside-");
            }
            assertFalse(hasRejected);
        } finally {
            backend.stop();
            project.delete();
            new File(TEST_HOME, "projects").delete();
        }
    }

    @Test
    public void createProjectMakesItActiveAndRejectsDuplicatesAndInvalidNames()
            throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            File created = new File(new File(TEST_HOME, "projects"), "created-proj");

            assertTrue(backend.createProject("created-proj"));
            assertTrue(created.isDirectory());
            assertEquals(created.getAbsolutePath(),
                    backend.getActiveProjectPath());

            // Duplicate: no overwrite, keeps the previous selection.
            assertFalse(backend.createProject("created-proj"));
            assertEquals(created.getAbsolutePath(),
                    backend.getActiveProjectPath());

            // Invalid names create nothing and keep the active project.
            assertFalse(backend.createProject(""));
            assertFalse(backend.createProject(".."));
            assertFalse(backend.createProject("a/b"));
            assertFalse(backend.createProject(null));
            assertEquals(created.getAbsolutePath(),
                    backend.getActiveProjectPath());

            // Name colliding with an existing FILE under the root fails.
            File blocker = new File(new File(TEST_HOME, "projects"),
                    "blocker-" + System.nanoTime());
            assertTrue(blocker.createNewFile());
            assertFalse(backend.createProject(blocker.getName()));

            // The created project is listable and selectable afterwards.
            boolean listed = false;
            for (Projects.Entry entry : backend.listProjects()) {
                if (entry.path.equals(created.getAbsolutePath())) listed = true;
            }
            assertTrue(listed);
        } finally {
            backend.stop();
            deleteRecursively(new File(TEST_HOME, "projects"));
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRecursively(k);
        f.delete();
    }

    @Test
    public void renameAndDeleteProjectFlow() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);

            File api = new File(new File(TEST_HOME, "projects"), "rn-api");
            File web = new File(new File(TEST_HOME, "projects"), "rn-web");
            assertTrue(api.mkdirs());
            assertTrue(web.mkdirs());
            assertTrue(backend.renameProject(api.getAbsolutePath(), "rn-renamed"));
            File renamed = new File(new File(TEST_HOME, "projects"), "rn-renamed");
            assertTrue(renamed.isDirectory());
            assertFalse(api.exists());

            // Duplicate and invalid names are refused, nothing changes.
            assertFalse(backend.renameProject(renamed.getAbsolutePath(), "rn-web"));
            assertFalse(backend.renameProject(renamed.getAbsolutePath(), "a/b"));
            assertFalse(backend.renameProject(renamed.getAbsolutePath(), ""));
            assertTrue(renamed.isDirectory());

            // A session inside blocks deletion; without it the delete
            // succeeds and clears a matching active path.
            registry.put(new SessionRegistry.SessionInfo("ses_in",
                    new File(renamed, "src").getAbsolutePath(), "Inside"));
            registry.save();
            assertFalse(backend.deleteProject(renamed.getAbsolutePath()));
            assertTrue(renamed.isDirectory());

            registry.setActiveProjectPath(renamed.getAbsolutePath());
            registry.save();
            registry.remove("ses_in");
            assertTrue(backend.deleteProject(renamed.getAbsolutePath()));
            assertFalse(renamed.exists());
            assertNull(registry.getActiveProjectPath());

            // Home can never be deleted.
            assertFalse(backend.deleteProject(TEST_HOME));
        } finally {
            backend.stop();
            deleteRecursively(new File(TEST_HOME, "projects"));
        }
    }

    @Test
    public void renameRewritesActivePathAndSessionCwds() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        File projects = new File(TEST_HOME, "projects");
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            File oldDir = new File(projects, "rw-old");
            assertTrue(oldDir.mkdirs());
            String oldPath = oldDir.getAbsolutePath();
            registry.setActiveProjectPath(oldPath);
            registry.put(new SessionRegistry.SessionInfo("ses_a", oldPath, "A"));
            registry.put(new SessionRegistry.SessionInfo("ses_b",
                    new File(oldDir, "src").getAbsolutePath(), "B"));
            registry.put(new SessionRegistry.SessionInfo("ses_c",
                    new File(projects, "other").getAbsolutePath(), "C"));
            registry.save();

            assertTrue(backend.renameProject(oldPath, "rw-new"));
            String newPath = new File(projects, "rw-new").getAbsolutePath();
            assertEquals(newPath, registry.getActiveProjectPath());
            assertEquals(newPath, registry.get("ses_a").cwd);
            assertEquals(newPath + "/src", registry.get("ses_b").cwd);
            assertEquals(new File(projects, "other").getAbsolutePath(),
                    registry.get("ses_c").cwd);
            assertEquals("A", registry.get("ses_a").title);
        } finally {
            backend.stop();
            deleteRecursively(projects);
        }
    }

    @Test
    public void existingSessionLoadKeepsRecordedCwd() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        File project = uniqueProject("existing");
        try {
            registry.setActiveProjectPath(project.getAbsolutePath());
            registry.put(new SessionRegistry.SessionInfo("ses_old", "/tmp/old-cwd", null));
            registry.setActive("ses_old");
            registry.save();
            SamuraBackend backend = backend(events, factory, registry, listener);
            try {
                backend.start();
                await("session loaded", () -> factory.server(0).methods.contains("session/load"));
                assertTrue(factory.server(0).newSessionParams.isEmpty());
                boolean found = false;
                for (JSONObject e : factory.server(0).agentSessions) {
                    if ("ses_old".equals(e.optString("sessionId", ""))) {
                        assertEquals("/tmp/old-cwd", e.optString("cwd", ""));
                        found = true;
                    }
                }
                assertTrue(found);
            } finally { backend.stop(); }
        } finally { project.delete(); new File(TEST_HOME, "projects").delete(); }
    }

    @Test
    public void explicitNewSessionCwdStillVerbatim() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            backend.newSession("/tmp/explicit-cwd");
            await("second session", () -> {
                String a = backend.getActiveSessionId();
                return a != null && !a.equals("ses_1");
            });
            List<JSONObject> sent = factory.server(0).newSessionParams;
            assertEquals("/tmp/explicit-cwd", sent.get(sent.size() - 1).optString("cwd", ""));
            assertNull(registry.getActiveProjectPath());
        } finally {
            backend.stop();
        }
    }

    private static void createCredentialTable(File dbFile) {
        dbFile.getParentFile().mkdirs();
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(dbFile, null);
        try {
            db.execSQL("CREATE TABLE credential ("
                + "id text PRIMARY KEY, integration_id text, label text NOT NULL, "
                + "value text NOT NULL, connector_id text, method_id text, "
                + "active integer, time_created integer NOT NULL, "
                + "time_updated integer NOT NULL)");
        } finally {
            db.close();
        }
    }

    @Test
    public void connectProviderWritesCredentialAndRespawnsWithReload() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        File home = new File(TEST_HOME);
        File dbFile = ProviderCredentials.databaseFile(home);
        if (dbFile.exists()) dbFile.delete();
        createCredentialTable(dbFile);
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> registry.getActiveId() != null);
            assertTrue(backend.connectProvider("anthropic", "Anthropic", "sk-test"));
            await("provider connected status",
                () -> listener.statuses.contains("Provider connected: Anthropic"));
            await("second spawn", () -> factory.handles.size() >= 2);
            await("active session reloaded",
                () -> factory.server(1).methods.contains("session/load"));
            SQLiteDatabase db = SQLiteDatabase.openDatabase(dbFile.getPath(), null,
                SQLiteDatabase.OPEN_READONLY);
            try {
                android.database.Cursor c = db.rawQuery(
                    "SELECT integration_id, label, value, active FROM credential", null);
                try {
                    assertTrue(c.moveToFirst());
                    assertEquals("anthropic", c.getString(0));
                    assertEquals("Anthropic", c.getString(1));
                    assertEquals("sk-test", new JSONObject(c.getString(2)).getString("key"));
                    assertEquals(1, c.getInt(3));
                } finally {
                    c.close();
                }
            } finally {
                db.close();
            }
        } finally {
            backend.stop();
            dbFile.delete();
        }
    }

    @Test
    public void connectProviderFailsWithoutCredentialDatabase() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        File dbFile = ProviderCredentials.databaseFile(new File(TEST_HOME));
        if (dbFile.exists()) dbFile.delete();
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> registry.getActiveId() != null);
            assertFalse(backend.connectProvider("anthropic", "Anthropic", "sk-test"));
            await("failure status", () -> listener.statuses.stream()
                .anyMatch(s -> s.startsWith("Provider connect failed")));
            assertFalse(dbFile.exists());
            assertEquals(1, factory.handles.size());
        } finally {
            backend.stop();
        }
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

    // --- session_info_update / config_option_update notices (#19/#20/#21) ---

    private static String noticeLine(String sessionId, String updateJson) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"session/update\",\"params\":{"
                + "\"sessionId\":\"" + sessionId + "\",\"update\":"
                + updateJson + "}}";
    }

    @Test
    public void noticeTitleUpdatesRegistryAndFiresRefresh() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\","
                    + "\"title\":\"Semantic title\"}"));

            await("registry title from notice", () -> {
                SessionRegistry.SessionInfo info = registry.get(sessionId);
                return info != null && "Semantic title".equals(info.title);
            });
            // The refresh notification carries the snapshot with the new
            // title, so header/sheet re-reads land without a list poll.
            await("refresh snapshot with noticed title", () ->
                    listener.agentSessionsRefreshed.stream().anyMatch(list ->
                            list.stream().anyMatch(i ->
                                    "Semantic title".equals(i.title))));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void noticePlaceholderRules() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();
            final String placeholder1 = "New session - 2026-12-31T10:00:00.000Z";
            final String placeholder2 = "New session - 2026-12-31T11:00:00.000Z";

            // A placeholder lands (fresh session), a real title replaces
            // it, and a later placeholder never overwrites the real one.
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\",\"title\":\""
                    + placeholder1 + "\"}"));
            await("placeholder title applied", () -> {
                SessionRegistry.SessionInfo info = registry.get(sessionId);
                return info != null && placeholder1.equals(info.title);
            });
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\","
                    + "\"title\":\"Real title\"}"));
            await("real title replaces placeholder", () -> {
                SessionRegistry.SessionInfo info = registry.get(sessionId);
                return info != null && "Real title".equals(info.title);
            });
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\",\"title\":\""
                    + placeholder2 + "\"}"));
            Thread.sleep(400);
            SessionRegistry.SessionInfo info = registry.get(sessionId);
            assertNotNull(info);
            assertEquals("placeholder must not overwrite a real title",
                    "Real title", info.title);
        } finally {
            backend.stop();
        }
    }

    @Test
    public void noticeConfigUpdateStoresAndFires() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            // External change (#21): another client switched the model.
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"config_option_update\","
                    + "\"configOptions\":["
                    + "{\"id\":\"model\",\"name\":\"Model\",\"type\":\"select\","
                    + "\"currentValue\":\"google/gemini-2.5-flash-lite\","
                    + "\"options\":[{\"value\":\"google/gemini-2.5-flash-lite\","
                    + "\"name\":\"google/Gemini 2.5 Flash-Lite\"}]},"
                    + "{\"id\":\"mode\",\"name\":\"Mode\",\"type\":\"select\","
                    + "\"currentValue\":\"plan\",\"options\":["
                    + "{\"value\":\"plan\",\"name\":\"Plan\"}]}]}"));

            await("config notice stored", () -> {
                ConfigOptionInfo model = ConfigOptionInfo.findById(
                        backend.getConfigOptions(sessionId), "model");
                return model != null
                        && "google/gemini-2.5-flash-lite".equals(model.currentValue);
            });
            await("configChanged fired for notice", () ->
                    listener.configChangedSessions.contains(sessionId));
        } finally {
            backend.stop();
        }
    }

    @Test
    public void noticeRetrySetsAndClearsStatus() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                    + "\"opencode/retry\":{\"attempt\":2,"
                    + "\"nextRetryAt\":\"2026-12-31T10:00:30.000Z\","
                    + "\"error\":{\"type\":\"api_error\","
                    + "\"message\":\"provider busy\"}}}}"));
            await("retry status fires", () -> listener.sessionStatusEvents
                    .contains(sessionId
                            + "|Retrying (attempt 2) \u2014 provider busy"));
            await("backend transient status", () ->
                    !backend.getSessionStatus(sessionId).isEmpty());

            // The retry firing clears the marker (explicit null).
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                    + "\"opencode/retry\":null}}"));
            await("retry status cleared", () -> listener.sessionStatusEvents
                    .contains(sessionId + "|"));
            await("backend transient cleared", () ->
                    backend.getSessionStatus(sessionId).isEmpty());
        } finally {
            backend.stop();
        }
    }

    @Test
    public void noticeCompactionStatusClearsAtPromptFinish() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        factory.promptGate = new CountDownLatch(1);
        factory.promptEntered = new CountDownLatch(1);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            backend.sendPrompt(sessionId, "first");
            assertTrue("prompt held in flight",
                    factory.promptEntered.await(30, TimeUnit.SECONDS));

            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\",\"_meta\":{"
                    + "\"opencode/compaction\":{\"status\":\"started\","
                    + "\"messageId\":\"msg_1\",\"reason\":\"auto\"}}}"));
            await("compaction status fires", () -> listener.sessionStatusEvents
                    .contains(sessionId + "|Compacting context\u2026"));

            factory.promptGate.countDown();
            await("prompt finished", () -> listener.promptFinishedSessions
                    .contains(sessionId));
            // #20: status never sticks after prompt finish.
            await("compaction status cleared at finish", () ->
                    listener.sessionStatusEvents.contains(sessionId + "|")
                    && backend.getSessionStatus(sessionId).isEmpty());
        } finally {
            factory.promptGate.countDown();
            backend.stop();
        }
    }

    @Test
    public void malformedNoticesIgnoredAndReaderSurvives() throws Exception {
        List<String> events = new CopyOnWriteArrayList<>();
        FakeFactory factory = new FakeFactory(events);
        RecordingListener listener = new RecordingListener();
        SessionRegistry registry = new SessionRegistry(new MemStore());
        SamuraBackend backend = backend(events, factory, registry, listener);
        try {
            backend.start();
            await("active session", () -> backend.getActiveSessionId() != null);
            final String sessionId = backend.getActiveSessionId();

            // Title-less marker garbage and an unknown kind: no title
            // change, no status, no crash on the reader thread.
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\","
                    + "\"title\":null,\"_meta\":{\"opencode/retry\":\"nope\","
                    + "\"opencode/compaction\":42}}"));
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"something_new\",\"whatever\":1}"));

            // A valid title right after proves the reader survived and
            // only the malformed notices were dropped.
            factory.server(0).sendLine(noticeLine(sessionId,
                    "{\"sessionUpdate\":\"session_info_update\","
                    + "\"title\":\"After garbage\"}"));
            await("valid title after garbage", () -> {
                SessionRegistry.SessionInfo info = registry.get(sessionId);
                return info != null && "After garbage".equals(info.title);
            });
            assertTrue("malformed markers set no transient status",
                    listener.sessionStatusEvents.stream()
                            .noneMatch(e -> e.startsWith(sessionId + "|")));
        } finally {
            backend.stop();
        }
    }
}
