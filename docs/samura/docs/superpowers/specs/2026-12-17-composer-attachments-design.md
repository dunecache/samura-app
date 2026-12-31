# Composer Attachments

**Date:** 2026-12-17
**Status:** proposed

## Intent

Let the user attach files to a prompt from the Samura composer. The
attachment kinds offered always match what the selected model can
actually read: text files are always allowed, images only for
image-capable models, PDFs only for PDF-capable models. Files are copied
into app-private storage and sent to OpenCode as ACP file links, so the
model sees the real files through the same pipeline as the OpenCode CLI.

## Why now

The composer is text-only today. OpenCode ACP already advertises
`promptCapabilities` with image and embedded-context support, and its
session replay already carries user prompts. The missing piece is the
app side: choosing files, filtering by model capability, staging them
somewhere OpenCode can read, and showing them in the timeline.

## Goals

- One attach button in the composer pill opens the system file picker.
- The picker offers only kinds the current model supports: UTF-8 text
  always; PNG/JPEG/GIF/WebP images when the model accepts image input;
  PDF when it accepts PDF input.
- Model capabilities come from OpenCode's local `models.json` catalog,
  with a safe text-only fallback when the catalog or model entry is
  missing or unreadable.
- Multiple files per prompt, each up to 20 MiB decoded, with the staged
  set for one prompt capped at 20 MiB total (matching OpenCode Desktop's
  picker-selection limit).
- Pending attachments appear as removable chips/thumbnails in the
  composer; sent attachments appear in the user bubble.
- Prompt text and attachments go to OpenCode as ACP content blocks
  (`text` plus one `resource_link` per file). Prompting with attachments
  and no text is allowed.
- Removing a pending chip deletes its staged copy; staged copies are
  swept on backend start and session deletion.
- Unsupported files are refused before staging with a readable toast.

## Non-goals

- Audio or video attachments; OpenCode ignores audio in ACP prompts.
- SVG as an image: SVG is a text file and goes as text.
- AVIF, BMP, HEIC, office documents, archives, or arbitrary binaries.
- Directory attachments, drag-and-drop, clipboard file paste, or camera
  capture.
- In-app document editing or a full-screen media viewer.
- Uploading to a remote file host; OpenCode receives local file links.
- Model capability discovery over the network. The app never fetches
  models.dev itself; it reads only the cache OpenCode maintains.

## Approaches considered

1. **Single attach button, capability-filtered picker, staged copies,
   ACP `resource_link` blocks (chosen).** Matches OpenCode's own file
   semantics, keeps file bytes out of JSON-RPC, and lets the app enforce
   model-visible kinds before anything is sent. The picker narrows by
   MIME type and a post-pick byte check backs it up.
2. **Separate photo and document pickers (or one all-files picker with
   post-pick warnings).** More UI, and either duplicates the same
   capability logic in two places or lets users pick kinds the model
   cannot read. OpenCode would answer with a short "unsupported" note,
   which is a worse experience than not offering the file.
3. **Embed files as text or base64 `image` blocks.** Works with the
   existing ACP transport without file paths, but inflates JSON-RPC,
   copies large payloads through memory, and loses file identity. Text
   files would be pasted into the prompt instead of remaining
   attachments. Rejected.

## Design

### Model capability source

ACP `initialize` does not expose per-model input modalities, and the
agent's `model` config option only carries `provider/model` values such
as `opencode/big-pickle`. OpenCode stores models.dev metadata in
`$HOME/.cache/opencode/models.json`, keyed by provider then model id,
with each model carrying `modalities.input` (`text`, `image`, `pdf`,
`video`, `audio`) and an `attachment` flag.

A new backend `ModelCatalog` reads that file (same `HOME` the ACP child
uses; `SamuraBackend` already receives `homeDir`):

- Split the model value on the first `/` into provider and model id;
  ids may themselves contain `/` (for example
  `gmicloud/MiniMaxAI/MiniMax-M2.7`).
- `TEXT` is always allowed.
- `IMAGE` requires `modalities.input` to contain `"image"`.
- `PDF` requires `modalities.input` to contain `"pdf"`.
- Missing file, malformed JSON, unknown provider/model, or a model with
  no `modalities.input` resolves to the safe fallback: text only.
