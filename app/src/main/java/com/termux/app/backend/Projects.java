package com.termux.app.backend;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Pure helpers for the project directory chooser: listing candidate
 * directories and validating stored selections.
 *
 * <p>Never throws: null, unreadable, or malformed inputs degrade to the home
 * directory or an empty result.
 */
public final class Projects {

    /** Directory under app-home that holds projects (#31/#32). */
    public static final String ROOT_NAME = "projects";

    /** The projects root for a home directory. */
    public static File rootFor(File homeDir) {
        return new File(homeDir, ROOT_NAME);
    }

    /** The projects root path for a home path (trailing slash trimmed);
     *  empty when {@code homePath} is null/empty. */
    public static String rootForPath(String homePath) {
        if (homePath == null || homePath.isEmpty()) return "";
        return trimTrailingSlash(homePath) + "/" + ROOT_NAME;
    }

    /**
     * True when {@code cwd} is {@code projectPath} itself or inside it
     * (trailing slashes normalized on both sides).
     */
    public static boolean isInside(String cwd, String projectPath) {
        if (cwd == null || cwd.isEmpty() || projectPath == null
                || projectPath.isEmpty()) return false;
        String dir = trimTrailingSlash(projectPath);
        String path = trimTrailingSlash(cwd);
        return path.equals(dir) || path.startsWith(dir + "/");
    }

    /**
     * The directory a rename (#34) would produce, or null when the rename
     * is not allowed: invalid name (same rules as #32) or a target that
     * collides with an existing sibling other than the project itself.
     * Existing entries are never overwritten.
     */
    public static File renameTarget(String oldPath, String newName) {
        if (oldPath == null || oldPath.isEmpty()) return null;
        if (!isValidName(newName)) return null;
        File old = new File(oldPath);
        File parent = old.getParentFile();
        if (parent == null) return null;
        File target = new File(parent, newName.trim());
        if (target.exists() && !target.getAbsolutePath().equals(
                old.getAbsolutePath())) {
            return null; // collision with an existing sibling
        }
        return target;
    }

    /** Maps a cwd under {@code oldPath} to the same subpath under
     *  {@code newPath} (#34 rename keeps sessions grouped); unchanged
     *  when the cwd is not inside the old directory. */
    public static String rewriteCwd(String cwd, String oldPath, String newPath) {
        if (cwd == null || cwd.isEmpty() || oldPath == null || oldPath.isEmpty()
                || newPath == null || newPath.isEmpty()) return cwd;
        if (!isInside(cwd, oldPath)) return cwd;
        String dir = trimTrailingSlash(oldPath);
        String target = trimTrailingSlash(newPath);
        String path = trimTrailingSlash(cwd);
        if (path.equals(dir)) return target;
        if (!path.startsWith(dir + "/")) return cwd;
        return target + path.substring(dir.length());
    }

