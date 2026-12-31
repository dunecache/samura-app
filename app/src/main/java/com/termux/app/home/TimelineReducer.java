package com.termux.app.home;

import com.termux.app.backend.Attachment;
import com.termux.app.backend.AttachmentKind;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure-Java reducer from ACP {@code session/update} params to timeline
 * items. Shapes follow the spike fixtures
 * ({@code spike/fixtures-bionic/prompt_allow.json}): chunks carry
 * {@code messageId} + {@code content.text}, tool calls carry
 * {@code toolCallId}/{@code status}/{@code rawInput}/{@code locations}/
 * {@code content[]}, usage carries {@code used}/{@code size}, and
 * available commands carry {@code availableCommands[].name}.
 *
 * <p>Unknown update kinds and malformed params are ignored, never thrown.
 * All methods are synchronized; callers may apply updates from any thread
 * but the home screen marshals to the main thread before rendering.
 */
public final class TimelineReducer {

    public enum Kind { USER, AGENT, THOUGHT, TOOL, ERROR }

    public enum Status { PENDING, RUNNING, DONE, FAILED, NONE }

    /** Millisecond clock; injectable so streaming/duration logic is
     *  unit-testable without sleeping. */
    public interface Clock {
        long nowMs();
    }

    public static final Clock SYSTEM_CLOCK = new Clock() {
        @Override public long nowMs() { return System.currentTimeMillis(); }
    };

    /** Cursor appended (derived, never stored in {@code body}) to the
     *  text of the item currently streaming while a prompt is in flight. */
    public static final String STREAMING_CURSOR = " \u258d";

    /** One entry of an {@code available_commands_update} (#29): a
     *  slash command (built-in, user-defined, or a skill — the agent
     *  sends them all in the one list) with its human description.
     *  The optional input hint is schema-allowed but not emitted by
     *  the pinned agent; parsed when present. */
    public static final class CommandInfo {
        public final String name;
        public final String description;
        public final String inputHint;

