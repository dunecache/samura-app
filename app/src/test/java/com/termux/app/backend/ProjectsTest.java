package com.termux.app.backend;

import org.junit.Test;
import java.io.File;
import java.nio.file.Files;
import java.util.List;
import static org.junit.Assert.*;

public class ProjectsTest {
    private static File tmpRoot() {
        File root = new File("/tmp/sam-projects-test-" + System.nanoTime());
        assertTrue(root.mkdirs());
        return root;
    }
    private static void deleteTree(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    @Test public void listHomeFirstSkipsHiddenAndFilesAndSorts() throws Exception {
        File root = tmpRoot();
        try {
            File home = new File(root, "home"); assertTrue(home.mkdirs());
            File projects = new File(root, "projects"); assertTrue(projects.mkdirs());
            assertTrue(new File(projects, "zeta").mkdirs());
            assertTrue(new File(projects, "Alpha").mkdirs());
            assertTrue(new File(projects, "beta").mkdirs());
            assertTrue(new File(projects, ".git").mkdirs());
            assertTrue(new File(projects, "notes.txt").createNewFile());
            List<Projects.Entry> entries = Projects.list(home, projects);
            assertEquals(4, entries.size());
            assertEquals("Home", entries.get(0).name);
            assertEquals(home.getAbsolutePath(), entries.get(0).path);
            assertTrue(entries.get(0).home);
            assertEquals("Alpha", entries.get(1).name);
            assertEquals("beta", entries.get(2).name);
            assertEquals("zeta", entries.get(3).name);
            assertFalse(entries.get(1).home);
        } finally { deleteTree(root); }
    }

    @Test public void listMissingRootReturnsHomeOnly() {
        File root = tmpRoot();
        try {
            File home = new File(root, "home"); assertTrue(home.mkdirs());
            List<Projects.Entry> entries = Projects.list(home, new File(root, "nope"));
            assertEquals(1, entries.size());
            assertEquals("Home", entries.get(0).name);
        } finally { deleteTree(root); }
    }

    @Test public void shortNameAndIsHomeNormalizeTrailingSlash() {
        String home = "/data/data/dev.samura/files/home";
        File homeDir = new File(home);
        assertEquals("Home", Projects.shortName(home, home));
        assertEquals("Home", Projects.shortName(home + "/", home));
        assertEquals("Home", Projects.shortName(null, home));
        assertEquals("Home", Projects.shortName("", home));
        assertEquals("samura", Projects.shortName(home + "/projects/samura", home));
        assertEquals("samura", Projects.shortName(home + "/projects/samura/", home));
        assertTrue(Projects.isHome(home + "/", homeDir));
        assertTrue(Projects.isHome(home, homeDir));
        assertFalse(Projects.isHome(null, homeDir));
        assertFalse(Projects.isHome("/tmp/x", homeDir));
    }

    @Test public void isSelectableRulesAndSymlink() throws Exception {
        File root = tmpRoot();
        try {
            File home = new File(root, "home"); assertTrue(home.mkdirs());
            File projects = new File(root, "projects"); assertTrue(projects.mkdirs());
            File api = new File(projects, "api"); assertTrue(api.mkdirs());
            File nested = new File(api, "sub"); assertTrue(nested.mkdirs());
            File hidden = new File(projects, ".secret"); assertTrue(hidden.mkdirs());
            File outside = new File(root, "outside"); assertTrue(outside.mkdirs());
            File file = new File(projects, "file.txt"); assertTrue(file.createNewFile());
            File link = new File(projects, "linked");
            Files.createSymbolicLink(link.toPath(), api.toPath());

            assertTrue(Projects.isSelectable(home.getAbsolutePath(), home, projects));
            assertTrue(Projects.isSelectable(api.getAbsolutePath(), home, projects));
            assertTrue(Projects.isSelectable(link.getAbsolutePath(), home, projects));
            assertFalse(Projects.isSelectable(nested.getAbsolutePath(), home, projects));
            assertFalse(Projects.isSelectable(hidden.getAbsolutePath(), home, projects));
            assertFalse(Projects.isSelectable(outside.getAbsolutePath(), home, projects));
            assertFalse(Projects.isSelectable(file.getAbsolutePath(), home, projects));
            assertFalse(Projects.isSelectable(null, home, projects));
        } finally { deleteTree(root); }
    }

    @Test public void isUsableRejectsFileAndMissing() throws Exception {
        File root = tmpRoot();
        try {
            File dir = new File(root, "d"); assertTrue(dir.mkdirs());
            File f = new File(root, "f"); assertTrue(f.createNewFile());
            assertTrue(Projects.isUsable(dir));
            assertFalse(Projects.isUsable(f));
            assertFalse(Projects.isUsable(new File(root, "missing")));
            assertFalse(Projects.isUsable(null));
        } finally { deleteTree(root); }
    }

    @Test public void isValidNameMatrix() {
        assertTrue(Projects.isValidName("api"));
        assertTrue(Projects.isValidName("my project"));
        assertTrue(Projects.isValidName("  spaced  "));
        assertFalse(Projects.isValidName(""));
        assertFalse(Projects.isValidName("   "));
        assertFalse(Projects.isValidName(null));
        assertFalse(Projects.isValidName("."));
        assertFalse(Projects.isValidName(".."));
        assertFalse(Projects.isValidName("a/b"));
        assertFalse(Projects.isValidName("a\\b"));
        assertFalse(Projects.isValidName("bad\u0000name"));
        StringBuilder tooLong = new StringBuilder();
        for (int i = 0; i < 65; i++) tooLong.append('x');
        assertFalse(Projects.isValidName(tooLong.toString()));
    }

    @Test public void rootForUsesProjectsSegment() {
        File home = new File("/data/data/dev.samura/files/home");
        assertEquals("/data/data/dev.samura/files/home/projects",
                Projects.rootFor(home).getPath());
    }

    @Test public void renameTargetRulesAndRewriteCwd() throws Exception {
        File root = new File("/tmp/sam-rename-test-" + System.nanoTime());
        try {
            File home = new File(root, "home");
            File projects = new File(home, "projects");
            File api = new File(projects, "api");
            File web = new File(projects, "web");
            assertTrue(api.mkdirs());
            assertTrue(web.mkdirs());
            String apiPath = api.getAbsolutePath();

            // Self-name resolves to the same directory (no-op rename).
            assertEquals(apiPath, Projects.renameTarget(apiPath, "api").getPath());
            assertEquals(new File(projects, "admin").getAbsolutePath(),
                    Projects.renameTarget(apiPath, "admin").getPath());
            assertNull(Projects.renameTarget(apiPath, ""));
            assertNull(Projects.renameTarget(apiPath, ".."));
            assertNull(Projects.renameTarget(apiPath, "a/b"));
            assertNull(Projects.renameTarget(null, "api"));
            // A sibling that already exists blocks the rename (no
            // overwrite).
            assertNull(Projects.renameTarget(apiPath, "web"));

            String webPath = web.getAbsolutePath();
            assertEquals(webPath, Projects.rewriteCwd(apiPath, apiPath, webPath));
            assertEquals(webPath + "/src",
                    Projects.rewriteCwd(apiPath + "/src", apiPath, webPath));
            assertEquals(home.getAbsolutePath(),
                    Projects.rewriteCwd(home.getAbsolutePath(), apiPath, webPath));
            assertEquals(apiPath, Projects.rewriteCwd(null, apiPath, webPath));
            assertEquals(webPath + "/deep/nest",
                    Projects.rewriteCwd(apiPath + "/deep/nest/", apiPath, webPath));
        } finally { deleteTree(root); }
    }

    @Test public void isInsideMatrix() {
        String root2 = "/data/data/dev.samura/files/home/projects";
        String api2 = root2 + "/api";
        assertTrue(Projects.isInside(api2, api2));
        assertTrue(Projects.isInside(api2 + "/", api2));
        assertTrue(Projects.isInside(api2 + "/src", api2));
        assertFalse(Projects.isInside(root2 + "/web", api2));
        assertFalse(Projects.isInside(null, api2));
        assertFalse(Projects.isInside(api2, ""));
        assertFalse(Projects.isInside("/data/data/dev.samura/files/home/projectsxy",
                api2));
    }

    @Test public void resolveCases() throws Exception {
        File root = tmpRoot();
        try {
            File home = new File(root, "home"); assertTrue(home.mkdirs());
            File projects = new File(root, "projects"); assertTrue(projects.mkdirs());
            File api = new File(projects, "api"); assertTrue(api.mkdirs());

            Projects.Resolution ok = Projects.resolve(api.getAbsolutePath(), home, projects);
            assertEquals(api.getAbsolutePath(), ok.path);
            assertFalse(ok.fellBack);

            Projects.Resolution missing = Projects.resolve(
                    new File(projects, "gone").getAbsolutePath(), home, projects);
            assertEquals(home.getAbsolutePath(), missing.path);
            assertTrue(missing.fellBack);

            Projects.Resolution empty = Projects.resolve(null, home, projects);
            assertEquals(home.getAbsolutePath(), empty.path);
            assertFalse(empty.fellBack);
            assertFalse(Projects.resolve("", home, projects).fellBack);
        } finally { deleteTree(root); }
    }
}
