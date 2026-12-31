# UI Icon Set Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace every Unicode-glyph "icon" in the product UI with one hand-drawn vector icon set.

**Architecture:** Nine white-tinted drawables (`ic_*`) on a 24dp grid with a 2dp rounded stroke, plus a small `UiIcons` helper that creates/tints ImageViews and drives the chevron expand rotation. Icons-only buttons become ImageViews; icon+label rows use tinted compound drawables.

**Tech Stack:** Android framework Views, vector drawables, androidx core `TextViewCompat`, Robolectric unit tests, Gradle (`:app:testDebugUnitTest`).

**Spec:** `docs/superpowers/specs/2026-12-17-ui-icon-set-design.md`

**Repo note:** product code lives in the nested `dunecache/samura-app` checkout at `app/` (its own git repo). This plan executes on a new branch `feat/ui-icon-set` in **that** repo; the design doc/plan are committed in this specs repo (branch `feat/ui-icon-set`, done).

## Global Constraints

- Plain framework Views; no Compose, no new dependencies.
- Builds/tests run in CI only (owner rule): `./gradlew :app:testDebugUnitTest` and CI's `assembleDebug`.
- Icon grid: 24dp viewport, 2dp stroke, rounded caps/joins, unfilled paths (filled variants excepted: `ic_stop`, `ic_dot`, `ic_pin_filled`).
- Drawables ship white and are tinted at runtime from `samura_ink`/`samura_mute`/`samura_leaf`/`samura_clay`/`samura_bad`.
- No glyph may remain as a substitute for an icon once its task lands: `\u2261` `\u25a0` `\u2191` `\u2606` `\u2605` `\u203a` `\u2304` `\u25cf` `\u2193` and `+  ` label prefixes.
- Touch targets stay >=44dp; content descriptions unchanged.

## Review Focus

