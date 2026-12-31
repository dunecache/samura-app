# #41 Strip `<subagent>` wrapper in completed task card body — design + plan

Ticket: dunecache/samura#41 · Parent #35 · Spec authority: the issue text + the
captured fixture `spike/fixtures-bionic/prompt_subagent_done.json`.

## Proven wire shape (captured)

Completion arrives as ONE parent `agent_message_chunk` (messageId
`msg_…`) whose `content.text` is:

```
<subagent id="ses_d84b…">
The subagent has gone idle.

Session output:
PONG
</subagent>
DONE
```

i.e. wrapper open tag, inside text with a `Session output:` marker, close
tag, then parent continuation text in the SAME chunk. A separate later
`agent_message_chunk` ("DONE", different messageId) also exists on the wire.

## Current behavior (shipped #35 round 2)

`TimelineReducer.subagentCompletionCard` matches any parent chunk whose
text contains `<subagent` and a registered child session id: flips the
card RUNNING→DONE and appends the ENTIRE RAW chunk text (tags included)
into `card.childBody`. Later chunks of the same messageId keep routing via
`subagentChunksByKey`.

## What changes

New pure helper `home/SubagentMessage.java`:

- `public static boolean hasWrapper(String text)` — `text` contains `<subagent`.
- `public static final class Split { public final String body; public final String trailing; }`
- `public static Split parseFirst(String text, String childSid)` — returns null
  when the text has no wrapper naming `childSid` OR no closing `</subagent>`
  (incomplete stream chunk — caller keeps today's raw-append behavior so
  partial tags never duplicate). Tag match is tolerant: the tag substring
  contains `childSid` (covers `id="ses_…"` and the older
  `sessionID=ses_child` shape in existing tests). `body` = inside text;
  when it contains a `Session output:` line, `body` = everything after that
  marker (trimmed), else the inside text trimmed. `trailing` = text after
  `</subagent>` trimmed. Never throws.

`TimelineReducer.apply` agent-chunk branch: when routed to a card, call new
`routeSubagentCompletion(card, update)`:

- `parseFirst` → null ⇒ raw append (unchanged fallback).
- else append `split.body` to `card.childBody` (empty body ⇒ nothing), and
  when `split.trailing` is non-empty, append it to the PARENT transcript as
  a normal agent message via `findOrCreateChunk(Kind.AGENT, messageId)` +
  `noteChunk` (a fresh item: this messageId never reached `chunksByKey`
  because its first chunk was routed to the card).

Card flip (RUNNING→DONE, frozen duration) stays in `subagentCompletionCard`
— unchanged. `subagentChunksByKey` routing for later chunks — unchanged.

## Files

- Create `app/app/src/main/java/com/termux/app/home/SubagentMessage.java`
- Create `app/app/src/test/java/com/termux/app/home/SubagentMessageTest.java`
- Modify `app/app/src/main/java/com/termux/app/home/TimelineReducer.java`
  (import + `routeSubagentCompletion`, reuse in the agent-chunk branch)
- Modify `app/app/src/test/java/com/termux/app/home/TimelineReducerTest.java`
  (captured-shape test + follow-on routing)

## Tasks

1. **TDD helper**: `SubagentMessageTest` first (captured-shape body ==
   "PONG", trailing == "DONE"; no-marker case; no-close-tag → null;
   unknown-sid → null; multiple wrappers; null/empty inputs), then the
   helper. Commit `feat: subagent completion splitter (#41)`.
2. **TDD reducer**: test `subagentCompletionChunkStripsWrapperAndRoutesTrailing`
   using the captured text: card DONE, `childBody == "PONG"`, one parent
   AGENT item body `"DONE"`; then a same-messageId plain chunk still routes
   into the card (unchanged), and the existing best-effort test stays green.
   Implement `routeSubagentCompletion`. Commit
   `feat: route subagent completion cleanly (#41)`.
3. Push `feature/subagent-completion-cleanup`, CI green, controller review,
   merge to master, close #41. On-device check deferred to APK round.

## Non-goals

- Background-shell completion delivery shape (still uncaptured; the
  existing best-effort path stays).
- Stripping wrappers inside `body` of tool items (the ack text mentions
  `<subagent>` in prose — must NOT be stripped).