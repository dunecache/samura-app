package com.termux.app.backend;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Ignore;
import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;

/**
 * {@link AdditionalDirectories} (#26): absolute/existing/directory
 * enforcement, wildcard refusal, cwd exclusion, canonical dedup.
 * Real temp directories stand in for granted paths.
 */
@Ignore("CI bisect probe B")
public class AdditionalDirectoriesTest {

    @Test
    public void emptyIsOk() {
        AdditionalDirectories.Result result =
                AdditionalDirectories.validate(null, "/no/such/cwd");
        assertTrue(result.isOk());
        assertTrue(result.directories.isEmpty());
        assertNull(result.error);
    }

    @Test
    public void validDirectoryCanonicalized() throws Exception {
        File dir = Files.createTempDirectory("samura-dirs").toFile();
        String messy = dir.getPath() + "/.";
        AdditionalDirectories.Result result = AdditionalDirectories.validate(
                Collections.singletonList(messy), "/unrelated/cwd");
        assertTrue(result.isOk());
        assertEquals(Collections.singletonList(dir.getCanonicalPath()),
                result.directories);
    }

    @Test
    public void relativePathRejected() {
        AdditionalDirectories.Result result = AdditionalDirectories.validate(
                Collections.singletonList("relative/dir"), "/work");
        assertFalse(result.isOk());
        assertTrue(result.error.contains("absolute"));
        assertTrue(result.directories.isEmpty());
    }

    @Test
    public void nonexistentPathRejected() {
        AdditionalDirectories.Result result = AdditionalDirectories.validate(
                Collections.singletonList("/no/such/path/here"), "/work");
        assertFalse(result.isOk());
        assertTrue(result.error.contains("does not exist"));
    }

    @Test
    public void fileRejected() throws Exception {
        File file = File.createTempFile("samura-dirs-file", ".txt");
        AdditionalDirectories.Result result = AdditionalDirectories.validate(
                Collections.singletonList(file.getCanonicalPath()), "/work");
        assertFalse(result.isOk());
        assertTrue(result.error.contains("not a directory"));
    }

    @Test
    public void wildcardsRejected() {
        assertFalse(AdditionalDirectories.validate(
                Collections.singletonList("/data/*"), "/work").isOk());
        assertEquals("Additional directory must not contain wildcards: /data/*",
                AdditionalDirectories.validate(
                        Collections.singletonList("/data/*"), "/work").error);
        assertFalse(AdditionalDirectories.validate(
                Collections.singletonList("/data/?.txt"), "/work").isOk());
    }

    @Test
    public void cwdItselfDroppedSilently() throws Exception {
        File cwd = Files.createTempDirectory("samura-cwd").toFile();
        AdditionalDirectories.Result result = AdditionalDirectories.validate(
                Collections.singletonList(cwd.getPath() + "/"), cwd.getPath());
        assertTrue(result.isOk());
        assertTrue(result.directories.isEmpty());
    }

    @Test
    public void duplicatesDedupedInOrder() throws Exception {
        File a = Files.createTempDirectory("samura-a").toFile();
        File b = Files.createTempDirectory("samura-b").toFile();
        AdditionalDirectories.Result result = AdditionalDirectories.validate(
                Arrays.asList(a.getPath(), b.getPath(), a.getPath() + "/."),
                "/unrelated");
        assertTrue(result.isOk());
        assertEquals(Arrays.asList(a.getCanonicalPath(), b.getCanonicalPath()),
                result.directories);
    }

    @Test
    public void oneBadEntryRejectsWholeSet() throws Exception {
        File ok = Files.createTempDirectory("samura-ok").toFile();
        AdditionalDirectories.Result result = AdditionalDirectories.validate(
                Arrays.asList(ok.getPath(), "relative"), "/work");
        assertFalse(result.isOk());
        assertTrue("never partially widened", result.directories.isEmpty());
    }
}
