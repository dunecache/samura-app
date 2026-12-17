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
}
