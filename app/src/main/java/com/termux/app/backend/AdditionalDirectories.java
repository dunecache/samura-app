package com.termux.app.backend;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Validation/normalization for per-session additional directory grants
 * (#26), mirroring the agent's own {@code ACPDirectories.parse} rules
 * plus client-side existence checks: every grant must be an absolute
 * path with no {@code *}/{@code ?} wildcards (permission resources treat
 * them as globs, so a wildcard grant could silently widen access) that
 * names an existing directory. Grants are canonicalized (symlinks and
 * {@code .}/{@code ..} resolved, matching how the agent compares roots),
 * deduplicated in first-seen order, and the session's own cwd is dropped
 * (the agent filters it too — it is already the session root).
 *
 * <p>Pure {@code java.io} logic, no Android dependencies. Any invalid
 * entry rejects the whole set with a readable error — a grant list is
 * never partially applied.
 */
public final class AdditionalDirectories {

    /** Validation outcome: normalized grants on success, or a readable
     *  error naming the offending entry (grants then empty). */
    public static final class Result {
        public final List<String> directories;
        public final String error;

        private Result(List<String> directories, String error) {
            this.directories = directories;
            this.error = error;
        }

        public boolean isOk() {
            return error == null;
        }
    }

    private AdditionalDirectories() {
    }

    /** Validates {@code requested} against the session root {@code cwd}. */
    public static Result validate(List<String> requested, String cwd) {
        List<String> out = new ArrayList<>();
        if (requested == null || requested.isEmpty()) {
            return new Result(Collections.<String>emptyList(), null);
        }
        String canonicalCwd = canonical(cwd);
        for (String raw : requested) {
            String path = raw == null ? "" : raw.trim();
            if (path.isEmpty()) {
                return new Result(Collections.<String>emptyList(),
                        "Additional directory is empty");
            }
            if (path.indexOf('*') >= 0 || path.indexOf('?') >= 0) {
                return new Result(Collections.<String>emptyList(),
                        "Additional directory must not contain wildcards: "
                                + path);
            }
            File file = new File(path);
            if (!file.isAbsolute()) {
                return new Result(Collections.<String>emptyList(),
                        "Additional directory must be an absolute path: "
                                + path);
            }
            String canonical = canonical(path);
            File canonicalFile = new File(canonical);
            if (!canonicalFile.exists()) {
                return new Result(Collections.<String>emptyList(),
                        "Additional directory does not exist: " + path);
            }
            if (!canonicalFile.isDirectory()) {
                return new Result(Collections.<String>emptyList(),
                        "Additional directory is not a directory: " + path);
            }
            if (canonical.equals(canonicalCwd)) continue;
            if (!out.contains(canonical)) out.add(canonical);
        }
        return new Result(Collections.unmodifiableList(out), null);
    }

    private static String canonical(String path) {
        if (path == null || path.isEmpty()) return "";
        try {
            return new File(path).getCanonicalPath();
        } catch (IOException e) {
            return new File(path).getAbsolutePath();
        }
    }
}
