# Back-swipe close confirmation — design

Date: 2026-12-17 · Scope: HomeActivity back gesture (small change, `app/` repo)

## Why

Pressing back on the home screen currently finishes `HomeActivity`
immediately (no override; the system default runs). Closing should be
deliberate: a first back gives a hint, a second opens a Cancel/Close
popup. Always — regardless of whether a turn is in flight or a session
is active. A confirmed Close only finishes the activity; the backend
service and running sessions keep going in the background as today.

## What the user sees

```
(swipe back once)
   Toast:  Swipe back again to close

(swipe back again within 2 s)
   ┌─────────────────────────────┐
   │ Close Samura?               │
   │ Sessions keep running in    │
   │ the background.             │
   │          [Cancel]  [Close]  │
   └─────────────────────────────┘
```

- Second back inside the 2 s window opens the dialog. If the window
  lapses, the latch resets and the next back shows the hint again.
- Cancel (or dismissing the dialog) resets the latch; the next back
  shows the hint again.
- Close calls `finish()`.
- Open sheets/dialogs and the IME consume back themselves; that back
  does not count toward the close sequence.

## Approaches considered

1. **Pure latch helper + `onBackPressed()` override (chosen).** A tiny
   `home/CloseConfirm` class owns the 2 s window and latch so the
   behavior is unit-tested without an Activity; `HomeActivity` only
   shows the toast/dialog and calls `finish()`. Small, matches the
   existing pure-helper pattern (`ProjectRowSwipe`, `BottomStick`).
2. **Framework double-back toast only (no dialog).** Standard Android
   toast-then-exit, but the user explicitly asked for a Cancel/Close
   popup on the second back. Rejected.
3. **Custom bottom sheet for the confirmation.** Overkill for a simple
   two-button confirmation; a standard `AlertDialog` is the popup
   requested. Rejected.

## Design

- New `home/CloseConfirm.java`:
  - `static final long WINDOW_MS = 2000` (hang time; constant is in the helper for tests);
  - `boolean onBack(long nowMs)` — true means "open the dialog":
    if the latch is unset or `nowMs - latchAt > WINDOW_MS`, set the
    latch to `nowMs` and return false (hint); otherwise clear the latch
    and return true (confirm);
  - `void reset()` — clear the latch (Cancel/dismiss).
- `HomeActivity`:
  - field `CloseConfirm mCloseConfirm = new CloseConfirm()`;
  - `onBackPressed()`: on false → `showToast("Swipe back again to close")`;
    on true → `AlertDialog.Builder(this)` with title `Close Samura?`,
    message `Sessions keep running in the background.`, negative
    `Cancel`, positive `Close`; `Close` calls `finish()`; the dialog's
    dismiss listener calls `mCloseConfirm.reset()`.
- Existing sheets are `BottomSheetDialog`s and config pickers are
  `Dialog`s, so they receive back before the activity; no extra sheet
  interception is needed.

## Tests

- `CloseConfirmTest`: first back → hint; second inside window → dialog
  (and latch cleared); outside window → hint again; boundary at
  `WINDOW_MS`; reset → hint; repeated cycles.
- Compile/CI on the app repo; on-device back-gesture check deferred to
  the APK round.