    /**
     * True for a name that can safely become one directory segment under
     * the projects root (#32): trimmed non-empty, at most 64 chars, no
     * separators or NUL/control characters, not "." or "..".
     */
    public static boolean isValidName(String name) {
        if (name == null) return false;
        String trimmed = name.trim();
        if (trimmed.isEmpty() || trimmed.length() > 64) return false;
        if (".".equals(trimmed) || "..".equals(trimmed)) return false;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c == '/' || c == '\\' || c < 0x20 || c == 0x7f) return false;
        }
        return true;
    }

    public static final class Entry {
        public final String path;
        public final String name;
        public final boolean home;

        public Entry(String path, String name, boolean home) {
            this.path = path;
            this.name = name;
            this.home = home;
        }
    }

    public static final class Resolution {
        public final String path;
        public final boolean fellBack;

        public Resolution(String path, boolean fellBack) {
            this.path = path;
            this.fellBack = fellBack;
        }
    }

    private Projects() {
    }

    /**
     * Home entry first, followed by immediate non-hidden usable child
     * directories of {@code projectsRoot} sorted case-insensitively by name.
     */
    public static List<Entry> list(File homeDir, File projectsRoot) {
        List<Entry> entries = new ArrayList<>();
        String homePath = "";
        try {
            if (homeDir != null) homePath = homeDir.getAbsolutePath();
        } catch (SecurityException ignored) {
            homePath = "";
        }
        entries.add(new Entry(homePath, "Home", true));

        if (projectsRoot == null) return entries;
        File[] children;
        try {
            children = projectsRoot.listFiles();
        } catch (SecurityException ignored) {
            children = null;
        }
        if (children == null) return entries;

        List<Entry> projects = new ArrayList<>();
        for (File child : children) {
            if (child == null) continue;
            String name = child.getName();
            if (name == null || name.startsWith(".")) continue;
            if (!isUsable(child)) continue;
            String path;
            try {
                path = child.getAbsolutePath();
            } catch (SecurityException ignored) {
                continue;
            }
            projects.add(new Entry(path, name, false));
        }
        Collections.sort(projects, new Comparator<Entry>() {
            @Override public int compare(Entry a, Entry b) {
                int byIgnoreCase = a.name.compareToIgnoreCase(b.name);
                if (byIgnoreCase != 0) return byIgnoreCase;
                return a.name.compareTo(b.name);
            }
        });
        entries.addAll(projects);
        return entries;
    }

    /** "Home" when null/empty or equal to {@code homePath} after trimming
     *  trailing slashes, otherwise the last path segment. */
    public static String shortName(String path, String homePath) {
        if (path == null || path.isEmpty()) return "Home";
        String trimmedPath = trimTrailingSlash(path);
        String trimmedHome = trimTrailingSlash(homePath);
        if (trimmedPath.equals(trimmedHome)) return "Home";
        int slash = trimmedPath.lastIndexOf('/');
        if (slash < 0) return trimmedPath;
        return trimmedPath.substring(slash + 1);
    }

    /** True iff normalized {@code path} equals normalized {@code homeDir}. */
    public static boolean isHome(String path, File homeDir) {
        if (path == null || path.isEmpty() || homeDir == null) return false;
        try {
            String candidate = trimTrailingSlash(new File(path).getAbsolutePath());
            String home = trimTrailingSlash(homeDir.getAbsolutePath());
            return candidate.equals(home);
        } catch (SecurityException ignored) {
            return false;
        }
    }

    /** Non-null readable and executable directory. */
    public static boolean isUsable(File dir) {
        if (dir == null) return false;
        try {
            return dir.isDirectory() && dir.canRead() && dir.canExecute();
        } catch (SecurityException ignored) {
            return false;
        }
    }

    /** True iff {@code path} is the home directory or a direct non-hidden
     *  usable child of {@code projectsRoot}. */
    public static boolean isSelectable(String path, File homeDir, File projectsRoot) {
        if (isHome(path, homeDir)) return true;
        if (path == null || path.isEmpty() || projectsRoot == null) return false;
        try {
            File candidate = new File(path);
            String candidateAbs = trimTrailingSlash(candidate.getAbsolutePath());
            String rootAbs = projectsRoot.getAbsolutePath();
            if (!rootAbs.equals(candidate.getParent())) return false;
            if (!isUsable(candidate)) return false;
            File[] children = projectsRoot.listFiles();
            if (children == null) return false;
            for (File child : children) {
                if (child == null) continue;
                String name = child.getName();
                if (name == null || name.startsWith(".")) continue;
                if (!isUsable(child)) continue;
                if (candidateAbs.equals(trimTrailingSlash(child.getAbsolutePath()))) {
                    return true;
                }
            }
            return false;
        } catch (SecurityException ignored) {
            return false;
        }
    }

    /** Returns {@code storedPath} when selectable; otherwise home with
     *  {@code fellBack=true}. Null/empty stored path resolves to home without
     *  a fallback. */
    public static Resolution resolve(String storedPath, File homeDir, File projectsRoot) {
        String homePath = "";
        try {
            if (homeDir != null) homePath = homeDir.getAbsolutePath();
        } catch (SecurityException ignored) {
            homePath = "";
        }
        if (storedPath == null || storedPath.isEmpty()) {
            return new Resolution(homePath, false);
        }
        if (isSelectable(storedPath, homeDir, projectsRoot)) {
            return new Resolution(storedPath, false);
        }
        return new Resolution(homePath, true);
    }

    private static String trimTrailingSlash(String path) {
        if (path == null || path.isEmpty()) return "/";
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }
}
