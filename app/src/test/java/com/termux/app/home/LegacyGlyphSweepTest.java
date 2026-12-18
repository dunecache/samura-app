package com.termux.app.home;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** Guards that the product UI uses the vector icon set rather than
 *  Unicode glyphs standing in for icons. */
public class LegacyGlyphSweepTest {

    private static String homeActivitySource() throws Exception {
        String rel = "src/main/java/com/termux/app/HomeActivity.java";
        File file = new File(rel);
        if (!file.isFile()) file = new File("app/" + rel);
        assertTrue("HomeActivity.java source not found from "
            + new File(".").getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    private static String layoutXml() throws Exception {
        String rel = "src/main/res/layout/activity_home.xml";
        File file = new File(rel);
        if (!file.isFile()) file = new File("app/" + rel);
        assertTrue("activity_home.xml not found from "
            + new File(".").getAbsolutePath(), file.isFile());
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void noChevronGlyphsInHomeActivity() throws Exception {
        String source = homeActivitySource();
        assertFalse("collapsed chevron escape remains",
            source.contains("\\u203a"));
        assertFalse("expanded chevron escape remains",
            source.contains("\\u2304"));
        assertFalse("collapsed chevron char remains",
            source.contains("\u203a"));
        assertFalse("expanded chevron char remains",
            source.contains("\u2304"));
    }

    /** Key legends in the shortcut keys row are text, not icons. */
    private static String withoutKeyRowLegends(String source) {
        StringBuilder kept = new StringBuilder();
        for (String line : source.split("\n", -1)) {
            if (!line.contains("makeKeyRow(")) kept.append(line).append('\n');
        }
        return kept.toString();
    }

    @Test
    public void noLegacyIconGlyphsInProductUi() throws Exception {
        String source = withoutKeyRowLegends(homeActivitySource());
        String[] escapes = {
            "\\u2261", "\\u25a0", "\\u2191", "\\u2606", "\\u2605",
            "\\u203a", "\\u2304", "\\u25cf", "\\u2193"
        };
        for (String escape : escapes) {
            assertFalse(escape + " remains in HomeActivity", source.contains(escape));
        }
        String[] chars = {"\u2261", "\u25a0", "\u2191", "\u2606", "\u2605",
            "\u203a", "\u2304", "\u25cf", "\u2193"};
        for (String ch : chars) {
            assertFalse(ch + " remains in HomeActivity", source.contains(ch));
            assertFalse(ch + " remains in activity_home", layoutXml().contains(ch));
        }
    }

    @Test
    public void errorDetailsToggleKeepsAccessibleLabelAndState() throws Exception {
        String source = homeActivitySource();
        assertTrue("Details toggle must set a content description",
            source.contains("holder.errorDetailsToggle.setContentDescription("));
        assertTrue("Details toggle must describe expanded state",
            source.contains("\"Details, expanded\""));
        assertTrue("Details toggle must describe collapsed state",
            source.contains("\"Details, collapsed\""));
        assertTrue("Decorative chevron must be hidden from accessibility",
            source.contains("detailsChevron.setImportantForAccessibility(")
                && source.contains("IMPORTANT_FOR_ACCESSIBILITY_NO"));
    }
}
