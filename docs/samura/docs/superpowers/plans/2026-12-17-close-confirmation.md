# Back-swipe close confirmation — implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** On `HomeActivity`, the first back gesture shows a hint and a second back within 2 s opens a Cancel/Close dialog; Close finishes the activity.

**Architecture:** A pure `home/CloseConfirm` helper owns the two-step latch and 2 s window; `HomeActivity.onBackPressed()` shows the existing in-app toast or an `AlertDialog`, and never touches the backend service.

**Tech Stack:** Java 8, plain framework Views, AndroidX AppCompat, JUnit4 + Robolectric (existing `home` test pattern), CI-only builds.

**Spec:** `docs/superpowers/specs/2026-12-17-close-confirmation-design.md`

## Global Constraints

- Work in nested repo `app/` on branch `feature/back-close-confirmation` (created from `master`); commits tagged `(close-confirmation)`.
- Java 8 source level (no `var`, no switch expressions); no new dependencies.
- Normalize builds are CI-only (`dunecache/samura-app` workflow) — do not attempt local Gradle builds; push the branch and watch the CI run.
- Exact copy: hint toast `Swipe back again to close`; dialog title `Close Samura?`; message `Sessions keep running in the background.`; buttons `Cancel` / `Close`.
- Window is `2000` ms; a back at exactly `latchAt + 2000` still counts as inside.
- Confirmed Close only calls `finish()`; the backend service and sessions keep running.
- Sheets (`BottomSheetDialog`), pickers (`Dialog`) and the IME consume back themselves; no extra interception in `HomeActivity`.

## Review Focus

- Second back after a Cancel/dismissed dialog must show the hint again (latch reset on every dialog dismissal).
- A back after the 2 s window lapses must show the hint again, not the dialog.
- Boundary elapsed == 2000 ms opens the dialog; 2001 ms resets to the hint.
- Backs while a `BottomSheetDialog` or picker `Dialog` is open must dismiss that dialog without advancing the close latch (system handles it because the dialog window receives back).
- Back after `Close`/`finish()` must not double-finish or crash (button click ends the activity; dismiss listener reset is harmless after finish).

---

### Task 1: Pure `CloseConfirm` latch helper

**Files:**
- Create: `app/app/src/main/java/com/termux/app/home/CloseConfirm.java`
- Test: `app/app/src/test/java/com/termux/app/home/CloseConfirmTest.java`

**Interfaces:**
- Consumes: nothing.
- Produces: `public final class CloseConfirm` with `public static final long WINDOW_MS = 2000L`, `public boolean onBack(long nowMs)` (false = show hint, true = open confirm dialog), `public void reset()`.

- [ ] **Step 1: Write the failing test**

```java
package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

@RunWith(RobolectricTestRunner.class)
public class CloseConfirmTest {

    @Test public void firstBackShowsHint() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
    }

    @Test public void secondBackInsideWindowOpensDialogAndClearsLatch() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        assertTrue(c.onBack(1500L));
        assertFalse(c.onBack(1600L));
        assertTrue(c.onBack(2000L));
    }

    @Test public void exactlyAtWindowBoundaryStillOpensDialog() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        assertTrue(c.onBack(1000L + CloseConfirm.WINDOW_MS));
    }

    @Test public void expiredWindowShowsHintAgain() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        assertFalse(c.onBack(1000L + CloseConfirm.WINDOW_MS + 1L));
        assertTrue(c.onBack(1000L + CloseConfirm.WINDOW_MS + 2L));
    }

    @Test public void resetReturnsToHint() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(1000L));
        c.reset();
        assertFalse(c.onBack(1100L));
    }

    @Test public void freshFirstBackWithoutResetAfterDialogShowsHint() {
        CloseConfirm c = new CloseConfirm();
        assertFalse(c.onBack(0L));
        assertTrue(c.onBack(100L));
        c.reset();
        assertFalse(c.onBack(200L));
        assertTrue(c.onBack(300L));
    }
}
```

- [ ] **Step 2: Commit the failing test and push for CI**

```bash
git -C app add app/src/test/java/com/termux/app/home/CloseConfirmTest.java
git -C app commit -m "test: CloseConfirm two-step latch (close-confirmation)"
git -C app push -u origin feature/back-close-confirmation
gh run watch --repo dunecache/samura-app
```

Expected: CI compiles and `CloseConfirmTest` fails (class missing), confirming the test is wired.

- [ ] **Step 3: Implement `CloseConfirm`**

```java
package com.termux.app.home;

/**
 * Two-step back-close latch: the first back arms the hint for
 * {@link #WINDOW_MS}; a second back inside the window asks for the
 * Cancel/Close dialog.
 */
public final class CloseConfirm {

    /** Maximum gap between the hint back and the confirming back. */
    public static final long WINDOW_MS = 2000L;

    private long mLatchAt = Long.MIN_VALUE;

    /** Returns false for the hint back, true when the dialog should open. */
    public boolean onBack(long nowMs) {
        boolean armed = mLatchAt != Long.MIN_VALUE
                && nowMs - mLatchAt <= WINDOW_MS;
        if (armed) {
            mLatchAt = Long.MIN_VALUE;
            return true;
        }
        mLatchAt = nowMs;
        return false;
    }

    /** Clears the latch, e.g. after Cancel or dismissing the dialog. */
    public void reset() {
        mLatchAt = Long.MIN_VALUE;
    }
}
```

- [ ] **Step 4: Commit and verify green CI**

```bash
git -C app add app/src/main/java/com/termux/app/home/CloseConfirm.java
git -C app commit -m "feat: CloseConfirm back-close latch (close-confirmation)"
git -C app push
gh run watch --repo dunecache/samura-app
```

Expected: CI green; all `CloseConfirmTest` cases pass.

---

### Task 2: Wire `HomeActivity.onBackPressed()`

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/HomeActivity.java`

**Interfaces:**
- Consumes: `com.termux.app.home.CloseConfirm` (`WINDOW_MS`, `onBack(long)`, `reset()`) from Task 1; existing `HomeActivity.showToast(String)`.
- Produces: `HomeActivity.onBackPressed()` behavior (hint toast / confirm dialog / `finish()`).

- [ ] **Step 1: Add imports and field**

In `HomeActivity.java` add:
- `import android.app.AlertDialog;`
- `import android.os.SystemClock;`
- `import com.termux.app.home.CloseConfirm;`

Near the other `m*` state fields (around `mPendingDeleteSessionId` / `mStopped`), add:

```java
    private final CloseConfirm mCloseConfirm = new CloseConfirm();
```

- [ ] **Step 2: Override `onBackPressed()`**

Add to `HomeActivity`:

```java
    @Override
    public void onBackPressed() {
        if (!mCloseConfirm.onBack(SystemClock.uptimeMillis())) {
            showToast("Swipe back again to close");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Close Samura?")
                .setMessage("Sessions keep running in the background.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Close", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface dialog, int which) {
                        finish();
                    }
                })
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override public void onDismiss(DialogInterface dialog) {
                        mCloseConfirm.reset();
                    }
                })
                .show();
    }
```

- [ ] **Step 3: Commit and verify green CI**

```bash
git -C app add app/src/main/java/com/termux/app/HomeActivity.java
git -C app commit -m "feat: back-swipe hint and close confirmation dialog (close-confirmation)"
git -C app push
gh run watch --repo dunecache/samura-app
```

Expected: CI green (compile + all unit tests). On-device back-gesture check is deferred to the APK round.
