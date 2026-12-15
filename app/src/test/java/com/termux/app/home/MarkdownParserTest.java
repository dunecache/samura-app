package com.termux.app.home;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * {@link MarkdownParser} segmentation for #28: fenced code (closed,
 * unclosed/streaming, empty), inline code/bold/italic/strike incl.
 * nesting with code and links, escapes, headings, ul/ol/task lists,
 * blockquotes, rules, tables, adjacent blocks and plain text.
 * The parser is Android-free; the Robolectric runner follows the
 * existing home-test pattern.
 */
@RunWith(RobolectricTestRunner.class)
public class MarkdownParserTest {

    private static String plain(List<MarkdownParser.Span> spans) {
        return MarkdownParser.Segment.plainOf(spans);
    }

    private static List<MarkdownParser.Segment> parse(String raw) {
        return MarkdownParser.parse(raw);
    }

    private static MarkdownParser.Segment only(String raw) {
        List<MarkdownParser.Segment> segments = parse(raw);
        assertEquals(1, segments.size());
        return segments.get(0);
    }

    // --- Whole-input / plain text ------------------------------------

    @Test
    public void emptyNullAndBlankYieldNoSegments() {
        assertTrue(parse(null).isEmpty());
        assertTrue(parse("").isEmpty());
        assertTrue(parse("  \n\n\t\n").isEmpty());
        assertTrue(MarkdownParser.parseInline(null).isEmpty());
        assertTrue(MarkdownParser.parseInline("").isEmpty());
    }

    @Test
    public void plainTextUntouched() {
        MarkdownParser.Segment segment = only("Hello world, no markup here.");
        assertEquals(MarkdownParser.SegmentKind.PARAGRAPH, segment.kind);
        assertEquals("Hello world, no markup here.", segment.text);
        assertEquals(1, segment.spans.size());
        assertTrue(segment.spans.get(0).isPlain());
        assertEquals("Hello world, no markup here.", plain(segment.spans));
    }

    @Test
    public void wrappedParagraphLinesJoinWithNewline() {
        MarkdownParser.Segment segment = only("first line\nsecond line");
        assertEquals(MarkdownParser.SegmentKind.PARAGRAPH, segment.kind);
        assertEquals("first line\nsecond line", segment.text);
    }

    // --- Fenced code ---------------------------------------------------