        public CommandInfo(String name, String description, String inputHint) {
            this.name = name == null ? "" : name;
            this.description = description == null ? "" : description;
            this.inputHint = inputHint == null ? "" : inputHint;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof CommandInfo)) return false;
            CommandInfo other = (CommandInfo) o;
            return name.equals(other.name)
                    && description.equals(other.description)
                    && inputHint.equals(other.inputHint);
        }

        @Override public int hashCode() {
            return java.util.Objects.hash(name, description, inputHint);
        }

        @Override public String toString() {
            return "CommandInfo{name=" + name + ",description=" + description
                    + ",inputHint=" + inputHint + "}";
        }
    }

    /** One timeline row. Fields are mutated by the reducer as updates
     *  arrive; {@link #getItems()} returns a snapshot list of the live
     *  items (immutable-ish: treat the items themselves as read-only). */
    public static final class Item {
        public final Kind kind;
        public String id;
        public String title;
        public String body;
        public String detail;
        public Status status;
        public String toolName;
        public String toolKind;
        /** Primary file path for tool items (#29): first location path,
         *  else a rawInput filePath/path, else a diff-content path.
         *  Empty when the backend never named a file. Only surfaced
         *  for writes (collapsed summary); never replaces detail. */
        public String path;
        /** Written text for write/edit tools (#29): rawInput content
         *  (write) or newString (edit), else diff newText. Separate
         *  from {@code body}/{@code detail} so their expanded rendering
         *  is unchanged; the collapsed summary only counts its lines.
         *  Empty when no written text was reported. */
        public String writeContent;
        /** Diff sides for edit/write tools (#34): the first diff
         *  content entry's oldText/newText, else rawInput
         *  oldString/newString. Rendered as a coloured line diff in
         *  the expanded card; empty when no diff was reported (the
         *  card then renders body/detail exactly as before). */
        public String diffOldText;
        public String diffNewText;
        public String diffPath;
        /** Live task-card latch (#35): set once {@link TaskCard#classify}
         *  matched this toolCallId (subagent invocation or flagged
         *  background shell) and never cleared, so later updates that
         *  omit name/kind/rawInput cannot un-classify the card. */
        public boolean task;
        /** Sticky {@code rawInput.background==true} latch (#35 round 2):
         *  set when any update for this toolCallId carries the flag
         *  (in_progress proven; later updates omit rawInput). Never
         *  cleared by a later rawInput without the flag. */
        public boolean background;
        /** Subagent description label (#35 round 2): latest non-empty
         *  {@code rawInput.description}; also the child-session _meta
         *  title used for routing fallback. Empty for non-subagents. */
        public String taskDescription;
        /** Child session id for subagent cards (#35 round 2): from the
         *  launch ack's {@code rawOutput.metadata.sessionID}; routes
         *  forwarded child updates into this card. Empty otherwise. */
        public String childSessionId;
        /** Routed child-session output (#35 round 2): child tool lines
         *  and child chunk text appended by the reducer. Rendered
         *  after {@code body} in the expanded subagent card; never a
         *  parent transcript item. */
        public String childBody;
        /** Staged attachments on a USER item (#22), display metadata
         *  only: live echoes carry the staged copies (with path);
         *  replayed items carry path-less display copies rebuilt from
         *  {@code resource_link} blocks. Empty for every other kind. */
        public List<Attachment> attachments = new ArrayList<>();
        /** Prompt provider error classification (#error-display):
         *  set only on {@code ERROR} items; null elsewhere. */
        public PromptError.Kind errorKind;
        /** Original prompt text to resend on retry (#error-display):
         *  set only on {@code ERROR} items; "" elsewhere. */
        public String retryText;
        /** Last child-tool line appended (consecutive-duplicate guard
         *  for repeated child in_progress updates). */
        String lastChildLine;
        /** Streaming-polish timing (0 = unset). {@code startedMs} is the
         *  first-chunk / first-sight time; {@code endedMs} freezes the
         *  duration for thoughts (last chunk) and tools (terminal
         *  status, cancel, or prompt finish). */
        public long startedMs;
        public long lastChunkMs;
        public long endedMs;
        /** True while this item is the one actively receiving chunks
         *  (or, for tools, has not reached a terminal state). Cleared
         *  when another item starts or the prompt finishes/cancels. */
        public boolean streaming;
        boolean localEcho;

        Item(Kind kind, String id) {
            this.kind = kind;
            this.id = id;
            this.title = "";
            this.body = "";
            this.detail = "";
            this.status = Status.NONE;
            this.toolName = "";
            this.toolKind = "";
            this.path = "";
            this.writeContent = "";
            this.diffOldText = "";
            this.diffNewText = "";
            this.diffPath = "";
            this.taskDescription = "";
            this.childSessionId = "";
            this.childBody = "";
            this.retryText = "";
            this.lastChildLine = "";
        }

        /** Elapsed/duration in ms: frozen at {@code endedMs} once set,
         *  otherwise ticking from {@code startedMs} to {@code nowMs}.
         *  Zero when this item was never timed (e.g. replay history). */
        public long durationMs(long nowMs) {
            if (startedMs <= 0) return 0;
            long end = endedMs > 0 ? endedMs : nowMs;
            return Math.max(0, end - startedMs);
        }

        public boolean hasDuration() {
            return startedMs > 0;
        }

        /** True when a diff was captured for this item (#34). */
        public boolean hasDiff() {
            return !nullToEmpty(diffOldText).isEmpty()
                    || !nullToEmpty(diffNewText).isEmpty();
        }
    }

    private final List<Item> items = new ArrayList<>();
    private final List<Item> earlierItems = new ArrayList<>();
    private boolean loadMode;
    private String boundSessionId;
    private final Map<String, Item> chunksByKey = new HashMap<>();
    private final Map<String, Item> toolsById = new HashMap<>();
    /** Child session id -> parent subagent card (#35 round 2). */
    private final Map<String, Item> subagentByChildSession = new HashMap<>();
    /** Message key -> subagent card for a routed {@code <subagent>}
     *  completion message stream (best-effort; shape unproven). */
    private final Map<String, Item> subagentChunksByKey = new HashMap<>();
    private final List<String> availableCommands = new ArrayList<>();
    /** Full command entries (#29) parallel to {@code availableCommands}:
     *  names plus descriptions for the slash-row picker. */
    private final List<CommandInfo> availableCommandInfos = new ArrayList<>();
    private long usageUsed;
    private long usageSize;
    private final Clock clock;
    private boolean promptInFlight;
    private boolean stopped;
    /** Monotonic seq for prompt-error item ids; deliberately NOT
     *  cleared by {@link #reset()} so ids stay unique per reducer. */
    private long promptErrorSeq;

    public TimelineReducer() {
        this(SYSTEM_CLOCK);
    }

    public TimelineReducer(Clock clock) {
        this.clock = clock == null ? SYSTEM_CLOCK : clock;
    }

    private long nowMs() {
        return clock.nowMs();
    }

    /** Maps a fixture status word to a timeline status; unknown or null
     *  words map to {@link Status#PENDING} (a tool call that has not
     *  reported completion yet). */
    public static Status mapStatus(String raw) {
        if (raw == null) return Status.PENDING;
        String s = raw.trim();
        if ("pending".equalsIgnoreCase(s)) return Status.PENDING;
        if ("in_progress".equalsIgnoreCase(s)) return Status.RUNNING;
        if ("completed".equalsIgnoreCase(s)) return Status.DONE;
        if ("failed".equalsIgnoreCase(s)) return Status.FAILED;
        return Status.PENDING;
    }

    public synchronized void apply(JSONObject updateParams) {
        if (updateParams == null) return;
        try {
            // Session isolation: once bound, drops updates belonging to
            // any other session (stale streams after a switch/new
            // session). Forwarded subagent child updates are NOT
            // foreign-session traffic: they arrive on the parent
            // sessionId with _meta.opencode/child-session and are
            // routed into their subagent card below (#35 round 2,
            // proven by live capture). Unbound, or a params payload
            // without a sessionId, applies as before.
            String paramsSessionId = updateParams.optString("sessionId", "");
            if (boundSessionId != null && !boundSessionId.isEmpty()
                    && !paramsSessionId.isEmpty()
                    && !paramsSessionId.equals(boundSessionId)) {
                return;
            }
            JSONObject update = updateParams.optJSONObject("update");
            if (update == null) return;
            // Forwarded child-session updates (#35 round 2, proven):
            // they arrive on the PARENT sessionId carrying
            // _meta.opencode/child-session. Route them into the
            // matching subagent card — never into parent items.
            JSONObject childMeta = childSessionMeta(update);
            if (childMeta != null) {
                handleChildUpdate(update, childMeta);
                return;
            }
            String kind = update.optString("sessionUpdate", "");
            if ("user_message_chunk".equals(kind)) {
                handleUserChunk(update);
            } else if ("agent_message_chunk".equals(kind)) {
                // Best-effort <subagent> completion routing (#35
                // round 2; delivery shape NOT captured — see
                // subagentCompletionCard): a parent chunk naming a
                // registered child session completes that card
                // instead of becoming a parent message.
                Item routed = subagentCompletionCard(update);
                if (routed != null) {
                    routeSubagentCompletion(routed, update);
                } else {
                    Item item = findOrCreateChunk(Kind.AGENT, update.optString("messageId", ""));
                    item.body = nullToEmpty(item.body) + chunkText(update);
                    noteChunk(item);
                }
            } else if ("agent_thought_chunk".equals(kind)) {
                Item item = findOrCreateChunk(Kind.THOUGHT, update.optString("messageId", ""));
                item.body = nullToEmpty(item.body) + chunkText(update);
                noteChunk(item);
            } else if ("tool_call".equals(kind) || "tool_call_update".equals(kind)) {
                // Belt-and-braces child routing (#35 round 2): a
                // "<childSid>:call_…" toolCallId whose prefix is a
                // registered child session routes into its card even
                // if _meta was stripped upstream.
                Item card = cardForChildToolCall(update.optString("toolCallId", ""));
                if (card != null) {
                    routeChildTool(card, update);
                } else {
                    handleTool(update);
                }
            } else if ("usage_update".equals(kind)) {
                // Absolute snapshot, never accumulated: a repeated or
                // post-compact update replaces the prior values, so
                // duplicates are idempotent. Negative values are
                // malformed token counts; clamp them to the honest
                // zero/unknown floor instead of storing them.
                if (update.has("used")) {
                    usageUsed = Math.max(0, update.optLong("used", usageUsed));
                } else if (update.has("totalTokens")) {
                    usageUsed = Math.max(0, update.optLong("totalTokens", usageUsed));
                }
                if (update.has("size")) {
                    usageSize = Math.max(0, update.optLong("size", usageSize));
                }
            } else if ("available_commands_update".equals(kind)) {
                JSONArray arr = update.optJSONArray("availableCommands");
                if (arr != null) {
                    List<String> names = new ArrayList<>();
                    List<CommandInfo> infos = new ArrayList<>();
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.optJSONObject(i);
                        String name = o != null ? o.optString("name", "") : arr.optString(i, "");
                        if (name.isEmpty()) continue;
                        names.add(name);
                        String description = o != null
                                ? o.optString("description", "") : "";
                        String hint = "";
                        if (o != null) {
                            JSONObject input = o.optJSONObject("input");
                            if (input != null) hint = input.optString("hint", "");
                        }
                        infos.add(new CommandInfo(name, description, hint));
                    }
                    availableCommands.clear();
                    availableCommands.addAll(names);
                    availableCommandInfos.clear();
                    availableCommandInfos.addAll(infos);
                }
            }
            // Unknown kinds are ignored by design.
        } catch (Exception ignored) {
            // Malformed updates must never crash the screen (spec §2.6).
        }
    }

    /** Local echo for a prompt the screen just sent. A later
     *  {@code user_message_chunk} carrying the same text adopts this item
     *  (records its messageId) instead of duplicating it. */
    public synchronized void appendLocalUser(String text) {
        appendLocalUser(text, null);
    }

    /**
     * Attachment-aware local echo (#22): {@code text} may be empty for
     * an attachment-only prompt. The echo carries display copies of the
     * staged attachments so the bubble renders chips immediately;
     * replay reconciliation keeps them (see {@link #handleUserChunk}).
     */
    public synchronized void appendLocalUser(String text,
                                             List<Attachment> attachments) {
        if (text == null) return;
        finishStreamingChunks(null);
        Item item = new Item(Kind.USER, null);
        item.body = text;
        if (attachments != null && !attachments.isEmpty()) {
            item.attachments = new ArrayList<>(attachments);
        }
        item.status = Status.NONE;
        item.localEcho = true;
        items.add(item);
    }

    /** Appends a failed-prompt error card (#error-display). Finishes any
     *  live chunk stream first so no cursor lands on the card, mirroring
     *  {@link #appendLocalUser}. Null text fields read as "". */
    public synchronized void appendPromptError(PromptError.Kind kind, String cleaned,
            String raw, String retryText) {
        finishStreamingChunks(null);
        Item item = new Item(Kind.ERROR, "prompt-error-" + promptErrorSeq++);
        item.body = nullToEmpty(cleaned);
        item.detail = nullToEmpty(raw);
        item.status = Status.FAILED;
        item.errorKind = kind;
        item.retryText = nullToEmpty(retryText);
        items.add(item);
    }

    public synchronized void reset() {
        items.clear();
        earlierItems.clear();
        loadMode = false;
        boundSessionId = null;
        chunksByKey.clear();
        toolsById.clear();
        subagentByChildSession.clear();
        subagentChunksByKey.clear();
        availableCommands.clear();
        availableCommandInfos.clear();
        usageUsed = 0;
        usageSize = 0;
        promptInFlight = false;
        stopped = false;
    }

    // --- Prompt lifecycle / streaming polish (#21) ---

    /** A prompt (or Continue) was just sent: streaming affordances arm
     *  and any previous stopped state clears. Item bodies are kept. */
    public synchronized void onPromptStarted() {
        promptInFlight = true;
        stopped = false;
    }

    /** The in-flight prompt ended. Streaming cursors clear and running
     *  durations freeze; {@code cancelled} latches the stopped state
     *  (partial output is retained verbatim) that gates Continue. */
    public synchronized void onPromptFinished(boolean cancelled) {
        promptInFlight = false;
        stopped = cancelled;
        finishStreamingChunks(null);
        freezeRunningTools();
    }

    /** User pressed Stop: the prompt is winding down, so cursors clear
     *  and durations freeze now, and the stopped state latches (the UI
     *  flips dot/title/status immediately, mockup-style). Idempotent;
     *  the later {@link #onPromptFinished(boolean)} confirms it. */
    public synchronized void markCancelled() {
        stopped = true;
        finishStreamingChunks(null);
        freezeRunningTools();
    }

    public synchronized boolean isPromptInFlight() {
        return promptInFlight;
    }

    public synchronized boolean isStopped() {
        return stopped;
    }

    /** Continue is offered only after a stop/cancel that has actually
     *  finished: never while a prompt is in flight, never after a
     *  normal finish. Session presence is the screen's concern. */
    public synchronized boolean canContinue() {
        return stopped && !promptInFlight;
    }

    /** Body as rendered: the raw {@code body} plus the streaming cursor
     *  while this agent/thought item is the live stream of an in-flight
     *  prompt. Derived on each call (never written back), so repeated
     *  rebuilds cannot duplicate the cursor. */
    public synchronized String displayBody(Item item) {
        if (item == null) return "";
        String body = nullToEmpty(item.body);
        if (promptInFlight && item.streaming
                && (item.kind == Kind.AGENT || item.kind == Kind.THOUGHT)) {
            return body + STREAMING_CURSOR;
        }
        return body;
    }

    /** "4s" / "1m 05s" / "1h 01m 01s" for a duration in ms. */
    public static String formatDuration(long durationMs) {
        long totalSeconds = Math.max(0, durationMs) / 1000;
        long hours = totalSeconds / 3600;
        long minutes = (totalSeconds % 3600) / 60;
        long seconds = totalSeconds % 60;
        if (hours > 0) {
            return hours + "h " + pad2(minutes) + "m " + pad2(seconds) + "s";
        }
        if (minutes > 0) {
            return minutes + "m " + pad2(seconds) + "s";
        }
        return seconds + "s";
    }

    private static String pad2(long value) {
        return value < 10 ? "0" + value : Long.toString(value);
    }

    /** Records a chunk on {@code item}: starts its timer on the first
     *  chunk, marks it the sole streaming item, and freezes any other
     *  chunk stream (a thought ends when the answer/tool begins).
     *  Replay (load mode) items stay untimed so folded history never
     *  shows replay-paced durations. */
    private void noteChunk(Item item) {
        finishStreamingChunks(item);
        item.streaming = true;
        if (loadMode) return;
        long now = nowMs();
        if (item.startedMs <= 0) item.startedMs = now;
        item.lastChunkMs = now;
        item.endedMs = 0;
    }

    private void finishStreamingChunks(Item keep) {
        finishStreamingIn(items, keep);
        finishStreamingIn(earlierItems, keep);
    }

    private void finishStreamingIn(List<Item> list, Item keep) {
        for (Item item : list) {
            if (item == keep || !item.streaming) continue;
            item.streaming = false;
            if (item.kind == Kind.THOUGHT && item.startedMs > 0 && item.endedMs <= 0) {
                // A thought's duration ends at its last chunk, not at
                // whatever happened to follow it.
                item.endedMs = item.lastChunkMs > 0 ? item.lastChunkMs : nowMs();
            }
        }
    }

    private void freezeRunningTools() {
        freezeRunningIn(items);
        freezeRunningIn(earlierItems);
    }

    private void freezeRunningIn(List<Item> list) {
        long now = nowMs();
        for (Item item : list) {
            if (item.kind == Kind.TOOL && item.endedMs <= 0
                    && (item.status == Status.RUNNING || item.status == Status.PENDING)) {
                item.endedMs = now;
            }
        }
    }

    public synchronized List<Item> getItems() {
        return new ArrayList<>(items);
    }

    /** Items collected while load mode was on (session/load replay). */
    public synchronized List<Item> getEarlierItems() {
        return new ArrayList<>(earlierItems);
    }

    /**
     * Load mode: while on, newly created items collect into the earlier
     * list (rendered as the folded "Earlier" history) instead of the
     * live list. Chunk/tool indexes span both lists, so a message that
     * starts in replay keeps appending after load mode ends. The screen
     * turns load mode on before calling session/load and off when the
     * replay goes quiet (there is no load-result callback in the
     * binder API).
     */
    public synchronized void setLoadMode(boolean loadMode) {
        this.loadMode = loadMode;
    }

    public synchronized boolean isLoadMode() {
        return loadMode;
    }

    /** Binds the reducer to one session: updates whose params carry a
     *  different sessionId are dropped. Null/empty unbinds. Cleared by
     *  {@link #reset()}.
     *
     *  <p>Binding to a <em>different</em> session also clears any usage
     *  reported for the previous binding (#22): the ring goes unknown
     *  until the newly bound session reports its own usage, never
     *  carrying one session's tokens over to another. Re-binding the
     *  same id is a no-op for usage, so an idempotent re-bind cannot
     *  wipe live values. Callers that {@link #reset()} before binding
     *  (poll-success adoption, session switch) are unaffected — the
     *  usage is already zero there. */
    public synchronized void setSessionId(String sessionId) {
        boolean changed = boundSessionId == null
            ? sessionId != null
            : !boundSessionId.equals(sessionId);
        if (changed) {
            usageUsed = 0;
            usageSize = 0;
        }
        boundSessionId = sessionId;
    }

    public synchronized String getSessionId() {
        return boundSessionId;
    }

    private List<Item> activeList() {
        return loadMode ? earlierItems : items;
    }

    public synchronized long getUsageUsed() {
        return usageUsed;
    }

    public synchronized long getUsageSize() {
        return usageSize;
    }

    /** True when a context percentage is computable, i.e. the bound
     *  session has reported a positive {@code size}. A reported
     *  {@code used} without a size is still exposed via
     *  {@link #getUsageUsed()} but yields no honest percentage. */
    public synchronized boolean hasUsage() {
        return usageSize > 0;
    }

    public synchronized List<String> getAvailableCommands() {
        return new ArrayList<>(availableCommands);
    }

    /** Full command entries (name + description) from the latest
     *  {@code available_commands_update}; empty before the first. */
    public synchronized List<CommandInfo> getAvailableCommandInfos() {
        return new ArrayList<>(availableCommandInfos);
    }

    private void handleUserChunk(JSONObject update) {
        finishStreamingChunks(null);
        String messageId = update.optString("messageId", "");
        String text = chunkText(update);
        // Replay link blocks (#22): display attachments for cards that
        // have none yet. A live local echo already carries its staged
        // set, which stays authoritative — replay links never duplicate
        // chips onto it.
        List<Attachment> linkAttachments = chunkAttachments(update);
        if (!messageId.isEmpty()) {
            String key = chunkKey(Kind.USER, messageId);
            Item known = chunksByKey.get(key);
            if (known != null) {
                known.body = nullToEmpty(known.body) + text;
                if (known.attachments.isEmpty()) {
                    known.attachments.addAll(linkAttachments);
                }
                return;
            }
            Item local = findLocalEcho(text);
            if (local != null) {
                local.id = messageId;
                local.localEcho = false;
                if (local.attachments.isEmpty()) {
                    local.attachments.addAll(linkAttachments);
                }
                chunksByKey.put(key, local);
                return;
            }
            Item item = new Item(Kind.USER, messageId);
            item.body = text;
            item.attachments.addAll(linkAttachments);
            item.status = Status.NONE;
            activeList().add(item);
            chunksByKey.put(key, item);
            return;
        }
        if (findLocalEcho(text) != null) return;
        Item last = lastItem();
        if (last != null && last.kind == Kind.USER) {
            last.body = nullToEmpty(last.body) + text;
            if (last.attachments.isEmpty()) {
                last.attachments.addAll(linkAttachments);
            }
        } else {
            Item item = new Item(Kind.USER, "");
            item.body = text;
            item.attachments.addAll(linkAttachments);
            item.status = Status.NONE;
            activeList().add(item);
        }
    }

    /**
     * Display attachments from a user chunk's link blocks (#22):
     * {@code resource_link}/{@code resource} content (single block per
     * the schema; an array form is tolerated) becomes path-less display
     * copies — name/mime/size only, since replayed local copies may be
     * gone. Text chunks yield an empty list.
     */
    private static List<Attachment> chunkAttachments(JSONObject update) {
        List<Attachment> out = new ArrayList<>();
        JSONArray arr = update.optJSONArray("content");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                addLinkAttachment(out, arr.optJSONObject(i));
            }
            return out;
        }
        addLinkAttachment(out, update.optJSONObject("content"));
        return out;
    }

    private static void addLinkAttachment(List<Attachment> out,
                                          JSONObject block) {
        if (block == null) return;
        String type = block.optString("type", "");
        if (!"resource_link".equals(type) && !"resource".equals(type)) {
            return;
        }
        String mimeType = block.optString("mimeType", "");
        String name = block.optString("name", "");
        if (name.isEmpty()) {
            String uri = block.optString("uri", "");
            int slash = uri.lastIndexOf('/');
            name = slash >= 0 ? uri.substring(slash + 1) : uri;
            int query = name.indexOf('?');
            if (query >= 0) name = name.substring(0, query);
        }
        if (name.isEmpty()) name = "file";
        out.add(new Attachment("", name, kindForMime(mimeType), mimeType,
                block.optLong("size", 0), null));
    }

    private static AttachmentKind kindForMime(String mimeType) {
        if (mimeType == null) return AttachmentKind.TEXT;
        String mime = mimeType.trim().toLowerCase(java.util.Locale.ROOT);
        if ("application/pdf".equals(mime)) return AttachmentKind.PDF;
        // SVG ships as image/svg+xml but is a text file (#22 spec).
        if (mime.startsWith("image/") && !"image/svg+xml".equals(mime)) {
            return AttachmentKind.IMAGE;
        }
        return AttachmentKind.TEXT;
    }

    private Item findOrCreateChunk(Kind kind, String messageId) {
        if (!messageId.isEmpty()) {
            String key = chunkKey(kind, messageId);
            Item item = chunksByKey.get(key);
            if (item != null) return item;
            item = newChunkItem(kind, messageId);
            chunksByKey.put(key, item);
            return item;
        }
        Item last = lastItem();
        if (last != null && last.kind == kind) return last;
        return newChunkItem(kind, "");
    }

    private Item newChunkItem(Kind kind, String id) {
        Item item = new Item(kind, id);
        if (kind == Kind.THOUGHT) item.title = "Thought";
        activeList().add(item);
        return item;
    }

    private void handleTool(JSONObject update) {
        // A tool step supersedes any chunk stream still marked live.
        finishStreamingChunks(null);
        String toolCallId = update.optString("toolCallId", "");
        Item item = toolCallId.isEmpty() ? null : toolsById.get(toolCallId);
        if (item == null) {
            item = new Item(Kind.TOOL, toolCallId.isEmpty() ? null : toolCallId);
            item.status = Status.PENDING;
            if (!loadMode && item.startedMs <= 0) item.startedMs = nowMs();
            activeList().add(item);
            if (!toolCallId.isEmpty()) toolsById.put(toolCallId, item);
        }
        String name = update.optString("name", "");
        if (!name.isEmpty()) item.toolName = name;
        String toolKind = update.optString("kind", "");
        if (!toolKind.isEmpty()) item.toolKind = toolKind;
        String title = update.optString("title", "");
        if (!title.isEmpty()) {
            item.title = title;
        } else if (item.title == null || item.title.isEmpty()) {
            item.title = name;
        }
        // Live task-card signals (#35 round 2, proven shapes — see
        // TaskCard): sticky background latch, subagent description,
        // classification, and the launch-ack child-session link.
        // Evaluated against the item's stored name/title (updates
        // routinely omit them) plus this update's rawInput/rawOutput.
        JSONObject rawInput = update.optJSONObject("rawInput");
        JSONObject rawOutput = update.optJSONObject("rawOutput");
        JSONObject outMeta = rawOutput == null ? null
            : rawOutput.optJSONObject("metadata");
        if (rawInput != null && rawInput.optBoolean("background", false)) {
            item.background = true;
        }
        if (rawInput != null) {
            String description = rawInput.optString("description", "");
            if (!description.isEmpty()) item.taskDescription = description;
        }
        if (!item.task && TaskCard.classify(item.toolName, item.title,
                item.background, hasSubagentInput(rawInput))) {
            item.task = true;
        }
        if (item.task && outMeta != null) {
            String childSid = outMeta.optString("sessionID", "");
            if (!childSid.isEmpty()) {
                item.childSessionId = childSid;
                subagentByChildSession.put(childSid, item);
            }
        }
        if (update.has("status")) {
            Status previous = item.status;
            Status mapped = mapStatus(update.optString("status", ""));
            // Launch/backgrounding ack (#35 round 2, proven): a
            // completed update whose rawOutput.metadata.status is
            // "running" means the work is still running — the
            // subagent launch ack and the background-shell ack both
            // take this shape. Effective status stays RUNNING (no
            // terminal freeze); elapsed continues. Only task cards
            // get this reading — plain tools keep wire semantics.
            boolean runningAck = item.task && mapped == Status.DONE
                && outMeta != null && "running".equalsIgnoreCase(
                    outMeta.optString("status", "").trim());
            if (runningAck) mapped = Status.RUNNING;
            // Terminal statuses are sticky (#35): an out-of-order or
            // duplicated in_progress/pending after completed/failed
            // must not resurrect the card, and a completed<->failed
            // flip keeps the first terminal outcome. Content/title
            // updates below still apply (late output is tolerated);
            // only the status (and its frozen duration) sticks. A
            // cancel/prompt-finish freeze is not terminal — the
            // status stays RUNNING/PENDING there — so the resume
            // path below is unaffected.
            boolean terminalBefore = previous == Status.DONE
                || previous == Status.FAILED;
            boolean regression = terminalBefore
                && (mapped == Status.PENDING || mapped == Status.RUNNING);
            boolean terminalFlip = terminalBefore && mapped != previous
                && (mapped == Status.DONE || mapped == Status.FAILED);
            if (!regression && !terminalFlip) {
                item.status = mapped;
            }
            if (!loadMode && item.status == mapped) {
                if (item.startedMs <= 0) item.startedMs = nowMs();
                if ((item.status == Status.DONE || item.status == Status.FAILED)
                        && item.endedMs <= 0) {
                    item.endedMs = nowMs();
                } else if (item.status == Status.RUNNING && item.endedMs > 0
                        && previous != Status.DONE && previous != Status.FAILED) {
                    // Resumed after a cancel/finish freeze: resume the
                    // tick, excluding the frozen gap from the duration.
                    item.startedMs += nowMs() - item.endedMs;
                    item.endedMs = 0;
                }
            }
        }
        String contentText = toolContentText(update);
        if (!contentText.isEmpty()) item.body = contentText;
        // Diff capture (#34) before detail: when a rendered diff
        // replaces the raw old/new blobs, they are suppressed from the
        // mono detail block below (the diff view shows them properly).
        DiffCapture diff = toolDiff(update);
        if (!diff.path.isEmpty()) item.diffPath = diff.path;
        if (!diff.oldText.isEmpty()) item.diffOldText = diff.oldText;
        if (!diff.newText.isEmpty()) item.diffNewText = diff.newText;
        String detail = buildDetail(update, diff.present || item.hasDiff());
        if (update.optJSONObject("rawInput") != null && !detail.isEmpty()) {
            item.detail = detail;
        } else if ((item.detail == null || item.detail.isEmpty()) && !detail.isEmpty()) {
            item.detail = detail;
        }
        // Collapsed-write summary captures (#29): named independently
        // of body/detail so the expanded rendering above is unchanged.
        // Latest non-empty report wins, so a path landing on the
        // completion update still fills an item created earlier.
        String path = toolPath(update);
        if (!path.isEmpty()) item.path = path;
        String written = toolWriteContent(update);
        if (!written.isEmpty()) item.writeContent = written;
    }

    /** True when rawInput carries a non-empty subagent prompt signal
     *  ({@code description}/{@code prompt}/{@code agent} — the proven
     *  in_progress shape; the initial tool_call carries none). */
    private static boolean hasSubagentInput(JSONObject rawInput) {
        if (rawInput == null) return false;
        return !rawInput.optString("description", "").isEmpty()
            || !rawInput.optString("prompt", "").isEmpty()
            || !rawInput.optString("agent", "").isEmpty();
    }

    /** The {@code _meta["opencode/child-session"]} object of an update,
     *  or null for parent-originated updates (the discriminator). */
    private static JSONObject childSessionMeta(JSONObject update) {
        JSONObject meta = update.optJSONObject("_meta");
        return meta == null ? null : meta.optJSONObject("opencode/child-session");
    }

    /** Card for a forwarded child update, or null when unresolvable
     *  (the update is then dropped — never leaked as a parent item).
     *  Primary link: child session id registered at launch ack.
     *  Fallback: _meta title matches a card's captured description
     *  (the proven equal strings), registering the id for later. */
    private Item resolveSubagentCard(String childId, String metaTitle) {
        if (childId != null && !childId.isEmpty()) {
            Item known = subagentByChildSession.get(childId);
            if (known != null) return known;
        }
        String wanted = metaTitle == null ? "" : metaTitle.trim();
        if (!wanted.isEmpty()) {
            Item found = findCardByDescription(wanted);
            if (found != null) {
                if (childId != null && !childId.isEmpty()) {
                    subagentByChildSession.put(childId, found);
                }
                return found;
            }
        }
        return null;
    }

    private Item findCardByDescription(String description) {
        Item inItems = findCardByDescriptionIn(items, description);
        return inItems != null ? inItems
            : findCardByDescriptionIn(earlierItems, description);
    }

    private Item findCardByDescriptionIn(List<Item> list, String description) {
        for (Item item : list) {
            if (TaskCard.isSubagent(item)
                    && description.equalsIgnoreCase(
                        nullToEmpty(item.taskDescription).trim())) {
                return item;
            }
        }
        return null;
    }

    /** Routes one forwarded child update into its card. Tool kinds
     *  append a deduped status line plus any content text; message
     *  chunks append streaming text; everything else (usage,
     *  commands, user chunks) is ignored so child traffic can never
     *  move the parent ring or transcript. */
    private void handleChildUpdate(JSONObject update, JSONObject meta) {
        Item card = resolveSubagentCard(meta.optString("id", ""),
            meta.optString("title", ""));
        if (card == null) return;
        String kind = update.optString("sessionUpdate", "");
        if ("tool_call".equals(kind) || "tool_call_update".equals(kind)) {
            routeChildTool(card, update);
        } else if ("agent_message_chunk".equals(kind)
                || "agent_thought_chunk".equals(kind)) {
            appendChildText(card, chunkText(update));
        }
    }

    /** Card registered for a {@code "<childSid>:call_…"} toolCallId. */
    private Item cardForChildToolCall(String toolCallId) {
        if (toolCallId == null) return null;
        int separator = toolCallId.indexOf(':');
        if (separator <= 0) return null;
        return subagentByChildSession.get(toolCallId.substring(0, separator));
    }

    /** Appends one child tool event to the card: a deduped
     *  {@code "▸ title (status)"} line, then any content text the
     *  update carried (once — repeated updates must not duplicate). */
    private void routeChildTool(Item card, JSONObject update) {
        String title = update.optString("title", "").trim();
        if (title.isEmpty()) title = update.optString("name", "").trim();
        if (title.isEmpty()) {
            title = update.optString("toolCallId", "");
        }
        String status = update.optString("status", "").trim();
        String line = status.isEmpty() ? "\u25b8 " + title
            : "\u25b8 " + title + " (" + status + ")";
        appendChildLine(card, line);
        String content = toolContentText(update);
        if (!content.isEmpty()
                && !nullToEmpty(card.childBody).endsWith(content)) {
            appendChildText(card, content);
        }
    }

    private void appendChildLine(Item card, String line) {
        if (line.equals(card.lastChildLine)) return;
        card.lastChildLine = line;
        String body = nullToEmpty(card.childBody);
        if (!body.isEmpty() && !body.endsWith("\n")) body += "\n";
        card.childBody = body + line + "\n";
    }

    private void appendChildText(Item card, String text) {
        if (text == null || text.isEmpty()) return;
        card.childBody = nullToEmpty(card.childBody) + text;
    }

    /**
     * Routes a completion chunk into its card cleanly (#41): only the
     * wrapper's session output lands in {@code childBody} (tags and the
     * "Session output:" marker stripped), and any parent continuation
     * text after {@code </subagent>} in the SAME chunk becomes a normal
     * parent agent message instead of hiding inside the card. An
     * incomplete chunk (no closing tag) keeps the raw-append fallback so
     * partial tags never duplicate as the stream continues.
     */
    private void routeSubagentCompletion(Item card, JSONObject update) {
        String text = chunkText(update);
        SubagentMessage.Split split = SubagentMessage.parseFirst(text,
                card.childSessionId);
        if (split == null) {
            appendChildText(card, text);
            return;
        }
        if (!split.body.isEmpty()) appendChildText(card, split.body);
        if (!split.trailing.isEmpty()) {
            Item parent = findOrCreateChunk(Kind.AGENT,
                    update.optString("messageId", ""));
            parent.body = nullToEmpty(parent.body) + split.trailing;
            noteChunk(parent);
        }
    }

    /** Best-effort {@code <subagent>} completion detection (#35 round
     * 2) — the delivery shape was NOT captured (child still running
     *  at 180s), so this is deliberately narrow: a parent agent chunk
     *  whose text contains {@code <subagent} <em>and</em> a registered
     *  child session id completes that running card (status DONE,
     *  duration frozen); the chunk text appends to the card instead
     *  of the parent transcript. Later chunks of the same messageId
     *  keep routing via {@link #subagentChunksByKey}. Anything else
     *  (quoted tag, unknown session) stays a normal parent chunk. */
    private Item subagentCompletionCard(JSONObject update) {
        String messageId = update.optString("messageId", "");
        String key = messageId.isEmpty() ? null : chunkKey(Kind.AGENT, messageId);
        if (key != null) {
            Item known = subagentChunksByKey.get(key);
            if (known != null) return known;
        }
        String text = chunkText(update);
        if (!text.contains("<subagent")) return null;
        for (Map.Entry<String, Item> entry : subagentByChildSession.entrySet()) {
            Item card = entry.getValue();
            String childSid = entry.getKey();
            if (card == null || childSid.isEmpty()
                    || !text.contains(childSid)) {
                continue;
            }
            if (card.status != Status.RUNNING
                    && card.status != Status.PENDING) {
                continue;
            }
            if (key != null) subagentChunksByKey.put(key, card);
            if (!loadMode && card.endedMs <= 0) {
                card.endedMs = nowMs();
            }
            card.status = Status.DONE;
            card.streaming = false;
            return card;
        }
        return null;
    }

    /** Primary file path named by this update: first ACP location,
     *  else rawInput filePath/path, else a diff-content path. */
    private static String toolPath(JSONObject update) {
        JSONArray locations = update.optJSONArray("locations");
        if (locations != null) {
            for (int i = 0; i < locations.length(); i++) {
                JSONObject loc = locations.optJSONObject(i);
                if (loc == null) continue;
                String path = loc.optString("path", "");
                if (!path.isEmpty()) return path;
            }
        }
        JSONObject raw = update.optJSONObject("rawInput");
        if (raw != null) {
            String path = raw.optString("filePath", "");
            if (!path.isEmpty()) return path;
            path = raw.optString("path", "");
            if (!path.isEmpty()) return path;
        }
        JSONArray content = update.optJSONArray("content");
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                JSONObject entry = content.optJSONObject(i);
                if (entry == null) continue;
                String path = entry.optString("path", "");
                if (!path.isEmpty()) return path;
            }
        }
        return "";
    }

    /** Written text named by this update: rawInput content (write) or
     *  newString (edit), else diff newText. No diff parsing beyond
     *  taking the new text as-is. */
    private static String toolWriteContent(JSONObject update) {
        JSONObject raw = update.optJSONObject("rawInput");
        if (raw != null) {
            String text = raw.optString("content", "");
            if (!text.isEmpty()) return text;
            text = raw.optString("newString", "");
            if (!text.isEmpty()) return text;
        }
        JSONArray content = update.optJSONArray("content");
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                JSONObject entry = content.optJSONObject(i);
                if (entry == null) continue;
                String text = entry.optString("newText", "");
                if (!text.isEmpty()) return text;
            }
        }
        return "";
    }

    private Item findLocalEcho(String text) {
        for (Item item : items) {
            if (item.kind == Kind.USER && item.localEcho && text.equals(item.body)) {
                return item;
            }
        }
        return null;
    }

    private Item lastItem() {
        List<Item> active = activeList();
        return active.isEmpty() ? null : active.get(active.size() - 1);
    }

    private static String chunkKey(Kind kind, String messageId) {
        return kind.name() + ":" + messageId;
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    private static String chunkText(JSONObject update) {
        JSONObject content = update.optJSONObject("content");
        if (content != null) return content.optString("text", "");
        Object raw = update.opt("content");
        if (raw instanceof String) return (String) raw;
        return update.optString("text", "");
    }

    private static String toolContentText(JSONObject update) {
        JSONArray arr = update.optJSONArray("content");
        if (arr == null) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject entry = arr.optJSONObject(i);
            if (entry == null) continue;
            JSONObject inner = entry.optJSONObject("content");
            if (inner != null) {
                sb.append(inner.optString("text", ""));
            } else {
                sb.append(entry.optString("text", ""));
            }
        }
        return sb.toString();
    }

    /** Diff sides named by one update (#34): the first {@code diff}
     *  content entry (or any entry carrying oldText/newText), else
     *  rawInput {@code oldString}/{@code newString} (edit tools before
     *  diff enrichment). Latest non-empty values win at the call site,
     *  so a completion update can fill in what the start omitted. */
    private static final class DiffCapture {
        String path = "";
        String oldText = "";
        String newText = "";
        boolean present;
    }

    private static DiffCapture toolDiff(JSONObject update) {
        DiffCapture capture = new DiffCapture();
        JSONArray content = update.optJSONArray("content");
        if (content != null) {
            for (int i = 0; i < content.length(); i++) {
                JSONObject entry = content.optJSONObject(i);
                if (entry == null) continue;
                boolean isDiff = "diff".equals(entry.optString("type", ""))
                        || entry.has("oldText") || entry.has("newText");
                if (!isDiff) continue;
                capture.present = true;
                capture.path = entry.optString("path", "");
                capture.oldText = entry.optString("oldText", "");
                capture.newText = entry.optString("newText", "");
                return capture;
            }
        }
        JSONObject raw = update.optJSONObject("rawInput");
        if (raw != null && (raw.has("oldString") || raw.has("newString"))) {
            capture.present = true;
            capture.oldText = raw.optString("oldString", "");
            capture.newText = raw.optString("newString", "");
        }
        return capture;
    }

    private static String buildDetail(JSONObject update, boolean suppressDiffKeys) {
        Set<String> lines = new LinkedHashSet<>();
        JSONObject raw = update.optJSONObject("rawInput");
        if (raw != null) {
            String command = raw.optString("command", "");
            if (!command.isEmpty()) lines.add(command);
            String cwd = raw.optString("cwd", "");
            if (!cwd.isEmpty()) lines.add("cwd: " + cwd);
            Iterator<String> keys = raw.keys();
            while (keys.hasNext()) {
                String key = keys.next();
                if ("command".equals(key) || "cwd".equals(key)) continue;
                // #34: with a rendered diff taking their place, the raw
                // old/new/write blobs stay out of the mono detail.
                if (suppressDiffKeys && ("oldString".equals(key)
                        || "newString".equals(key)
                        || "content".equals(key))) {
                    continue;
                }
                Object value = raw.opt(key);
                if (value instanceof String || value instanceof Number
                        || value instanceof Boolean) {
                    String text = String.valueOf(value);
                    if (!text.isEmpty()) lines.add(key + ": " + text);
                }
            }
        }
        JSONArray locations = update.optJSONArray("locations");
        if (locations != null) {
            for (int i = 0; i < locations.length(); i++) {
                JSONObject loc = locations.optJSONObject(i);
                if (loc == null) continue;
                String path = loc.optString("path", "");
                if (!path.isEmpty()) lines.add(path);
            }
        }
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (sb.length() > 0) sb.append('\n');
            sb.append(line);
        }
        return sb.toString();
    }
}
