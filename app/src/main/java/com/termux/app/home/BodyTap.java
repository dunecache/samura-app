package com.termux.app.home;

import java.util.Set;

/**
 * Pure tap-vs-drag / long-press decision and expanded-latch toggle
 * for tapping the body of an expanded toggleable block (#30),
 * extracted from {@code HomeActivity} so the outcome rules are
 * unit-testable without a view (same pattern as {@link WriteCollapse}
 * / {@link TaskCard} / {@link BottomStick}).
 *
 * <p><b>Scope.</b> Only blocks that already have a summary-row
 * toggle can collapse from the body: successful writes
 * ({@link WriteCollapse#collapsesByDefault}) and task cards
 * ({@link TaskCard#collapsesByDefault}: pending/running/done
 * subagent or background-shell). The body tap follows exactly the
 * summary tap's guard: a failed write/task, a running write, a
 * non-write action and any non-tool item never collapse from the
 * body, because their summary row either does not exist or its
 * handler refuses the toggle — errors stay expanded and loud.
 * Agent-message markdown code fences (#28) are static blocks with
 * no collapsed state and no summary toggle, so they are out of
 * scope.
 *
 * <p><b>Tap vs drag / long-press.</b> The Activity records only
 * raw down/up coordinates and times (MotionEvent-free here) and
 * asks {@link #isTap} with the framework's touch slop and
 * long-press timeout as parameters. Android's own click dispatch
 * is the first line of defence and stays in place: a scroll/drag
 * gesture is intercepted by the timeline or an inner
 * HorizontalScrollView past touch slop and reaches the body as
 * ACTION_CANCEL, never a click; a long-press that starts text
 * selection (or a tap on a markdown link) is consumed by the
 * TextView editor / link movement method, never a click. This
 * classifier is the second, explicit line: even a click that
 * somehow survived must be short and inside slop. The recording
 * touch listener never consumes an event, so selection, links
 * and scrolling keep their stock handling untouched.
 *
 * <p><b>Same latch.</b> {@link #toggle} is the one membership
 * flip both the summary-row handlers and the body-tap handler
 * call, on {@code HomeActivity}'s expanded sets
 * ({@code mExpandedWrites} / {@code mExpandedTasks}), so a body
 * tap collapses through precisely the latch a summary tap set,
 * manual state sticks across rebinds exactly as #29/#35, and
 * expand/collapse stay symmetric. A body tap only ever
 * collapses: the body is GONE while collapsed, and
 * {@link #collapsesOnBodyTap} additionally requires the item to
 * be currently expanded.
 */
public final class BodyTap {

    /**
     * True when a down-to-up gesture is a tap: non-negative
     * duration strictly below the long-press timeout and total
     * displacement within the touch slop (boundary inclusive).
     * NaN coordinates and invalid parameters are not taps.
     */
    public static boolean isTap(float downX, float downY,
                                float upX, float upY,
                                long durationMs,
                                int touchSlopPx, long longPressMs) {
        if (durationMs < 0 || longPressMs <= 0 || touchSlopPx < 0) {
            return false;
        }
        if (durationMs >= longPressMs) return false;
        double dx = (double) upX - (double) downX;
        double dy = (double) upY - (double) downY;
        if (Double.isNaN(dx) || Double.isNaN(dy)) return false;
        double slop = touchSlopPx;
        return dx * dx + dy * dy <= slop * slop;
    }

    /**
     * Body-tap collapse decision: the item must currently be
     * expanded (its body is only tappable then) and toggleable by
     * the same rules as the summary row — a collapsed-by-default
     * successful write or pending/running/done task card. Failed
     * items, running writes, non-write actions and non-tool items
     * return false, matching the summary tap exactly.
     */
    public static boolean collapsesOnBodyTap(TimelineReducer.Item item,
                                             boolean currentlyExpanded) {
        if (item == null || !currentlyExpanded) return false;
        return WriteCollapse.collapsesByDefault(item)
            || TaskCard.collapsesByDefault(item)
            || ToolCollapse.collapsesByDefault(item);
    }

    /**
     * Flips one key in an expanded-state latch set and returns
     * the new membership (true = now expanded). Shared verbatim
     * by the summary-row handlers (#29 writes, #35 tasks) and the
     * body-tap handler (#30) so all three toggles act on the same
     * latch with the same stick-across-rebinds semantics. A null
     * set or key toggles nothing and reports collapsed.
     */
    public static boolean toggle(Set<String> expandedLatch, String key) {
        if (expandedLatch == null || key == null) return false;
        if (expandedLatch.contains(key)) {
            expandedLatch.remove(key);
            return false;
        }
        expandedLatch.add(key);
        return true;
    }

    private BodyTap() {
    }
}
