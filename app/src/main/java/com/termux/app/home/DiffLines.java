package com.termux.app.home;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure line classification for rendered edit diffs (#34), extracted
 * from {@code HomeActivity} so the add/remove/context decision is
 * unit-testable without a view (same pattern as {@link ConfigChips}).
 *
 * <p>The agent reports edits as old/new text blocks, not unified-diff
 * hunks, so this computes a small LCS line diff: unchanged lines stay
 * context, dropped lines are removals, new lines are additions, each
 * carrying its 1-based line number on the side it belongs to (the
 * gutter the UI renders). Inputs too large for the DP table fall back
 * to all-removals-then-all-additions — still intelligible, never jank;
 * the UI additionally caps how many rows it renders.
 */
public final class DiffLines {

    public enum LineKind { CONTEXT, ADDED, REMOVED }

    /** One classified diff line. {@code oldLine}/{@code newLine} are
     *  1-based numbers on their respective sides, or -1 when the line
     *  does not exist on that side. */
    public static final class Line {
        public final LineKind kind;
        public final String text;
        public final int oldLine;
        public final int newLine;

        public Line(LineKind kind, String text, int oldLine, int newLine) {
            this.kind = kind == null ? LineKind.CONTEXT : kind;
            this.text = text == null ? "" : text;
            this.oldLine = oldLine;
            this.newLine = newLine;
        }

        @Override public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Line)) return false;
            Line other = (Line) o;
            return kind == other.kind && text.equals(other.text)
                    && oldLine == other.oldLine && newLine == other.newLine;
        }

        @Override public int hashCode() {
            int h = kind.hashCode();
            h = 31 * h + text.hashCode();
            h = 31 * h + oldLine;
            h = 31 * h + newLine;
            return h;
        }

        @Override public String toString() {
            return "Line{" + kind + "," + oldLine + "->" + newLine
                    + ",\"" + text + "\"}";
        }
    }

    /** DP-table guard: (oldLines+1) x (newLines+1) cells at most. */
    static final int MAX_LCS_CELLS = 262144;

    private DiffLines() {
    }

    /** Classifies {@code oldText} -> {@code newText} line by line. */
    public static List<Line> diff(String oldText, String newText) {
        List<String> oldLines = splitLines(oldText);
        List<String> newLines = splitLines(newText);
        int n = oldLines.size();
        int m = newLines.size();
        List<Line> out = new ArrayList<>();
        long cells = (long) (n + 1) * (m + 1);
        if (cells > MAX_LCS_CELLS) {
            for (int i = 0; i < n; i++) {
                out.add(new Line(LineKind.REMOVED, oldLines.get(i), i + 1, -1));
            }
            for (int j = 0; j < m; j++) {
                out.add(new Line(LineKind.ADDED, newLines.get(j), -1, j + 1));
            }
            return out;
        }
        int[][] dp = new int[n + 1][m + 1];
        for (int i = n - 1; i >= 0; i--) {
            for (int j = m - 1; j >= 0; j--) {
                if (oldLines.get(i).equals(newLines.get(j))) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }
        int i = 0;
        int j = 0;
        while (i < n && j < m) {
            if (oldLines.get(i).equals(newLines.get(j))) {
                out.add(new Line(LineKind.CONTEXT, oldLines.get(i), i + 1, j + 1));
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                out.add(new Line(LineKind.REMOVED, oldLines.get(i), i + 1, -1));
                i++;
            } else {
                out.add(new Line(LineKind.ADDED, newLines.get(j), -1, j + 1));
                j++;
            }
        }
        while (i < n) {
            out.add(new Line(LineKind.REMOVED, oldLines.get(i), i + 1, -1));
            i++;
        }
        while (j < m) {
            out.add(new Line(LineKind.ADDED, newLines.get(j), -1, j + 1));
            j++;
        }
        return out;
    }

    /** Splits on {@code \n}: a trailing newline does not invent a final
     *  empty line, internal blank lines survive, and a trailing
     *  {@code \r} (CRLF input) is stripped per line. */
    static List<String> splitLines(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        String[] parts = text.split("\n", -1);
        int count = parts.length;
        if (text.endsWith("\n")) count--;
        for (int i = 0; i < count; i++) {
            String line = parts[i];
            if (line.endsWith("\r")) line = line.substring(0, line.length() - 1);
            out.add(line);
        }
        return out;
    }
}