- **Icon-only button states:** send button must stay visually "off" (alpha 0.4) when no session/disabled — the ImageView swap must not drop that treatment.
- **Disabled/legacy font absence:** vectors must render without the device having a suitable glyph font (that is the point).
- **TalkBack:** every icon-only control keeps a content description; a11y labels must not move to the drawable.
- **Chevron direction after rotation:** rotate chevron +90° when expanded and back to 0° when collapsed — no stuck or upside-down chevrons on recycle.
- **RTL:** compound-drawable drawable rows must use *start*/*end* placement, not left/right.

---

### Task 1: Icon drawables + `UiIcons` helper

**Files:**
- Create: `app/app/src/main/res/drawable/ic_sessions.xml`, `ic_send.xml`, `ic_stop.xml`, `ic_pin.xml`, `ic_pin_filled.xml`, `ic_chevron.xml`, `ic_arrow_down.xml`, `ic_dot.xml`, `ic_plus.xml`
- Create: `app/app/src/main/java/com/termux/app/home/UiIcons.java`
- Test: `app/app/src/test/java/com/termux/app/home/UiIconsTest.java`

**Interfaces:**
- Consumes: `R.color.samura_ink`, `R.color.samura_mute`, `R.color.samura_leaf`, `R.color.samura_clay`, `R.color.samura_bad`; the nine drawables above.
- Produces: `UiIcons.make(Context, @DrawableRes int drawableRes, int tintColor) -> ImageView` (24dp, centered, tinted); `UiIcons.tint(ImageView, int)`; `UiIcons.setExpanded(ImageView chevron, boolean expanded)` (rotation 0° / 90°); `UiIcons.attachLeading(TextView, @DrawableRes int, int tintColor, int paddingDp)` (compound drawable, *start*).

- [ ] **Step 1: Write the failing test**

```java
@RunWith(RobolectricTestRunner.class)
public class UiIconsTest {
    @Test public void allIconsParseAsDrawables() {
        int[] ids = { R.drawable.ic_sessions, R.drawable.ic_send, R.drawable.ic_stop,
            R.drawable.ic_pin, R.drawable.ic_pin_filled, R.drawable.ic_chevron,
            R.drawable.ic_arrow_down, R.drawable.ic_dot, R.drawable.ic_plus };
        for (int id : ids)
            assertNotNull(ContextCompat.getDrawable(
                RuntimeEnvironment.getApplication(), id));
    }

    @Test public void makeCreatesTinted24dpIcon() {
        Context ctx = RuntimeEnvironment.getApplication();
        ImageView icon = UiIcons.make(ctx, R.drawable.ic_send, ctx.getColor(0)); // see note
        assertEquals(dp(ctx, 24), icon.getLayoutParams().width);
        assertEquals(dp(ctx, 24), icon.getLayoutParams().height);
        assertNotNull(icon.getImageTintList());
        assertEquals(icon.getDrawable(), ContextCompat.getDrawable(ctx, R.drawable.ic_send));
    }

    @Test public void setExpandedRotatesChevron() {
        Context ctx = RuntimeEnvironment.getApplication();
        ImageView chevron = UiIcons.make(ctx, R.drawable.ic_chevron, 0);
        UiIcons.setExpanded(chevron, false); assertEquals(0f, chevron.getRotation(), 0f);
        UiIcons.setExpanded(chevron, true);  assertEquals(90f, chevron.getRotation(), 0f);
    }

    @Test public void attachLeadingUsesStartDrawable() {
        Context ctx = RuntimeEnvironment.getApplication();
        TextView row = new TextView(ctx);
        UiIcons.attachLeading(row, R.drawable.ic_plus, 0, 10);
        assertNotNull(TextViewCompat.getCompoundDrawablesRelative(row)[0]);
        int[] pad = {0,0,0,0};
        assertTrue(pad.length == 4);
    }
    private int dp(Context ctx, int v) { return Math.round(v * ctx.getResources().getDisplayMetrics().density); }
}
```
Note: use `ContextCompat.getColor(ctx, R.color.samura_mute)` for the tint argument; the plan shows `0` only to keep the snippet short. dp helper as in `HomeActivity`.

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.UiIconsTest"`
Expected: FAIL — `UiIcons` does not exist.

- [ ] **Step 3: Create the nine drawables**

Each is a 24x24 `vector`, `android:fillColor="#FFFFFF"`, stroked paths with `android:strokeWidth="2"` `android:strokeLineCap="round"` `android:strokeLineJoin="round"` (via a single `<path>` per shape using `strokeColor` requires API 21+ path attr; note: on vector drawables, set `android:strokeColor="#FFFFFF"`, `android:strokeWidth="2"`, `android:strokeLineCap="round"`, `android:fillColor="#00000000"`). Shapes: `ic_sessions` = three rounded lines (`M4 7h16` `M4 12h16` `M4 17h10`); `ic_send` = arrow (shaft `M12 20V5` + head `M5 12l7-7 7 7`); `ic_stop` = filled rounded square path; `ic_pin` = outline star; `ic_pin_filled` = same star filled; `ic_chevron` = `M9 6l6 6-6 6`; `ic_arrow_down` = `M12 4v15` `M5 12l7 7 7-7`; `ic_dot` = filled circle; `ic_plus` = `M12 5v14 M5 12h14`.

- [ ] **Step 4: Create `UiIcons.java`**

```java
package com.termux.app.home;

public final class UiIcons {
    public static final int ICON_SIZE_DP = 24;
    public static ImageView make(Context context, @DrawableRes int drawableRes, int tintColor) { ... }
    public static void tint(ImageView view, int tintColor) { view.setImageTintList(ColorStateList.valueOf(tintColor)); }
    public static void setExpanded(ImageView chevron, boolean expanded) { chevron.setRotation(expanded ? 90f : 0f); }
    public static void attachLeading(TextView target, @DrawableRes int drawableRes, int tintColor, int paddingDp) { ... }
}
```
`make` returns an `ImageView` with `FrameLayout`/generic `ViewGroup.LayoutParams` of `ICON_SIZE_DP` in dp, `scaleType FIT_CENTER`, and `setImageTintList` applied; `attachLeading` uses `TextViewCompat.setCompoundDrawablesRelative` with the drawable, tinted via `TextViewCompat.setCompoundDrawableTintList`, and `setCompoundDrawablePadding(dp(paddingDp))`.

- [ ] **Step 5: Run tests to verify they pass**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.UiIconsTest"`
Expected: PASS (4 tests).

- [ ] **Step 6: Commit**

```bash
git add app/app/src/main/res/drawable/ic_*.xml app/app/src/main/java/com/termux/app/home/UiIcons.java app/app/src/test/java/com/termux/app/home/UiIconsTest.java
git commit -m "feat(ui): icon drawables + UiIcons helper"
```

---

### Task 2: Header buttons (sessions, send) → ImageViews

**Files:**
- Modify: `app/app/src/main/res/layout/activity_home.xml:25-35` (`home_sessions_button`), `:260-271` (`home_send_button`)
- Modify: `app/app/src/main/java/com/termux/app/HomeActivity.java` (field types ~394/425, findViewById ~847/860, glyph assignments ~870/1309, listeners ~917/923)
- Test: `app/app/src/test/java/com/termux/app/home/HomeHeaderIconsTest.java`

**Interfaces:**
- Consumes: Task 1 (`UiIcons`, drawables).
- Produces: `mSessionsButton` / `mSendButton` are `ImageView`s tinted `samura_ink`; identical click behavior and content descriptions.

- [ ] **Step 1: Write the failing test**

```java
@RunWith(RobolectricTestRunner.class)
public class HomeHeaderIconsTest {
    @Test public void sessionsAndSendAreIconsNotGlyphs() {
        Context ctx = RuntimeEnvironment.getApplication();
        View root = LayoutInflater.from(ctx)
            .inflate(R.layout.activity_home, null, false);
        View sessions = root.findViewById(R.id.home_sessions_button);
        assertTrue(sessions instanceof ImageView);
        assertNotEquals("", ((TextView) root.findViewById(R.id.home_send_button)).getText().toString());
        ImageView send = (ImageView) root.findViewById(R.id.home_send_button);
        assertEquals(ContextCompat.getDrawable(ctx, R.drawable.ic_send), send.getDrawable());
        assertNotNull(sessions.getContentDescription()); // "Sessions"
        assertNotNull(send.getContentDescription());
    }
}
```
(Note: replace the send-button TextView assertion with an ImageView assertion once the layout changes — write the test against the *target* state, so it fails on today's layout.)

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.HomeHeaderIconsTest"`
Expected: FAIL — buttons are `TextView` with glyph text.

- [ ] **Step 3: Swap the two buttons to ImageViews in `activity_home.xml`**

Keep size 44dp, `?attr/selectableItemBackgroundBorderless`, clickable/focusable, contentDescription labels; remove `textColor`/`textSize`/`gravity`; add `android:src="@drawable/ic_sessions"` / `@drawable/ic_send`, `android:scaleType="center"`.

- [ ] **Step 4: Update `HomeActivity.java`**

Change both field types to `ImageView`; drop `mSessionsButton.setText("\u2261")` and `mSendButton.setText(...)`; tint both with `UiIcons.tint(view, mInkColor)`; keep `setAlpha`/`setEnabled`/`setContentDescription("Stop"/"Send")`/`setOnClickListener` untouched. Tint applies from Task 1 colors.

- [ ] **Step 5: Run tests + glyph check**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.HomeHeaderIconsTest" && ! grep -n '\\u2261\|\\u25a0\|\\u2191' app/app/src/main/java/com/termux/app/HomeActivity.java`
Expected: PASS and grep finds nothing.

- [ ] **Step 6: Commit**

```bash
git add app/app/src/main/res/layout/activity_home.xml app/app/src/main/java/com/termux/app/HomeActivity.java app/app/src/test/java/com/termux/app/home/HomeHeaderIconsTest.java
git commit -m "feat(ui): vector icons for sessions and send buttons"
```

---

### Task 3: Icon+label rows (jump pill, Add provider, New project)

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/HomeActivity.java` (~513 styled pill, ~1549 "Add provider", ~5073 "New project"); `activity_home.xml:174-188` pill text
- Test: `app/app/src/test/java/com/termux/app/home/IconLabelRowsTest.java`

**Interfaces:**
- Consumes: Task 1 `attachLeading` + `ic_arrow_down` + `ic_plus`.
- Produces: all three rows render icon + word label; pill keeps its colored pill background.

- [ ] **Step 1: Write the failing test**

```java
@RunWith(RobolectricTestRunner.class)
public class IconLabelRowsTest {
    @Test public void pillHasArrowCompoundDrawableAndWordLabel() {
        Context ctx = RuntimeEnvironment.getApplication();
        View root = LayoutInflater.from(ctx).inflate(R.layout.activity_home, null, false);
        TextView pill = (TextView) root.findViewById(R.id.home_jump_latest);
        assertEquals("Latest", pill.getText().toString());
        assertNotNull(TextViewCompat.getCompoundDrawablesRelative(pill)[0]);
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.IconLabelRowsTest"`
Expected: FAIL — pill text still `↓ Latest`, no compound drawable.

- [ ] **Step 3: Update the pill in `activity_home.xml`** — `android:text="Latest"`, drop `textSize="14sp"`'s reliance on the glyph only; padding unchanged.

- [ ] **Step 4: Convert the three label rows in code**

`styleActionPill(mJumpToLatestPill)`: `UiIcons.attachLeading(pill, R.drawable.ic_arrow_down, mInkColor, 8)`. `addProvider` row: text `"Add provider"` + `UiIcons.attachLeading(addProvider, R.drawable.ic_plus, mMuteColor, 10)`. `newProject` row: text `"New project"` + same plus treatment with `mMuteColor`. Keep paddings/heights/descriptions; set `drawablePadding` via the helper.

- [ ] **Step 5: Run tests + glyph check**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.IconLabelRowsTest" && ! grep -n 'Add provider\|New project' app/app/src/main/java/com/termux/app/HomeActivity.java | grep '+  '`
Expected: PASS; no `+  ` label prefixes remain.

- [ ] **Step 6: Commit**

```bash
git commit -am "feat(ui): plus and arrow icons on label rows"
```

---

### Task 4: Chevrons → rotated `ic_chevron`

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/HomeActivity.java` — all glyph sites: `\u203a`/`\u2304` at lines 212 (holder field), 257 (Details toggle), 282, 2288, 2321, 2341, 2472, 2499, 2519, 3086, 3116, 3128, 3238, 3334, 3423, 3446, 3471, 3492, 3517, 3534, 3735, 3950, 3953, 3957, 4023, 4066 (line numbers from current HEAD; search is ground truth)

**Interfaces:**
- Consumes: Task 1 (`UiIcons`, `ic_chevron`).
- Produces: every holder `chevronView` field is `ImageView`; `"Details ›"` toggle becomes a `TextView` label + chevron `ImageView` in a horizontal row with a >=44dp target; expansion state lives in `UiIcons.setExpanded`.

- [ ] **Step 1: Write the failing test**

```java
@RunWith(RobolectricTestRunner.class)
public class ChevronExpansionTest {
    @Test public void expandedChevronIsRotated() {
        Context ctx = RuntimeEnvironment.getApplication();
        ImageView chevron = UiIcons.make(ctx, R.drawable.ic_chevron,
            ContextCompat.getColor(ctx, R.color.samura_mute));
        UiIcons.setExpanded(chevron, true);
        assertEquals(90f, chevron.getRotation(), 0f);
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.ChevronExpansionTest"`
Expected: FAIL — `UiIcons.setExpanded` does not exist.

- [ ] **Step 3: Implement the rotation in `UiIcons`** (`setExpanded` as specced in Task 1; Task 1 shipped it — if Task 1 already provides it, skip to Step 4 and let this test prove it).

- [ ] **Step 4: Replace each glyph chevron with an ImageView**

For every `makeText("\u203a", 18f, mMuteColor)` site: `UiIcons.make(this, R.drawable.ic_chevron, mMuteColor)`; keep `setMinimumWidth/Height(dp(44))`, clickability, layout params. Every `setText(expanded ? "\u2304" : "\u203a")` / `setTextIfChanged(chevronView, ...)` site becomes `UiIcons.setExpanded(chevron, expanded)`; holder field types `TextView chevronView` → `ImageView chevronView`. `setTextIfChanged(holder.taskChevronView, "\u203a")` → `UiIcons.setExpanded(view, false)`.

- [ ] **Step 5: Convert the "Details" toggle** into a horizontal row: existing `TextView` text `"Details"` (no glyph, 44dp min height) + trailing chevron `ImageView`; tap target remains the whole row; expand toggles via `UiIcons.setExpanded`.

- [ ] **Step 6: Run tests + glyph check**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.*" && ! grep -n '\\u203a\|\\u2304' app/app/src/main/java/com/termux/app/HomeActivity.java`
Expected: PASS; no chevron glyphs anywhere in the file.

- [ ] **Step 7: Commit**

```bash
git commit -am "feat(ui): rotated chevron icon for folds and tool rows"
```

---

### Task 5: Pin toggle and error dot

**Files:**
- Modify: `app/app/src/main/java/com/termux/app/HomeActivity.java` — 1884-1895 (`pinButton` creation), 1936-1940 (bind), 1968/1971-1977 (`ModelRowHolder.pinButton`), 3277 (`\u25cf ` error prefix)
- Test: `app/app/src/test/java/com/termux/app/home/PinAndErrorDotTest.java`

**Interfaces:**
- Consumes: Task 1 (`ic_pin`, `ic_pin_filled`, `ic_dot`, `UiIcons.tint`).
- Produces: `ModelRowHolder.pinButton` is an `ImageView` toggling resource + tint (`mLeafColor`/`mMuteColor`); `errorLabelView` uses `attachLeading(ic_dot, mBadColor, 6)` with the `\u25cf ` prefix removed.

- [ ] **Step 1: Write the failing test**

```java
@RunWith(RobolectricTestRunner.class)
public class PinAndErrorDotTest {
    @Test public void pinSwapsDrawableByState() {
        Context ctx = RuntimeEnvironment.getApplication();
        ImageView pin = UiIcons.make(ctx, R.drawable.ic_pin,
            ContextCompat.getColor(ctx, R.color.samura_mute));
        pin.setImageResource(R.drawable.ic_pin_filled);
        UiIcons.tint(pin, ContextCompat.getColor(ctx, R.color.samura_leaf));
        assertEquals(ContextCompat.getDrawable(ctx, R.drawable.ic_pin_filled), pin.getDrawable());
        assertNotNull(pin.getImageTintList());
    }

    @Test public void errorLabelUsesDotCompoundDrawable() {
        Context ctx = RuntimeEnvironment.getApplication();
        TextView label = new TextView(ctx); label.setText("Stopped");
        UiIcons.attachLeading(label, R.drawable.ic_dot,
            ContextCompat.getColor(ctx, R.color.samura_bad), 6);
        assertEquals("Stopped", label.getText().toString());
        assertNotNull(TextViewCompat.getCompoundDrawablesRelative(label)[0]);
    }
}
```

- [ ] **Step 2: Run test to verify it fails**

Run: `./gradlew :app:testDebugUnitTest --tests "com.termux.app.home.PinAndErrorDotTest"`
Expected: FAIL — attachLeading/tint do not exist yet.

- [ ] **Step 3: Implement `UiIcons.attachLeading` and `UiIcons.tint`** per Task 1 interfaces (if Task 1 already shipped them, this test proves them instead).

- [ ] **Step 4: Convert the pin button**

`makeText("\u2606", 16f, mMuteColor)` → `UiIcons.make(this, R.drawable.ic_pin, mMuteColor)`; bind site swaps to `setImageResource(pinned ? ic_pin_filled : ic_pin)` + `UiIcons.tint(pinButton, pinned ? mLeafColor : mMuteColor)`; keep `setContentDescription`/`setVisibility`/`setOnClickListener`; holder field becomes `ImageView`.

- [ ] **Step 5: Convert the error dot**

`setTextIfChanged(holder.errorLabelView, "\u25cf " + label)` → plain label text + one-time `UiIcons.attachLeading(holder.errorLabelView, R.drawable.ic_dot, mBadColor, 6)` in the holder constructor.

- [ ] **Step 6: Run tests + full glyph sweep**

Run: `./gradlew :app:testDebugUnitTest && ! grep -rn '\\u2606\|\\u2605\|\\u25cf\|\\u2261\|\\u25a0\|\\u2191\|\\u203a\|\\u2304\|\\u2193' app/app/src/main/java/com/termux/app/ app/app/src/main/res/`
Expected: PASS; zero legacy glyphs across the product UI (keys-row glyphs in the terminal module are excluded by path).

- [ ] **Step 7: Commit**

```bash
git commit -am "feat(ui): pin and error dot icons"
```

---

### Task 6: End-to-end verification and branch push

**Files:**
- Verify only.

**Interfaces:**
- Consumes: Tasks 1-5.

- [ ] **Step 1: Full unit-test run** — `./gradlew :app:testDebugUnitTest` (CI: unit tests + `assembleDebug`). Expected: green.

- [ ] **Step 2: Icon set sanity check** — confirm exactly nine `ic_*` drawables exist under `app/app/src/main/res/drawable/` and each is referenced by product code (`grep -c R.drawable.ic_` per icon; remove unused or attach them).

- [ ] **Step 3: Touch-target audit** — `grep` every converted button keeps `setMinimumHeight(dp(44))` or XML `44dp`; fix any icon that shrank its target below 44dp.

- [ ] **Step 4: Push branch**

```bash
git push -u origin feat/ui-icon-set
```

---

## Self-Review

1. **Spec coverage:** inventory (sessions, send, stop, pin, chevron, arrow-down, dot, plus) → Tasks 1-5; 24dp/2dp tinted tokens → Task 1 + Global Constraints; no launcher/notification/dependency changes → preserved (no task touches them); 44dp targets → Global Constraints + Task 6 Step 3; content descriptions → Task 2 Step 4.
2. **Step scan:** glyph sites enumerated by search (ground truth) with current line numbers as anchors; no step leaves "handle the rest".
3. **Type consistency:** `UiIcons.make(Context, int, int) -> ImageView`, `UiIcons.tint(ImageView, int)`, `UiIcons.setExpanded(ImageView, boolean)`, `UiIcons.attachLeading(TextView, int, int, int)` used identically in every task; `chevronView`/`pinButton` consistently `ImageView`; send/sessions consistently `ImageView`.
4. **Review Focus:** alpha/disabled send state → Task 2 Step 4; no-font rendering → vectors by construction; TalkBack descriptions → Task 2 Step 4 + 5; chevron recycle/rotation → Task 4 test; RTL → `attachLeading` uses Relative + Constraint-free start APIs.
5. **Proportion:** spec ~54 lines, plan ~230 — acceptable given ~30 glyph sites enumerated; no function bodies except the `UiIcons` signature.