- The parsed capability map is cached in memory with the file's
  modification time and length, so a rewritten catalog is reloaded once
  without re-parsing on every attach tap. Parsing runs off the main
  thread; the service exposes an async lookup keyed by model value.

The UI resolves capabilities whenever the confirmed `model` config value
changes (including `onConfigChanged` after a session switch or model
switch) and stores the result with the model value it belongs to. Until
a lookup finishes, attach is disabled rather than guessing. Once the
current model's capabilities resolve, pending attachments whose kind is
no longer allowed are dropped with a toast naming the removed files.

### Attachment kinds and validation

`AttachmentKind` is `TEXT`, `IMAGE`, or `PDF`.

- `IMAGE` is PNG, JPEG, GIF, or WebP, identified by magic bytes, not by
  extension or the picker's claimed MIME type.
- `PDF` is identified by the `%PDF-` signature.
- `TEXT` is any remaining file that is valid UTF-8 and contains no NUL
  byte. This covers source code, Markdown, JSON, CSV, XML, and SVG.
- Anything else (including AVIF, BMP, archives, and binaries) is
  refused.
- Each file is capped at 20 MiB decoded (20 * 1024 * 1024 =
  20,971,520 bytes), OpenCode's per-item limit. The staged set for one
  prompt is also capped at 20 MiB total, matching OpenCode Desktop's
  picker-selection limit. Since staged files are raw bytes on disk,
  their file size is the decoded size. The importer streams with hard
  per-file and remaining-total caps and stops as soon as either is
  exceeded, without loading the file into memory.
- OpenCode's image processing has a separate default
  `max_base64_bytes` limit of 5 MiB after resizing/encoding; that is a
  post-processing limit, not the attachment size limit.
- The display name comes from the picker's `OpenableColumns.DISPLAY_NAME`
  when present, else the URI's last path segment, sanitized for a file
  name; the app-generated token keeps the staged path unique.

The picker passes `*/*` as the base type with `EXTRA_MIME_TYPES` set to
the kinds allowed for the current model: text MIME types always, plus
`image/png`, `image/jpeg`, `image/gif`, `image/webp` for image-capable
models, plus `application/pdf` for PDF-capable models. Because document
providers do not always honor MIME filters, the byte classification
above is the authority and refuses mismatches before staging.

### Staging and storage

A new `AttachmentStore` lives in the backend, rooted at
`getFilesDir()/opencode/attachments`, and is owned by the service so the
activity never writes files directly.

- `TermuxService.samuraStageAttachment(Uri, callback)` runs on a
  single-thread executor: resolve metadata, check the file against the
  20 MiB per-file cap and the remaining 20 MiB total budget for the
  current prompt, stream-copy to a temp file under a fresh token
  directory, classify from the copied bytes, verify the kind is allowed
  for the requested model, then move the temp file to its final
  `<token>/<displayName>` path. On any failure the temp directory is
  deleted and the callback receives a readable error for the toast.
- The ACP child runs under the same app uid, so `file://` paths under
  `filesDir` are readable by OpenCode.
- Removing a pending chip calls the store to delete its token directory.
- All staged token directories are deleted on backend start and when a
  session is deleted. Files attached to a sent prompt remain until then
  so the timeline can keep showing thumbnails and OpenCode can still
  read the link during the turn.

### Sending

`Attachment` is an immutable value: `token`, `displayName`, `kind`,
`mimeType`, `sizeBytes`, and absolute `path`.

The backend call chain grows attachment-aware overloads while existing
text-only signatures keep delegating with an empty list:

- `TermuxService.samuraSendPrompt(sessionId, text, attachments)`
- `SamuraBackend.sendPrompt(sessionId, text, attachments)`
- `AcpClient.prompt(sessionId, text, attachments, onOk, onErr)`

`AcpClient.prompt` builds the `prompt` array in order: a `text` block
only when the text is non-empty, then one `resource_link` block per
attachment:

```json
{
  "type": "resource_link",
  "uri": "file:///data/.../attachments/<token>/<name>",
  "name": "<displayName>",
  "mimeType": "<mimeType>",
  "size": 12345
}
```

OpenCode's ACP conversion accepts `resource_link` with a `file://` URI
and loads the file itself, applying its own model-visible rules as a
second line of defense. Text files go through the same path so OpenCode
decides how to present them; images and PDFs also stay as links, which
avoids base64 bloat on the JSON-RPC pipe. A prompt with no text and one
or more attachments omits the empty text block. A prompt with neither
is never sent.

