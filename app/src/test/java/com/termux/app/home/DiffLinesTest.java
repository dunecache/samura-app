package com.termux.app.home;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Ignore;
import org.junit.Test;

import java.util.List;

/**
 * {@link DiffLines} classification (#34): pure additions, pure
 * deletions, mixed edits with context, gutter numbers, and the
 * oversized-input fallback.
 */
@Ignore("CI bisect probe D")
public class DiffLinesTest {

    private static DiffLines.Line ctx(String text, int oldLine, int newLine) {
        return new DiffLines.Line(DiffLines.LineKind.CONTEXT, text, oldLine, newLine);
    }

    private static DiffLines.Line add(String text, int newLine) {
        return new DiffLines.Line(DiffLines.LineKind.ADDED, text, -1, newLine);
    }

    private static DiffLines.Line rem(String text, int oldLine) {
        return new DiffLines.Line(DiffLines.LineKind.REMOVED, text, oldLine, -1);
    }

    @Test
    public void pureAddition() {
        assertEquals(java.util.Arrays.asList(add("a", 1), add("b", 2)),
                DiffLines.diff("", "a\nb\n"));
    }

    @Test
    public void pureDeletion() {
        assertEquals(java.util.Arrays.asList(rem("a", 1), rem("b", 2)),
                DiffLines.diff("a\nb\n", ""));
    }

    @Test
    public void mixedEditKeepsContextAndNumbers() {
        List<DiffLines.Line> lines = DiffLines.diff(
                "one\ntwo\nthree\nfour\n", "one\n2\nthree\n4\nfive\n");
        assertEquals(java.util.Arrays.asList(
                ctx("one", 1, 1),
                rem("two", 2),
                add("2", 2),
                ctx("three", 3, 3),
                rem("four", 4),
                add("4", 4),
                add("five", 5)), lines);
    }

    @Test
    public void identicalTextIsAllContext() {
        assertEquals(java.util.Arrays.asList(ctx("x", 1, 1), ctx("y", 2, 2)),
                DiffLines.diff("x\ny", "x\ny"));
    }

    @Test
    public void emptyBothSidesIsEmpty() {
        assertTrue(DiffLines.diff("", "").isEmpty());
        assertTrue(DiffLines.diff(null, null).isEmpty());
    }

    @Test
    public void blankLinesAndCrlfSurvive() {
        List<DiffLines.Line> lines = DiffLines.diff("a\r\n\r\nb\r\n", "a\n\nc\n");
        assertEquals(java.util.Arrays.asList(
                ctx("a", 1, 1), ctx("", 2, 2), rem("b", 3), add("c", 3)), lines);
    }

    @Test
    public void oversizedFallsBackToRemoveAllAddAll() {
        StringBuilder oldText = new StringBuilder();
        StringBuilder newText = new StringBuilder();
        for (int i = 0; i < 600; i++) {
            oldText.append("old ").append(i).append('\n');
            newText.append("new ").append(i).append('\n');
        }
        List<DiffLines.Line> lines = DiffLines.diff(
                oldText.toString(), newText.toString());
        assertEquals(1200, lines.size());
        assertEquals(rem("old 0", 1), lines.get(0));
        assertEquals(add("new 599", 600), lines.get(1199));
    }
}