    @Test
    public void fencedCodeWithLanguage() {
        MarkdownParser.Segment segment = only("```java\nint x = 1;\n```");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segment.kind);
        assertEquals("java", segment.language);
        assertEquals("int x = 1;", segment.text);
    }

    @Test
    public void fencedCodeWithoutLanguagePreservesWhitespace() {
        MarkdownParser.Segment segment = only("```\n  indented\n\ttabbed\n```");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segment.kind);
        assertEquals("", segment.language);
        assertEquals("  indented\n\ttabbed", segment.text);
    }

    @Test
    public void unclosedFenceRunsToEndStreaming() {
        MarkdownParser.Segment segment = only("```python\nprint(1)\nprint(2)");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segment.kind);
        assertEquals("python", segment.language);
        assertEquals("print(1)\nprint(2)", segment.text);
    }

    @Test
    public void emptyFenceYieldsEmptyCodeBlock() {
        MarkdownParser.Segment segment = only("```\n```");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segment.kind);
        assertEquals("", segment.text);
    }

    @Test
    public void fourTickFenceContainingThreeTickLineStaysOneBlock() {
        MarkdownParser.Segment segment = only("````\ncode\n```\nstill code\n````");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segment.kind);
        assertEquals("", segment.language);
        assertEquals("code\n```\nstill code", segment.text);
    }

    @Test
    public void languageTaggedFourTickOpenerClosesOnFourTicks() {
        MarkdownParser.Segment segment = only("````java\nx\n```\ny\n````");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segment.kind);
        assertEquals("java", segment.language);
        assertEquals("x\n```\ny", segment.text);
    }

    @Test
    public void closingFenceWithTrailingTextDoesNotClose() {
        // ```java line is content, not a closer; the bare ``` closes.
        MarkdownParser.Segment segment = only("```\ncode\n```java\nmore\n```");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segment.kind);
        assertEquals("code\n```java\nmore", segment.text);
        // With no later bare closer the block runs to EOF.
        MarkdownParser.Segment unclosed = only("```\ncode\n``` trailing");
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, unclosed.kind);
        assertEquals("code\n``` trailing", unclosed.text);
    }

    @Test
    public void codeContentIsLiteralNoInlineParsing() {
        MarkdownParser.Segment segment = only("```\n**not bold** and `tick`\n```");
        assertEquals("**not bold** and `tick`", segment.text);
        assertTrue(segment.spans.isEmpty());
    }

    // --- Inline code / emphasis ----------------------------------------

    @Test
    public void inlineCodeIsLiteralMonospaceSpan() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("run `make *it* literal` now");
        assertEquals(3, spans.size());
        assertEquals("run ", spans.get(0).text);
        assertTrue(spans.get(1).code);
        assertEquals("make *it* literal", spans.get(1).text);
        assertFalse(spans.get(1).bold);
        assertEquals(" now", spans.get(2).text);
    }

    @Test
    public void doubleBacktickCodeContainsSingleBacktick() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("``a ` b**c``");
        assertEquals(1, spans.size());
        assertTrue(spans.get(0).code);
        assertEquals("a ` b**c", spans.get(0).text);
    }

    @Test
    public void boldItalicStrikeAsteriskAndUnderscoreForms() {
        List<MarkdownParser.Span> spans = MarkdownParser.parseInline(
                "**b**__B__*i*_I_~~s~~ plain");
        assertEquals(6, spans.size());
        assertTrue(spans.get(0).bold);
        assertEquals("b", spans.get(0).text);
        assertTrue(spans.get(1).bold);
        assertEquals("B", spans.get(1).text);
        assertTrue(spans.get(2).italic);
        assertEquals("i", spans.get(2).text);
        assertTrue(spans.get(3).italic);
        assertEquals("I", spans.get(3).text);
        assertTrue(spans.get(4).strikethrough);
        assertEquals("s", spans.get(4).text);
        assertEquals(" plain", spans.get(5).text);
        assertTrue(spans.get(5).isPlain());
    }

    @Test
    public void tripleEmphasisIsBoldAndItalic() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("***both***");
        assertEquals(1, spans.size());
        assertTrue(spans.get(0).bold);
        assertTrue(spans.get(0).italic);
        assertEquals("both", spans.get(0).text);
    }

    @Test
    public void boldContainingCodeKeepsBothFlags() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("**bold `code` tail**");
        assertEquals(3, spans.size());
        assertTrue(spans.get(0).bold);
        assertFalse(spans.get(0).code);
        assertEquals("bold ", spans.get(0).text);
        assertTrue(spans.get(1).bold);
        assertTrue(spans.get(1).code);
        assertEquals("code", spans.get(1).text);
        assertTrue(spans.get(2).bold);
        assertEquals(" tail", spans.get(2).text);
    }

    @Test
    public void italicContainingBoldKeepsBothFlags() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("*it **bold** end*");
        assertEquals(3, spans.size());
        assertTrue(spans.get(0).italic);
        assertFalse(spans.get(0).bold);
        assertEquals("it ", spans.get(0).text);
        assertTrue(spans.get(1).italic);
        assertTrue(spans.get(1).bold);
        assertEquals("bold", spans.get(1).text);
        assertTrue(spans.get(2).italic);
        assertEquals(" end", spans.get(2).text);
    }

    @Test
    public void escapedDelimitersAreLiteral() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("\\*not italic\\* \\`tick\\`");
        assertEquals(1, spans.size());
        assertTrue(spans.get(0).isPlain());
        assertEquals("*not italic* `tick`", spans.get(0).text);
    }

    @Test
    public void unclosedBoldStaysLiteralUntilClosed() {
        List<MarkdownParser.Span> open =
                MarkdownParser.parseInline("still **streaming");
        assertEquals("still **streaming", plain(open));
        for (MarkdownParser.Span span : open) {
            assertFalse(span.bold);
        }
        List<MarkdownParser.Span> closed =
                MarkdownParser.parseInline("now **done**");
        assertEquals(2, closed.size());
        assertTrue(closed.get(1).bold);
        assertEquals("done", closed.get(1).text);
    }

    @Test
    public void unclosedCodeAndStrikeStayLiteral() {
        List<MarkdownParser.Span> code =
                MarkdownParser.parseInline("a `unclosed");
        assertEquals("a `unclosed", plain(code));
        assertFalse(code.get(0).code);
        List<MarkdownParser.Span> strike =
                MarkdownParser.parseInline("a ~~unclosed");
        assertEquals("a ~~unclosed", plain(strike));
        assertFalse(strike.get(0).strikethrough);
    }

    @Test
    public void snakeCaseUnderscoresAreNotItalic() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("use snake_case_name here");
        assertEquals(1, spans.size());
        assertTrue(spans.get(0).isPlain());
        assertEquals("use snake_case_name here", spans.get(0).text);
    }

    // --- Links -----------------------------------------------------------

    @Test
    public void linkCarriesUrlAndPlainLabel() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("see [the docs](https://example.com/a) now");
        assertEquals(3, spans.size());
        assertTrue(spans.get(1).isLink());
        assertEquals("the docs", spans.get(1).text);
        assertEquals("https://example.com/a", spans.get(1).url);
        assertNull(spans.get(0).url);
    }

    @Test
    public void boldLinkKeepsBoldFlagAndUrl() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("**[text](https://x.test)**");
        assertEquals(1, spans.size());
        assertTrue(spans.get(0).isLink());
        assertTrue(spans.get(0).bold);
        assertEquals("https://x.test", spans.get(0).url);
    }

    @Test
    public void angleAutolinkCarriesUrl() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("go <https://example.com> end");
        assertEquals(3, spans.size());
        assertTrue(spans.get(1).isLink());
        assertEquals("https://example.com", spans.get(1).url);
    }

    @Test
    public void incompleteLinkStaysLiteral() {
        List<MarkdownParser.Span> spans =
                MarkdownParser.parseInline("a [text](https://unclosed");
        assertEquals("a [text](https://unclosed", plain(spans));
        for (MarkdownParser.Span span : spans) {
            assertNull(span.url);
        }
    }

    // --- Headings --------------------------------------------------------

    @Test
    public void headingLevelsAndTrailingHashes() {
        MarkdownParser.Segment h1 = only("# Title");
        assertEquals(MarkdownParser.SegmentKind.HEADING, h1.kind);
        assertEquals(1, h1.headingLevel);
        assertEquals("Title", h1.text);

        MarkdownParser.Segment h3 = only("### Deep **bold** ##");
        assertEquals(3, h3.headingLevel);
        assertEquals("Deep bold", h3.text);
        assertTrue(h3.spans.get(1).bold);
        assertEquals("bold", h3.spans.get(1).text);
    }

    @Test
    public void hashWithoutSpaceIsNotHeading() {
        MarkdownParser.Segment segment = only("#hashtag text");
        assertEquals(MarkdownParser.SegmentKind.PARAGRAPH, segment.kind);
        assertEquals("#hashtag text", segment.text);
    }

    // --- Lists -----------------------------------------------------------

    @Test
    public void unorderedListItems() {
        List<MarkdownParser.Segment> segments =
                parse("- one\n- two **b**\n* three");
        assertEquals(3, segments.size());
        for (MarkdownParser.Segment segment : segments) {
            assertEquals(MarkdownParser.SegmentKind.LIST_ITEM, segment.kind);
            assertFalse(segment.ordered);
            assertFalse(segment.task);
        }
        assertEquals("one", segments.get(0).text);
        assertEquals("two b", segments.get(1).text);
        assertTrue(segments.get(1).spans.get(1).bold);
        assertEquals("three", segments.get(2).text);
    }

    @Test
    public void orderedListKeepsNumbers() {
        List<MarkdownParser.Segment> segments =
                parse("1. first\n2. second\n10) tenth");
        assertEquals(3, segments.size());
        assertTrue(segments.get(0).ordered);
        assertEquals(1, segments.get(0).number);
        assertEquals(2, segments.get(1).number);
        assertEquals(10, segments.get(2).number);
        assertEquals("tenth", segments.get(2).text);
    }

    @Test
    public void taskListCheckedStates() {
        List<MarkdownParser.Segment> segments =
                parse("- [ ] todo\n- [x] done\n- [X] also done");
        assertEquals(3, segments.size());
        assertTrue(segments.get(0).task);
        assertFalse(segments.get(0).checked);
        assertEquals("todo", segments.get(0).text);
        assertTrue(segments.get(1).task);
        assertTrue(segments.get(1).checked);
        assertEquals("done", segments.get(1).text);
        assertTrue(segments.get(2).checked);
    }

    @Test
    public void listContinuationLineJoinsItem() {
        List<MarkdownParser.Segment> segments =
                parse("- first part\n  continued here\n- next");
        assertEquals(2, segments.size());
        assertEquals("first part\ncontinued here", segments.get(0).text);
        assertEquals("next", segments.get(1).text);
    }

    // --- Blockquote / rule -----------------------------------------------

    @Test
    public void blockquoteConsecutiveLinesOneSegment() {
        MarkdownParser.Segment segment = only("> quoted **bold**\n> second line");
        assertEquals(MarkdownParser.SegmentKind.BLOCKQUOTE, segment.kind);
        assertEquals("quoted bold\nsecond line", segment.text);
        assertTrue(segment.spans.get(1).bold);
    }

    @Test
    public void horizontalRuleForms() {
        assertEquals(MarkdownParser.SegmentKind.HORIZONTAL_RULE,
                only("---").kind);
        assertEquals(MarkdownParser.SegmentKind.HORIZONTAL_RULE,
                only("***").kind);
        assertEquals(MarkdownParser.SegmentKind.HORIZONTAL_RULE,
                only("___").kind);
        assertEquals(MarkdownParser.SegmentKind.HORIZONTAL_RULE,
                only("- - -").kind);
    }

    // --- Tables ------------------------------------------------------------

    @Test
    public void tableSegmentationHeaderSeparatorRows() {
        MarkdownParser.Segment segment = only(
                "| Name | Count |\n| --- | ---: |\n| apple | 3 |\n| pear | 12 |");
        assertEquals(MarkdownParser.SegmentKind.TABLE, segment.kind);
        assertEquals(2, segment.headerCells.size());
        assertEquals("Name", plain(segment.headerCells.get(0)));
        assertEquals("Count", plain(segment.headerCells.get(1)));
        assertEquals(2, segment.rows.size());
        assertEquals("apple", plain(segment.rows.get(0).get(0)));
        assertEquals("3", plain(segment.rows.get(0).get(1)));
        assertEquals("pear", plain(segment.rows.get(1).get(0)));
        assertEquals("12", plain(segment.rows.get(1).get(1)));
        assertEquals("Name | Count\napple | 3\npear | 12", segment.plainText());
    }

    @Test
    public void tableRowMissingCellsPaddedAndInlineParsed() {
        MarkdownParser.Segment segment = only(
                "A | B\n-- | --\n**x** |");
        assertEquals(MarkdownParser.SegmentKind.TABLE, segment.kind);
        assertEquals(1, segment.rows.size());
        assertEquals(2, segment.rows.get(0).size());
        assertTrue(segment.rows.get(0).get(0).get(0).bold);
        assertEquals("x", plain(segment.rows.get(0).get(0)));
        assertEquals("", plain(segment.rows.get(0).get(1)));
    }

    @Test
    public void pipeTextWithoutSeparatorRowIsParagraph() {
        MarkdownParser.Segment segment = only("a | b\njust a continuation");
        assertEquals(MarkdownParser.SegmentKind.PARAGRAPH, segment.kind);
    }

    // --- Adjacent blocks / mixed message -----------------------------------

    @Test
    public void adjacentBlocksKeepOrder() {
        List<MarkdownParser.Segment> segments = parse(
                "# Head\n\nPara text.\n\n- item\n\n```\ncode\n```\n\n---\n\n> quote");
        assertEquals(6, segments.size());
        assertEquals(MarkdownParser.SegmentKind.HEADING, segments.get(0).kind);
        assertEquals(MarkdownParser.SegmentKind.PARAGRAPH, segments.get(1).kind);
        assertEquals(MarkdownParser.SegmentKind.LIST_ITEM, segments.get(2).kind);
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segments.get(3).kind);
        assertEquals(MarkdownParser.SegmentKind.HORIZONTAL_RULE, segments.get(4).kind);
        assertEquals(MarkdownParser.SegmentKind.BLOCKQUOTE, segments.get(5).kind);
    }

    @Test
    public void mixedRichMessageSegmentsInOrder() {
        List<MarkdownParser.Segment> segments = parse(
                "Here is **the plan**:\n\n"
                        + "1. run `build`\n"
                        + "2. check [logs](https://example.com/log)\n\n"
                        + "```sh\necho a-very-long-line-of-output-here\n```\n\n"
                        + "| Step | State |\n| --- | --- |\n| build | ok |");
        assertEquals(5, segments.size());
        assertEquals(MarkdownParser.SegmentKind.PARAGRAPH, segments.get(0).kind);
        assertTrue(segments.get(0).spans.get(1).bold);
        assertEquals(MarkdownParser.SegmentKind.LIST_ITEM, segments.get(1).kind);
        assertTrue(segments.get(1).ordered);
        assertTrue(segments.get(1).spans.get(1).code);
        assertEquals(MarkdownParser.SegmentKind.LIST_ITEM, segments.get(2).kind);
        assertEquals(2, segments.get(2).number);
        assertEquals(MarkdownParser.SegmentKind.CODE_BLOCK, segments.get(3).kind);
        assertEquals("sh", segments.get(3).language);
        assertEquals(MarkdownParser.SegmentKind.TABLE, segments.get(4).kind);
    }

    @Test
    public void paragraphStopsAtHeadingAndListWithoutBlankLine() {
        List<MarkdownParser.Segment> segments =
                parse("intro text\n# Head\n- item");
        assertEquals(3, segments.size());
        assertEquals("intro text", segments.get(0).text);
        assertEquals(MarkdownParser.SegmentKind.HEADING, segments.get(1).kind);
        assertEquals(MarkdownParser.SegmentKind.LIST_ITEM, segments.get(2).kind);
    }

    // --- Tolerance ---------------------------------------------------------

    @Test
    public void pathologicalRepeatedUnmatchedDelimitersParseLiterally() {
        // Repeated openers that never validly close (each candidate
        // closer is preceded by a space, or no ')' exists): every
        // opener must stay literal. Correctness only — the memo in
        // the parser keeps this linear instead of rescanning the
        // suffix per opener, which the suite timeout would catch.
        StringBuilder bold = new StringBuilder();
        for (int i = 0; i < 5000; i++) bold.append("**x ");
        MarkdownParser.Segment boldSegment = only(bold.toString());
        assertEquals(MarkdownParser.SegmentKind.PARAGRAPH, boldSegment.kind);
        assertEquals(bold.toString().trim(), boldSegment.text);
        for (MarkdownParser.Span span : boldSegment.spans) {
            assertTrue(span.isPlain());
        }

        StringBuilder strike = new StringBuilder();
        for (int i = 0; i < 3000; i++) strike.append("~~x ");
        List<MarkdownParser.Span> strikeSpans =
                MarkdownParser.parseInline(strike.toString());
        assertEquals(strike.toString(), plain(strikeSpans));
        for (MarkdownParser.Span span : strikeSpans) {
            assertFalse(span.strikethrough);
        }

        StringBuilder links = new StringBuilder();
        for (int i = 0; i < 2000; i++) links.append("[a](x ");
        List<MarkdownParser.Span> linkSpans =
                MarkdownParser.parseInline(links.toString());
        assertEquals(links.toString(), plain(linkSpans));
        for (MarkdownParser.Span span : linkSpans) {
            assertNull(span.url);
        }
    }

    @Test
    public void malformedInputsNeverThrow() {
        String[] junk = {
            "`", "``", "**", "*", "~~", "[", "[x](", "[]()", "``x`",
            "***x**", "****", "```", "#", ">", "- [", "1.", "|", "|\n|",
            "\\", "\\\\*", "_", "__x_", "[a](<b)", "a ** b ** c",
            "2 * 3 * 4", "- ", "9999999999. big", ">only"
        };
        for (String input : junk) {
            List<MarkdownParser.Segment> segments = parse(input);
            assertNotNull("parse threw/returned null for: " + input, segments);
            assertNotNull(MarkdownParser.parseInline(input));
        }
    }

    @Test
    public void equalityIsByValueForRenderCaching() {
        assertEquals(parse("a **b**\n\n- item"), parse("a **b**\n\n- item"));
        assertEquals(parse("a **b**").hashCode(), parse("a **b**").hashCode());
        assertFalse(parse("a **b**").equals(parse("a *b*")));
    }
}
