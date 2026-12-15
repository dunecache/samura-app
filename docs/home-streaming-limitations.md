# Home streaming limitations

- **Mid-stream process death.** If the app process dies while a prompt
  is streaming, the in-flight chunk tail is lost: it exists only in
  memory (`TimelineReducer`) and in the agent process. There is no
  silent data loss presented as success — the session survives in the
  backend, so relaunching and loading the session from the sessions
  sheet replays its completed history (folded under "Earlier"), and
  the user continues manually with **Continue** (after a stop) or a
  fresh prompt. Partial output that was stopped on purpose keeps its
  "is stopped" / hollow-dot marking until a new prompt runs.
- **Thought/tool durations** are wall-clock measurements of the live
  stream on this device. Replay history (session load) is untimed.
- **Stop** asks the backend to cancel; the UI flips to the stopped
  state immediately, and the prompt-finished callback confirms it.
  Output received between the tap and the backend confirming cancel
  may still append before the stream closes.