On the UI side, `onSendClicked` accepts a send when the session is live
and idle and either text or pending attachments are present. It checks
every pending attachment against the current model's resolved
capabilities (blocking with a toast on mismatch), clears the input and
tray, appends the local echo and then calls the service. `Continue`
stays text-only.

### Timeline and composer

`TimelineReducer.Item` gains an immutable `List<Attachment>` for
`USER` items (display metadata only). `appendLocalUser(text, attachments)`
keeps the existing single-argument overload. Local echo reconciliation
with replay stays text-based: when a `user_message_chunk` matches the
local echo's text, the item adopts the replay message id and keeps its
attachments. For attachment-only messages the text is empty, so matching
falls back to the oldest unmatched local user echo that has attachments
and an empty body. Replay chunks that arrive as `resource_link` or
`resource` content blocks are converted into display attachments
(`name`, `mimeType`, `size`, no local path) so loaded sessions can show
chips even though the local copies are gone. If OpenCode only replays
the text, the loaded timeline shows the text alone; that is acceptable
and does not corrupt the live session.

Composer layout (`activity_home.xml`), inside the existing composer
pill:

- A 44dp attach button sits left of `home_input` in the input row.
- A hidden attachment tray sits above the input row, a horizontal
  scroller of chips built in code like the config chips. Image chips
  show a downsampled thumbnail and file name; document chips show the
  file name and a short kind/size label. Each chip has a 44dp remove
  target.
- The attach button is enabled only when the session is live and idle,
  the model capability lookup has resolved, and the composer is not in
  flight; it is dimmed otherwise.

User bubble (`createUserHolder`/`bindHolder`) changes from a single
TextView to a vertical column inside the existing sent-bubble
background: attachment chips/thumbnails on top (if any) and the text
below. Image thumbnails are decoded downsampled from the staged path
without adding an image library; replay chips without a local path show
a text chip instead. Attachments in sent bubbles are display-only in
v1.

### Error and edge behavior

- Unsupported kind, a file over 20 MiB, a selection that would push the
  prompt's staged total over 20 MiB, an unreadable provider stream, or an
  empty file: refused with a readable toast; no partial chip is added.
- Picker cancelled: no state change.
- Model switch while chips are pending: when the new model resolves,
  unsupported chips are removed with a toast; text chips survive.
- Session switch/new/delete while chips are pending: pending chips and
  their staged copies are cleared, matching the composer reset.
- Catalog missing, stale, or model unknown: only text files can be
  attached; images and PDFs are not offered. If the catalog was stale
  and an unsupported image still reaches OpenCode, OpenCode substitutes
  its short note instead of failing the prompt.
- A prompt error or cancel after send leaves the local user echo and its
  attachments in the timeline, same as text today.

## Test plan

Pure JUnit4 tests where no Android API is needed, Robolectric where
files, `ContentResolver`, or views are involved:

- `AttachmentTypes` classification: PNG/JPEG/GIF/WebP magic, PDF magic,
  UTF-8 text and SVG, NUL-byte rejection, AVIF/BMP rejection.
- `AttachmentStore`: 20 MiB per-file boundary, 20 MiB total-budget
  boundary and rejection of files beyond the remaining budget, cleanup
  on failure and on remove, sanitized display names, kind-permission
  check.
- `ModelCatalog`: image-only, PDF-only, multimodal, text-only, missing
  `modalities`, model ids with slashes, missing/malformed cache, cache
  invalidation on mtime/length change, text-only fallback.
- `AcpClient.prompt`: text plus `resource_link` blocks, attachment-only
  prompt, omitted empty text block, link URI/name/mimeType/size fields.
- `TimelineReducer`: local echo with attachments, replay reconciliation
  keeps attachments, attachment-only echo match, replay `resource_link`
  chips, session isolation unchanged.
- `HomeActivity` Robolectric: attach button disabled without session or
  while in flight, picker MIME list narrows by capability (text-only vs
  image vs PDF), tray add/remove, model switch removes unsupported
  chips, send clears tray, user bubble renders chips/thumbnails.
- Backend/service tests: overloads delegate correctly, staged copies are
  swept on session delete, existing text-only send behavior unchanged.

Verification runs through the app repo's CI, as for the previous work.
