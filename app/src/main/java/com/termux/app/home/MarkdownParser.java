package com.termux.app.home;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Pure-Java markdown segmenter for agent {@code MESSAGE} text (#28),
 * extracted from {@code HomeActivity} so block/inline segmentation is
 * unit-testable without Android views (same pattern as
 * {@link ConfigChips}/{@link TokenCounts}). The parser emits data
 * only — segments carrying span flags, list numbering/task state and
 * table cells — and the Activity applies real Android spans/views.
 * No Android imports, no dependencies.
 *
 * <p>Supported blocks: fenced code (``` with optional language;
 * an unclosed fence runs to end-of-text so streaming partials render
 * as a growing code block), ATX headings, paragraphs, unordered /
 * ordered / task lists, blockquotes, horizontal rules and tables
 * (header + separator + rows). Inline: code spans (backtick runs,
 * content literal), bold, italic (including {@code ***both***}),
 * strikethrough, links {@code [text](url)} and angle autolinks.
 * Inline parsing applies inside paragraphs, headings, list items,
 * blockquotes and table cells; emphasis can nest around code and
 * links ({@code **a `b` c**}, {@code **[x](u)**}).
 *
 * <p>Tolerant by design: malformed constructs never throw. Unclosed
 * inline delimiters stay literal (an unclosed {@code **} renders as
 * text until its closing delimiter streams in, then styles), escaped
 * punctuation ({@code \*}) is literal, and unrecognised lines fall
 * back to plain paragraph text. Deliberate limits: no setext
 * headings, no indented code blocks, no nested-list structure
 * (indented items flatten to ordinary items), table cells split on
 * unescaped {@code |} (a {@code |} inside an inline code span in a
 * cell splits the cell), and link labels keep no inner styling
 * (the plain label text becomes the link text).
 */
public final class MarkdownParser {

    public enum SegmentKind {
        PARAGRAPH, HEADING, CODE_BLOCK, LIST_ITEM, BLOCKQUOTE,
        HORIZONTAL_RULE, TABLE
    }

    /**
     * One inline run with data-only styling. Emphasis flags are
     * orthogonal (a code span inside bold has both set), {@code url}
     * is non-null only for links, and a link's {@code text} is the
     * plain label text with inner markup resolved.
     */
    public static final class Span {
        public final String text;
        public final boolean bold;
        public final boolean italic;
        public final boolean strikethrough;
        public final boolean code;
        public final String url;

        public Span(String text, boolean bold, boolean italic,
                    boolean strikethrough, boolean code, String url) {
            this.text = text == null ? "" : text;
            this.bold = bold;
            this.italic = italic;
            this.strikethrough = strikethrough;
            this.code = code;
            this.url = url;
        }

        public static Span plain(String text) {
            return new Span(text, false, false, false, false, null);
        }

        public boolean isLink() {
            return url != null;
        }

        public boolean isPlain() {
            return !bold && !italic && !strikethrough && !code && url == null;
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Span)) return false;
            Span s = (Span) other;
            return bold == s.bold && italic == s.italic
                    && strikethrough == s.strikethrough && code == s.code
                    && text.equals(s.text) && Objects.equals(url, s.url);
        }

        @Override public int hashCode() {
            return Objects.hash(text, bold, italic, strikethrough, code, url);
        }

        @Override public String toString() {
            StringBuilder sb = new StringBuilder("Span{");
            sb.append('"').append(text).append('"');
            if (bold) sb.append(",bold");
            if (italic) sb.append(",italic");
            if (strikethrough) sb.append(",strike");
            if (code) sb.append(",code");
            if (url != null) sb.append(",url=").append(url);
            return sb.append('}').toString();
        }
    }

    /**
     * One block-level segment. {@code text} is the plain textual
     * content (code text for {@link SegmentKind#CODE_BLOCK}, joined
     * span text for inline kinds with list markers / quote marks /
     * heading hashes stripped, empty for rules and tables).
     * {@code spans} is populated for inline kinds only; table cells
     * live in {@code headerCells}/{@code rows} (each cell an inline
     * span list, rows padded/truncated to the header width).
     * List fields: {@code ordered}/{@code number} for ordered items,
     * {@code task}/{@code checked} for {@code - [ ]}/{@code - [x]}.
     */
    public static final class Segment {
        public final SegmentKind kind;
        public final int headingLevel;
        public final String language;
        public final String text;
        public final List<Span> spans;
        public final boolean ordered;
        public final int number;
        public final boolean task;
        public final boolean checked;
        public final List<List<Span>> headerCells;
        public final List<List<List<Span>>> rows;

        private Segment(SegmentKind kind, int headingLevel, String language,
                        String text, List<Span> spans, boolean ordered,
                        int number, boolean task, boolean checked,
                        List<List<Span>> headerCells,
                        List<List<List<Span>>> rows) {
            this.kind = kind;
            this.headingLevel = headingLevel;
            this.language = language == null ? "" : language;
            this.text = text == null ? "" : text;
            this.spans = spans == null ? new ArrayList<Span>() : spans;
            this.ordered = ordered;
            this.number = number;
            this.task = task;
            this.checked = checked;
            this.headerCells = headerCells == null
                    ? new ArrayList<List<Span>>() : headerCells;
            this.rows = rows == null
                    ? new ArrayList<List<List<Span>>>() : rows;
        }

        static Segment inline(SegmentKind kind, int headingLevel, List<Span> spans) {
            return new Segment(kind, headingLevel, "", plainOf(spans), spans,
                    false, 0, false, false, null, null);
        }

        static Segment listItem(List<Span> spans, boolean ordered, int number,
                                boolean task, boolean checked) {
            return new Segment(SegmentKind.LIST_ITEM, 0, "", plainOf(spans),
                    spans, ordered, number, task, checked, null, null);
        }

        static Segment codeBlock(String language, String text) {
            return new Segment(SegmentKind.CODE_BLOCK, 0, language, text,
                    null, false, 0, false, false, null, null);
        }

        static Segment horizontalRule() {
            return new Segment(SegmentKind.HORIZONTAL_RULE, 0, "", "",
                    null, false, 0, false, false, null, null);
        }

        static Segment table(List<List<Span>> headerCells,
                             List<List<List<Span>>> rows) {
            return new Segment(SegmentKind.TABLE, 0, "", "", null,
                    false, 0, false, false, headerCells, rows);
        }

        /** Readable plain text: for tables, header and rows as
         *  {@code " | "}-joined lines (no separator row). */
        public String plainText() {
            if (kind != SegmentKind.TABLE) return text;
            StringBuilder sb = new StringBuilder();
            appendCellsPlain(sb, headerCells);
            for (List<List<Span>> row : rows) {
                if (sb.length() > 0) sb.append('\n');
                appendCellsPlain(sb, row);
            }
            return sb.toString();
        }

        private static void appendCellsPlain(StringBuilder sb,
                                             List<List<Span>> cells) {
            for (int i = 0; i < cells.size(); i++) {
                if (i > 0) sb.append(" | ");
                sb.append(plainOf(cells.get(i)));
            }
        }

        public static String plainOf(List<Span> spans) {
            if (spans == null) return "";
            StringBuilder sb = new StringBuilder();
            for (Span span : spans) sb.append(span.text);
            return sb.toString();
        }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            if (!(other instanceof Segment)) return false;
            Segment s = (Segment) other;
            return kind == s.kind && headingLevel == s.headingLevel
                    && ordered == s.ordered && number == s.number
                    && task == s.task && checked == s.checked
                    && language.equals(s.language) && text.equals(s.text)
                    && spans.equals(s.spans)
                    && headerCells.equals(s.headerCells) && rows.equals(s.rows);
        }

        @Override public int hashCode() {
            return Objects.hash(kind, headingLevel, language, text, spans,
                    ordered, number, task, checked, headerCells, rows);
        }

        @Override public String toString() {
            return "Segment{" + kind
                    + (headingLevel > 0 ? ",h" + headingLevel : "")
                    + (ordered ? ",#" + number : "")
                    + (task ? (checked ? ",[x]" : ",[ ]") : "")
                    + (!language.isEmpty() ? ",lang=" + language : "")
                    + ",spans=" + spans
                    + (!headerCells.isEmpty() ? ",header=" + headerCells : "")
                    + (!rows.isEmpty() ? ",rows=" + rows : "")
                    + '}';
        }
    }

    private static final int MAX_INLINE_DEPTH = 32;

    /** Caps for {@link InlineMemo} maps: past the cap, new entries
     *  are simply not stored (correctness unaffected). */
    private static final int MAX_MEMO_ENTRIES = 8192;
    private static final int MAX_MEMO_SETS = 128;

    /**
     * Per-parse-call memo for closer searches (#28 fix loop 1).
     * One instance per {@link #parseInline(String)} call, over that
     * call's single string, threaded through recursion and discarded
     * afterwards — no cross-call leakage, no shared state.
     *
     * <p>Without it, every unmatched opener rescans to the range end
     * (repeated {@code **x } in one paragraph is O(m·n) per streaming
     * chunk). Two sound shortcuts:
     * <ul>
     *   <li>exact results per (search kind, marker/run, from, end)
     *       — the searches are pure functions of those inputs;</li>
     *   <li>failed-search visited sets: positions a failed scan
     *       actually visited follow the identical deterministic path
     *       on a later same-marker/same-end/same-depth search, so if
     *       that position is a later search's start, it fails too.
     *       (Keyed without depth for code-close searches, whose
     *       behaviour is depth-independent.)</li>
     * </ul>
     * Link parsing adds two suffix facts: a confirmed no-{@code ]}
     * tail, and a confirmed no-{@code )} tail (see {@code tryLink}).
     */
    private static final class InlineMemo {
        final Map<String, Integer> closerResults = new HashMap<>();
        final Map<String, BitSet> failedVisited = new HashMap<>();
        final Map<String, int[]> linkResults = new HashMap<>();
        /** end -> smallest index from which no unescaped ')' exists to end. */
        final Map<Integer, Integer> noParenAfter = new HashMap<>();
        /** end -> smallest link start confirmed to have no ']' label end before it ends. */
        final Map<Integer, Integer> noLabelEndFrom = new HashMap<>();
    }

    private MarkdownParser() { }

    // --- Block parsing -------------------------------------------------

    /** Parses {@code raw} into ordered block segments. Null/blank
     *  input yields an empty list; malformed input never throws
     *  (worst case the whole text comes back as one paragraph). */
    public static List<Segment> parse(String raw) {
        List<Segment> segments = new ArrayList<>();
        if (raw == null || raw.isEmpty()) return segments;
        try {
            String normalized = raw.replace("\r\n", "\n").replace('\r', '\n');
            String[] lines = normalized.split("\n", -1);
            int i = 0;
            while (i < lines.length) {
                String line = lines[i];
                if (line.trim().isEmpty()) {
                    i++;
                    continue;
                }
                int fenceTicks = fenceTickCount(line);
                if (fenceTicks >= 3) {
                    String language = fenceLanguage(line, fenceTicks);
                    StringBuilder code = new StringBuilder();
                    i++;
                    boolean firstCodeLine = true;
                    while (i < lines.length
                            && !isClosingFence(lines[i], fenceTicks)) {
                        if (!firstCodeLine) code.append('\n');
                        firstCodeLine = false;
                        code.append(lines[i]);
                        i++;
                    }
                    if (i < lines.length) i++; // closing fence, if any
                    segments.add(Segment.codeBlock(language, code.toString()));
                    continue;
                }
                if (isHorizontalRule(line)) {
                    segments.add(Segment.horizontalRule());
                    i++;
                    continue;
                }
                int heading = headingLevel(line);
                if (heading > 0) {
                    String content = headingContent(line, heading);
                    segments.add(Segment.inline(SegmentKind.HEADING, heading,
                            parseInline(content)));
                    i++;
                    continue;
                }
                if (isTableStart(lines, i)) {
                    i = parseTable(lines, i, segments);
                    continue;
                }
                if (isBlockquoteLine(line)) {
                    StringBuilder text = new StringBuilder();
                    while (i < lines.length && isBlockquoteLine(lines[i])) {
                        if (text.length() > 0) text.append('\n');
                        text.append(blockquoteContent(lines[i]));
                        i++;
                    }
                    segments.add(Segment.inline(SegmentKind.BLOCKQUOTE, 0,
                            parseInline(text.toString())));
                    continue;
                }
                ListMarker marker = parseListMarker(line);
                if (marker != null) {
                    StringBuilder text = new StringBuilder(marker.content);
                    i++;
                    while (i < lines.length && !lines[i].trim().isEmpty()
                            && !isBlockStart(lines, i)) {
                        if (text.length() > 0) text.append('\n');
                        text.append(lines[i].trim());
                        i++;
                    }
                    segments.add(Segment.listItem(parseInline(text.toString()),
                            marker.ordered, marker.number, marker.task,
                            marker.checked));
                    continue;
                }
                // Paragraph: consecutive plain lines until blank/block.
                StringBuilder text = new StringBuilder();
                while (i < lines.length && !lines[i].trim().isEmpty()) {
                    if (text.length() > 0 && isBlockStart(lines, i)) break;
                    if (text.length() > 0) text.append('\n');
                    text.append(lines[i].trim());
                    i++;
                }
                segments.add(Segment.inline(SegmentKind.PARAGRAPH, 0,
                        parseInline(text.toString())));
            }
        } catch (RuntimeException ignored) {
            // Tolerance contract: never surface a parse failure. The
            // raw text as one paragraph still renders (unstyled).
            segments.clear();
            segments.add(Segment.inline(SegmentKind.PARAGRAPH, 0,
                    singlePlain(raw)));
        }
        return segments;
    }

    private static List<Span> singlePlain(String text) {
        List<Span> spans = new ArrayList<>();
        spans.add(Span.plain(text == null ? "" : text));
        return spans;
    }

    private static int parseTable(String[] lines, int start,
                                  List<Segment> segments) {
        List<List<Span>> header = new ArrayList<>();
        for (String cell : splitTableRow(lines[start])) {
            header.add(parseInline(cell));
        }
        int cols = header.size();
        List<List<List<Span>>> rows = new ArrayList<>();
        int i = start + 2; // header + separator consumed
        while (i < lines.length && !lines[i].trim().isEmpty()
                && lines[i].contains("|")
                && fenceTickCount(lines[i]) < 3
                && headingLevel(lines[i]) == 0
                && !isHorizontalRule(lines[i])) {
            List<String> cells = splitTableRow(lines[i]);
            List<List<Span>> row = new ArrayList<>();
            for (int c = 0; c < cols; c++) {
                row.add(parseInline(c < cells.size() ? cells.get(c) : ""));
            }
            rows.add(row);
            i++;
        }
        segments.add(Segment.table(header, rows));
        return i;
    }

    private static boolean isTableStart(String[] lines, int i) {
        if (i + 1 >= lines.length) return false;
        String line = lines[i];
        if (!line.contains("|") || line.trim().isEmpty()) return false;
        if (parseListMarker(line) != null) return false;
        if (isBlockquoteLine(line)) return false;
        if (headingLevel(line) > 0 || isHorizontalRule(line)) return false;
        List<String> separator = splitTableRow(lines[i + 1]);
        if (separator.isEmpty()) return false;
        if (separator.size() != splitTableRow(line).size()) return false;
        for (String cell : separator) {
            if (!isSeparatorCell(cell)) return false;
        }
        return true;
    }

    private static boolean isSeparatorCell(String cell) {
        String t = cell.trim();
        if (t.isEmpty()) return false;
        int i = 0;
        if (t.charAt(0) == ':') i++;
        int dashes = 0;
        while (i < t.length() && t.charAt(i) == '-') {
            i++;
            dashes++;
        }
        if (dashes == 0) return false;
        if (i < t.length() && t.charAt(i) == ':') i++;
        return i == t.length();
    }

    /** Splits a table row on unescaped {@code |}; {@code \|} is a
     *  literal pipe. Leading/trailing pipes are framing, dropped. */
    private static List<String> splitTableRow(String line) {
        String t = line.trim();
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == '\\' && i + 1 < t.length() && t.charAt(i + 1) == '|') {
                cell.append('|');
                i++;
            } else if (c == '|') {
                cells.add(cell.toString().trim());
                cell.setLength(0);
            } else {
                cell.append(c);
            }
        }
        cells.add(cell.toString().trim());
        if (!cells.isEmpty() && cells.get(0).isEmpty()
                && t.startsWith("|")) {
            cells.remove(0);
        }
        if (!cells.isEmpty() && cells.get(cells.size() - 1).isEmpty()
                && t.endsWith("|") && !t.endsWith("\\|")) {
            cells.remove(cells.size() - 1);
        }
        return cells;
    }

    private static boolean isBlockStart(String[] lines, int i) {
        String line = lines[i];
        return fenceTickCount(line) >= 3
                || isHorizontalRule(line)
                || headingLevel(line) > 0
                || isBlockquoteLine(line)
                || parseListMarker(line) != null
                || isTableStart(lines, i);
    }

    private static int leadingSpaces(String line) {
        int count = 0;
        int i = 0;
        while (i < line.length()) {
            char c = line.charAt(i);
            if (c == ' ') {
                count++;
            } else if (c == '\t') {
                count += 4;
            } else {
                break;
            }
            i++;
        }
        return count;
    }

    private static String ltrim(String line) {
        int i = 0;
        while (i < line.length()
                && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return line.substring(i);
    }

    private static int fenceTickCount(String line) {
        if (leadingSpaces(line) > 3) return 0;
        String t = ltrim(line);
        int count = 0;
        while (count < t.length() && t.charAt(count) == '`') count++;
        return count;
    }

    /** A fence closes only on a line whose tick run is at least as
     *  long as the opener's AND whose remainder after the ticks is
     *  blank (#28 fix loop 1): a shorter ``` line inside a ````
     *  block is content, and a ```java line is content, not a closer. */
    private static boolean isClosingFence(String line, int openingTicks) {
        if (leadingSpaces(line) > 3) return false;
        String t = ltrim(line);
        int ticks = 0;
        while (ticks < t.length() && t.charAt(ticks) == '`') ticks++;
        if (ticks < openingTicks) return false;
        return t.substring(ticks).trim().isEmpty();
    }

    private static String fenceLanguage(String line, int ticks) {
        String rest = ltrim(line).substring(ticks).trim();
        if (rest.isEmpty()) return "";
        int end = 0;
        while (end < rest.length() && !Character.isWhitespace(rest.charAt(end))) {
            end++;
        }
        return rest.substring(0, end);
    }

    private static boolean isHorizontalRule(String line) {
        String t = line.trim();
        if (t.length() < 3) return false;
        char marker = t.charAt(0);
        if (marker != '-' && marker != '*' && marker != '_') return false;
        int count = 0;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (c == marker) {
                count++;
            } else if (c != ' ' && c != '\t') {
                return false;
            }
        }
        return count >= 3;
    }

    private static int headingLevel(String line) {
        if (leadingSpaces(line) > 3) return 0;
        String t = ltrim(line);
        int level = 0;
        while (level < t.length() && t.charAt(level) == '#') level++;
        if (level == 0 || level > 6) return 0;
        if (level < t.length()) {
            char next = t.charAt(level);
            if (next != ' ' && next != '\t') return 0;
        }
        return level;
    }

    private static String headingContent(String line, int level) {
        String t = ltrim(line).substring(level).trim();
        // Optional ATX closing sequence: trailing #'s preceded by
        // whitespace (or the whole content) are not part of the title.
        int end = t.length();
        while (end > 0 && t.charAt(end - 1) == '#') end--;
        if (end < t.length() && (end == 0 || Character.isWhitespace(t.charAt(end - 1)))) {
            t = t.substring(0, end).trim();
        }
        return t;
    }

    private static boolean isBlockquoteLine(String line) {
        if (leadingSpaces(line) > 3) return false;
        return ltrim(line).startsWith(">");
    }

    private static String blockquoteContent(String line) {
        String t = ltrim(line).substring(1);
        if (t.startsWith(" ")) t = t.substring(1);
        return t;
    }

    private static final class ListMarker {
        boolean ordered;
        int number;
        boolean task;
        boolean checked;
        String content = "";
    }

    private static ListMarker parseListMarker(String line) {
        int i = 0;
        while (i < line.length()
                && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        if (i >= line.length()) return null;
        ListMarker marker = new ListMarker();
        int contentStart;
        char c = line.charAt(i);
        if (c == '-' || c == '*' || c == '+') {
            if (i + 1 < line.length() && line.charAt(i + 1) != ' ' && line.charAt(i + 1) != '\t') {
                return null;
            }
            contentStart = skipSpaces(line, i + 1);
            // Task item: [ ] / [x] / [X] followed by space or EOL.
            if (contentStart + 3 <= line.length()
                    && line.charAt(contentStart) == '['
                    && (line.charAt(contentStart + 1) == ' '
                            || line.charAt(contentStart + 1) == 'x'
                            || line.charAt(contentStart + 1) == 'X')
                    && line.charAt(contentStart + 2) == ']'
                    && (contentStart + 3 == line.length()
                            || line.charAt(contentStart + 3) == ' '
                            || line.charAt(contentStart + 3) == '\t')) {
                marker.task = true;
                marker.checked = line.charAt(contentStart + 1) != ' ';
                contentStart = skipSpaces(line, contentStart + 3);
            }
        } else if (Character.isDigit(c)) {
            int j = i;
            while (j < line.length() && Character.isDigit(line.charAt(j))) j++;
            if (j - i > 9 || j >= line.length()) return null;
            char sep = line.charAt(j);
            if (sep != '.' && sep != ')') return null;
            if (j + 1 < line.length() && line.charAt(j + 1) != ' ' && line.charAt(j + 1) != '\t') {
                return null;
            }
            try {
                marker.number = Integer.parseInt(line.substring(i, j));
            } catch (NumberFormatException e) {
                return null;
            }
            marker.ordered = true;
            contentStart = skipSpaces(line, j + 1);
        } else {
            return null;
        }
        marker.content = line.substring(contentStart);
        return marker;
    }

    private static int skipSpaces(String s, int from) {
        int i = from;
        while (i < s.length() && (s.charAt(i) == ' ' || s.charAt(i) == '\t')) i++;
        return i;
    }

    // --- Inline parsing --------------------------------------------------

    /** Parses one inline run (paragraph/heading/item/cell text) into
     *  styled spans. Null/empty yields an empty list. */
    public static List<Span> parseInline(String text) {
        List<Span> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        parseInlineRange(text, 0, text.length(), false, false, false, true, 0,
                new InlineMemo(), out);
        return out;
    }

    private static void parseInlineRange(String s, int start, int end,
                                         boolean bold, boolean italic,
                                         boolean strike, boolean allowLinks,
                                         int depth, InlineMemo memo,
                                         List<Span> out) {
        StringBuilder buffer = new StringBuilder();
        int i = start;
        while (i < end) {
            char c = s.charAt(i);

            if (c == '\\' && depth <= MAX_INLINE_DEPTH && i + 1 < end
                    && isEscapable(s.charAt(i + 1))) {
                buffer.append(s.charAt(i + 1));
                i += 2;
                continue;
            }

            if (c == '`') {
                int run = countRun(s, i, end, '`');
                int close = findCodeClose(s, i + run, end, run, memo);
                if (close >= 0 && depth <= MAX_INLINE_DEPTH) {
                    flush(buffer, out, bold, italic, strike);
                    String content = s.substring(i + run, close);
                    content = stripOneSpacePair(content);
                    addSpan(out, new Span(content, bold, italic, strike,
                            true, null));
                    i = close + run;
                } else {
                    buffer.append(s, i, Math.min(end, i + run));
                    i += run;
                }
                continue;
            }

            if (c == '<') {
                int close = indexOfChar(s, '>', i + 1, end);
                String url = close > i + 1
                        ? s.substring(i + 1, close).trim() : "";
                if (isAutolink(url) && depth <= MAX_INLINE_DEPTH) {
                    flush(buffer, out, bold, italic, strike);
                    addSpan(out, new Span(url, bold, italic, strike, false, url));
                    i = close + 1;
                    continue;
                }
                buffer.append(c);
                i++;
                continue;
            }

            if (c == '[' && allowLinks && depth <= MAX_INLINE_DEPTH) {
                int[] link = tryLink(s, i, end, memo);
                if (link != null) {
                    flush(buffer, out, bold, italic, strike);
                    List<Span> label = new ArrayList<>();
                    parseInlineRange(s, i + 1, link[0], bold, italic, strike,
                            false, depth + 1, memo, label);
                    String url = s.substring(link[1] + 1, link[2]).trim();
                    url = firstToken(url);
                    if (url.startsWith("<") && url.endsWith(">") && url.length() >= 2) {
                        url = url.substring(1, url.length() - 1);
                    }
                    addSpan(out, new Span(Segment.plainOf(label), bold, italic,
                            strike, false, url));
                    i = link[2] + 1;
                    continue;
                }
                buffer.append(c);
                i++;
                continue;
            }

            if (c == '~' && i + 1 < end && s.charAt(i + 1) == '~'
                    && depth <= MAX_INLINE_DEPTH) {
                int close = canOpen(s, i, 2, end)
                        ? findClosing(s, i + 2, end, "~~", depth, memo) : -1;
                if (close >= 0) {
                    flush(buffer, out, bold, italic, strike);
                    parseInlineRange(s, i + 2, close, bold, italic, true,
                            allowLinks, depth + 1, memo, out);
                    i = close + 2;
                    continue;
                }
                buffer.append("~~");
                i += 2;
                continue;
            }

            if ((c == '*' || c == '_') && depth <= MAX_INLINE_DEPTH) {
                int run = countRun(s, i, end, c);
                // '_' inside a word (snake_case) never opens emphasis.
                boolean underscoreBlocked = c == '_'
                        && i > start && (Character.isLetterOrDigit(s.charAt(i - 1))
                                || s.charAt(i - 1) == '_');
                if (underscoreBlocked) {
                    buffer.append(c);
                    i++;
                    continue;
                }
                boolean consumed = false;
                if (run == 3 && canOpen(s, i, 3, end)) {
                    String marker = repeat(c, 3);
                    int close = findClosing(s, i + 3, end, marker, depth, memo);
                    if (close >= 0) {
                        flush(buffer, out, bold, italic, strike);
                        parseInlineRange(s, i + 3, close, true, true, strike,
                                allowLinks, depth + 1, memo, out);
                        i = close + 3;
                        consumed = true;
                    }
                }
                if (!consumed && run >= 2 && canOpen(s, i, 2, end)) {
                    String marker = repeat(c, 2);
                    int close = findClosing(s, i + 2, end, marker, depth, memo);
                    if (close >= 0) {
                        flush(buffer, out, bold, italic, strike);
                        parseInlineRange(s, i + 2, close, true, italic, strike,
                                allowLinks, depth + 1, memo, out);
                        i = close + 2;
                        consumed = true;
                    }
                }
                if (!consumed && run == 1 && canOpen(s, i, 1, end)) {
                    int close = findClosing(s, i + 1, end, repeat(c, 1), depth, memo);
                    if (close >= 0) {
                        flush(buffer, out, bold, italic, strike);
                        parseInlineRange(s, i + 1, close, bold, true, strike,
                                allowLinks, depth + 1, memo, out);
                        i = close + 1;
                        consumed = true;
                    }
                }
                if (!consumed) {
                    // Unmatched delimiter (e.g. mid-stream): literal.
                    int literal = Math.min(run, end - i);
                    if (run >= 2) literal = Math.min(2, literal);
                    buffer.append(s, i, i + literal);
                    i += literal;
                }
                continue;
            }

            buffer.append(c);
            i++;
        }
        flush(buffer, out, bold, italic, strike);
    }

    /** Returns {labelEnd, openParen, closeParen} or null. Results
     *  (including failures) are memoized per (start, end) for the
     *  duration of one parse call — see {@link InlineMemo}. */
    private static int[] tryLink(String s, int start, int end, InlineMemo memo) {
        String key = start + ":" + end;
        if (memo != null && memo.linkResults.containsKey(key)) {
            return memo.linkResults.get(key);
        }
        int[] result = tryLinkScan(s, start, end, memo);
        if (memo != null && memo.linkResults.size() < MAX_MEMO_ENTRIES) {
            memo.linkResults.put(key, result);
        }
        return result;
    }

    private static int[] tryLinkScan(String s, int start, int end, InlineMemo memo) {
        if (memo != null) {
            Integer noLabelFrom = memo.noLabelEndFrom.get(end);
            if (noLabelFrom != null && start >= noLabelFrom) return null;
        }
        int labelEnd = -1;
        boolean sawCodeJump = false;
        for (int i = start + 1; i < end; i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < end && isEscapable(s.charAt(i + 1))) {
                i++;
            } else if (c == '`') {
                sawCodeJump = true;
                int run = countRun(s, i, end, '`');
                int close = findCodeClose(s, i + run, end, run, memo);
                i = close >= 0 ? close + run - 1 : i + run - 1;
            } else if (c == ']') {
                labelEnd = i;
                break;
            } else if (c == '[') {
                return null; // nested '[' before ']': bail to literal
            }
        }
        if (labelEnd < 0) {
            // Reached the end with no ']': every later start in this
            // range also has no label end (suffix stays ']'-free).
            // Only recorded when no code-span jump occurred, since a
            // jump could hide a ']' a later scan would see.
            if (memo != null && !sawCodeJump) {
                Integer prev = memo.noLabelEndFrom.get(end);
                if (prev == null || start < prev) {
                    memo.noLabelEndFrom.put(end, start);
                }
            }
            return null;
        }
        if (labelEnd + 1 >= end || s.charAt(labelEnd + 1) != '(') {
            return null;
        }
        if (memo != null) {
            // A previous scan proved no unescaped ')' exists from
            // some index to the end; this call's paren scan starts
            // at or after it, so it cannot succeed either.
            Integer noParen = memo.noParenAfter.get(end);
            if (noParen != null && labelEnd + 2 >= noParen) return null;
        }
        int closeParen = -1;
        for (int i = labelEnd + 2; i < end; i++) {
            char c = s.charAt(i);
            if (c == '\\' && i + 1 < end && isEscapable(s.charAt(i + 1))) {
                i++;
            } else if (c == ')') {
                closeParen = i;
                break;
            }
        }
        if (closeParen < 0) {
            // No unescaped ')' from labelEnd+2 to the end. Any later
            // link whose paren scan starts at/after that index fails
            // the same way (its scan range is a suffix of this one;
            // escape alignment holds because its first scanned char
            // follows the '(' at labelEnd+1, never a backslash).
            if (memo != null) {
                Integer prev = memo.noParenAfter.get(end);
                int bound = labelEnd + 2;
                if (prev == null || bound < prev) {
                    memo.noParenAfter.put(end, bound);
                }
            }
            return null;
        }
        String url = firstToken(s.substring(labelEnd + 2, closeParen).trim());
        if (url.isEmpty() || (url.startsWith("<") && url.endsWith(">") && url.length() < 2)) {
            return null;
        }
        return new int[]{labelEnd, labelEnd + 1, closeParen};
    }

    private static String firstToken(String s) {
        int end = 0;
        while (end < s.length() && !Character.isWhitespace(s.charAt(end))) end++;
        return s.substring(0, end);
    }

    private static boolean isAutolink(String url) {
        if (url.isEmpty()) return false;
        for (int i = 0; i < url.length(); i++) {
            if (Character.isWhitespace(url.charAt(i))) return false;
        }
        int colon = url.indexOf(':');
        if (colon <= 0) return false;
        char first = url.charAt(0);
        if (!Character.isLetter(first)) return false;
        for (int i = 1; i < colon; i++) {
            char c = url.charAt(i);
            if (!Character.isLetterOrDigit(c) && c != '+' && c != '-' && c != '.') {
                return false;
            }
        }
        return true;
    }

    private static boolean canOpen(String s, int i, int markerLen, int end) {
        int after = i + markerLen;
        return after < end && !Character.isWhitespace(s.charAt(after));
    }

    /**
     * Finds a closing delimiter run for {@code marker}, skipping
     * escaped characters, code spans and nested emphasis pairs of
     * other lengths (so {@code *it **bold** end*} closes at the
     * final single {@code *}). Returns -1 when unclosed.
     *
     * <p>Memoized per parse call (see {@link InlineMemo}): exact
     * results by (marker, depth, from, end), plus visited-position
     * sets from failed scans — a later search starting at a visited
     * position follows the identical path and also fails, which is
     * what keeps repeated unmatched delimiters linear instead of
     * rescanning the suffix per opener.
     */
    private static int findClosing(String s, int from, int end,
                                   String marker, int depth, InlineMemo memo) {
        if (depth > MAX_INLINE_DEPTH) return -1;
        String exactKey = null;
        String failedKey = null;
        if (memo != null) {
            exactKey = "c:" + marker + ':' + depth + ':' + from + ':' + end;
            Integer cached = memo.closerResults.get(exactKey);
            if (cached != null) return cached;
            failedKey = "c:" + marker + ':' + depth + ':' + end;
            BitSet failed = memo.failedVisited.get(failedKey);
            if (failed != null && failed.get(from)) {
                putCloserResult(memo, exactKey, -1);
                return -1;
            }
        }
        BitSet visited = memo != null ? new BitSet() : null;
        char mc = marker.charAt(0);
        int j = from;
        while (j < end) {
            if (visited != null) visited.set(j);
            char c = s.charAt(j);
            if (c == '\\' && j + 1 < end && isEscapable(s.charAt(j + 1))) {
                j += 2;
                continue;
            }
            if (c == '`') {
                int run = countRun(s, j, end, '`');
                int close = findCodeClose(s, j + run, end, run, memo);
                j = close >= 0 ? close + run : end;
                continue;
            }
            if (c != mc) {
                j++;
                continue;
            }
            int run = countRun(s, j, end, mc);
            boolean lengthOk;
            if (mc == '~') {
                lengthOk = run >= 2;
            } else {
                lengthOk = run == marker.length();
            }
            boolean contentOk = j > from
                    && !Character.isWhitespace(s.charAt(j - 1));
            boolean underscoreOk = true;
            if (mc == '_' && marker.length() == 1) {
                int after = j + 1;
                underscoreOk = after >= end
                        || (!Character.isLetterOrDigit(s.charAt(after))
                                && s.charAt(after) != '_');
            }
            if (lengthOk && contentOk && underscoreOk) {
                if (memo != null) putCloserResult(memo, exactKey, j);
                return j;
            }
            // Not a closer: skip a nested pair of another length so
            // its delimiters are not mistaken for this marker.
            if (run == 2 && marker.length() == 1 && mc != '~') {
                int nested = findClosing(s, j + 2, end, repeat(mc, 2), depth + 1, memo);
                j = nested >= 0 ? nested + 2 : j + run;
                continue;
            }
            if (run >= 3 && marker.length() < 3) {
                int nested = findClosing(s, j + 3, end, repeat(mc, 3), depth + 1, memo);
                j = nested >= 0 ? nested + 3 : j + run;
                continue;
            }
            j += run;
        }
        if (memo != null) {
            putCloserResult(memo, exactKey, -1);
            recordFailedVisited(memo, failedKey, visited);
        }
        return -1;
    }

    private static int findCodeClose(String s, int from, int end, int runLen,
                                     InlineMemo memo) {
        String exactKey = null;
        String failedKey = null;
        if (memo != null) {
            exactKey = "k:" + runLen + ':' + from + ':' + end;
            Integer cached = memo.closerResults.get(exactKey);
            if (cached != null) return cached;
            failedKey = "k:" + runLen + ':' + end;
            BitSet failed = memo.failedVisited.get(failedKey);
            if (failed != null && failed.get(from)) {
                putCloserResult(memo, exactKey, -1);
                return -1;
            }
        }
        BitSet visited = memo != null ? new BitSet() : null;
        int j = from;
        while (j < end) {
            if (visited != null) visited.set(j);
            if (s.charAt(j) == '`') {
                int run = countRun(s, j, end, '`');
                if (run == runLen) {
                    if (memo != null) putCloserResult(memo, exactKey, j);
                    return j;
                }
                j += run;
            } else {
                j++;
            }
        }
        if (memo != null) {
            putCloserResult(memo, exactKey, -1);
            recordFailedVisited(memo, failedKey, visited);
        }
        return -1;
    }

    private static void putCloserResult(InlineMemo memo, String key, int result) {
        if (memo.closerResults.size() < MAX_MEMO_ENTRIES) {
            memo.closerResults.put(key, result);
        }
    }

    private static void recordFailedVisited(InlineMemo memo, String key,
                                            BitSet visited) {
        if (visited == null || visited.isEmpty()) return;
        BitSet existing = memo.failedVisited.get(key);
        if (existing == null) {
            if (memo.failedVisited.size() >= MAX_MEMO_SETS) return;
            existing = new BitSet();
            memo.failedVisited.put(key, existing);
        }
        existing.or(visited);
    }

    private static String stripOneSpacePair(String content) {
        // CommonMark: ` code ` keeps inner spaces trimmed by one pair.
        if (content.length() >= 2
                && content.charAt(0) == ' '
                && content.charAt(content.length() - 1) == ' ') {
            boolean allSpaces = true;
            for (int i = 0; i < content.length(); i++) {
                if (content.charAt(i) != ' ') {
                    allSpaces = false;
                    break;
                }
            }
            if (!allSpaces) {
                return content.substring(1, content.length() - 1);
            }
        }
        return content;
    }

    private static boolean isEscapable(char c) {
        return "\\`*_~[]()#+-.!|<>".indexOf(c) >= 0;
    }

    private static void flush(StringBuilder buffer, List<Span> out,
                              boolean bold, boolean italic, boolean strike) {
        if (buffer.length() == 0) return;
        addSpan(out, new Span(buffer.toString(), bold, italic, strike,
                false, null));
        buffer.setLength(0);
    }

    /** Appends {@code span}, dropping empty runs. Adjacent spans
     *  with identical flags are deliberately NOT merged (#28 fix
     *  round 1): merging coalesced neighbouring constructs such as
     *  {@code **b**__B__} into a single "bB" span, losing the
     *  per-construct boundaries the span list is meant to expose
     *  (and making asterisk/underscore forms indistinguishable).
     *  Adjacent same-style spans render identically, and plain
     *  runs stay single spans because they accumulate in one
     *  buffer between constructs (see {@link #flush}). */
    private static void addSpan(List<Span> out, Span span) {
        if (span.text.isEmpty()) return;
        out.add(span);
    }

    private static int countRun(String s, int from, int end, char c) {
        int count = 0;
        while (from + count < end && s.charAt(from + count) == c) count++;
        return count;
    }

    private static int indexOfChar(String s, char c, int from, int end) {
        for (int i = from; i < end; i++) {
            if (s.charAt(i) == c) return i;
        }
        return -1;
    }

    private static String repeat(char c, int count) {
        StringBuilder sb = new StringBuilder(count);
        for (int i = 0; i < count; i++) sb.append(c);
        return sb.toString();
    }
}
