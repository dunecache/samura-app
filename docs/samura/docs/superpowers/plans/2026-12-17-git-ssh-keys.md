# Git over SSH Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Let git inside Samura authenticate over SSH by shipping `openssh` in the bootstrap, managing `~/.ssh` keys in app-private storage, and exposing generate/import/delete/copy in a quiet sessions-sheet UI.

**Architecture:** Two repos change. `samura-packages` seeds `openssh` and publishes `bootstrap-dev.samura-2`; `samura-app` pins that bootstrap, adds pure `SshKeys` helpers plus a `SshKeygenProcess` adapter over the bundled `ssh-keygen`, exposes synchronous service methods, and adds an SSH keys sheet to the home sessions sheet. The private key never leaves app-private `$HOME/.ssh`.

**Tech Stack:** Java 8 Android Views (no Compose, no new deps), JUnit 4 JVM tests, bash + GitHub Actions for the bootstrap.

**Spec:** `docs/superpowers/specs/2026-12-17-git-ssh-keys-design.md`

## Global Constraints

- App source level is Java 8: no `var`, switch expressions, or `String.repeat`.
- No new Gradle dependencies, no Compose; plain `LinearLayout`/`TextView`/`EditText` and existing `BottomSheetDialog`.
- Use Quiet Terminal tokens (`mInkColor`, `mMuteColor`, `mBgColor`, `mLeafColor`) and helpers `makeText`, `dp`, `selectableRowDrawable`, `R.drawable.home_send_background`; touch targets >= 44dp.
- `SshKeys` is pure Java (no Android imports) so JVM unit tests cover policy.
- Private key is never logged, never displayed after import, and never committed.
- Import v1 accepts unencrypted OpenSSH private keys only; validation is `ssh-keygen -y`.
- Bootstrap release tag is `bootstrap-dev.samura-2`; seed package is `openssh`; audit requires `bin/ssh` and `bin/ssh-keygen`.
- Builds and unit tests run in CI only (no local Gradle). Push the feature branch and watch the workflow.
- Worktrees (local-only branches):
  - App: `/data/data/com.termux/files/home/projects/samura/.superpowers/worktrees/git-ssh-keys`, branch `feature/git-ssh-keys-v2` (base `d7fff4f`). Repo root contains `app/` module; paths below are worktree-relative.
  - Packages: `/data/data/com.termux/files/home/projects/samura/.superpowers/worktrees/git-ssh-keys-packages`, branch `feature/git-ssh-keys-v2` (base `6215d40`).
- Parent repo (`/data/data/com.termux/files/home/projects/samura`) holds `docs/`; commit only the spec and plan there, never spike fixtures.

## Review Focus

Five inputs the spec implies but no requirement spells out; each has a test in the owning task:

1. Existing user lines in `~/.ssh/config` -> merge preserves them and leaves exactly one marked block (`mergeConfigPreservesUserLines`, Task 4).
2. Generate tapped when `id_samura` already exists -> refuses without running `ssh-keygen` or overwriting (`generateRefusesWhenKeyExists`, Task 5).
3. Import of malformed or passphrase-protected key -> readable error, existing key untouched, temp file removed (`importLeavesExistingKeyUntouchedOnFailure` + `importRejectsInvalidKeyAndLeavesNoTemp`, Task 5).
4. Private key present but `.pub` missing -> status is present, public key is empty, Copy is disabled (`statusPresentWithEmptyPublicKey`, Task 4).
5. Delete with no key or no config -> succeeds quietly, no crash (`deleteOnEmptyHomeSucceeds`, Task 4).

---

## Task 1: Seed `openssh` and extend the bootstrap audit

**Files:**
- Modify: `scripts/build-bootstraps.sh` (seed list around lines 465-485)
- Modify: `.github/workflows/build-bootstrap-opencode.yml:66` (required files)
- Worktree: `git-ssh-keys-packages`

**Interfaces:**
- Produces: bootstrap archive containing `bin/ssh` and `bin/ssh-keygen`; audit fails if either is missing.

- [ ] **Step 1: Add the seed package**

In `scripts/build-bootstraps.sh`, immediately after `PACKAGES+=("git")` add:

```bash
PACKAGES+=("openssh")
```

Do not add transitive deps (`krb5`, `ldns`, `libedit`, `openssh-sftp-server`, `openssl`, `termux-auth`, `zlib`); the seed closure pulls them.

- [ ] **Step 2: Require the SSH binaries in the audit**

In `.github/workflows/build-bootstrap-opencode.yml`, add `bin/ssh bin/ssh-keygen` to the required-files `for f in ...` list at line 66. Keep the existing forbidden checks (`bin/termux-info`, `bin/python3`, `bin/apt`) unchanged.

- [ ] **Step 3: Verify the release-note seed count**

The seed array currently has 20 entries; adding `openssh` makes 21, which matches the existing release note `aarch64, 21 seeds`. No text change is needed; confirm the note still says `21 seeds` after Step 2.

- [ ] **Step 4: Verify the edits**

Run from the packages worktree:

```bash
grep -n 'openssh' scripts/build-bootstraps.sh
grep -n 'bin/ssh' .github/workflows/build-bootstrap-opencode.yml
```

Expected: `openssh` appears in the seed array; `bin/ssh bin/ssh-keygen` appears in the required list.

- [ ] **Step 5: Commit**

```bash
git add scripts/build-bootstraps.sh .github/workflows/build-bootstrap-opencode.yml
git commit -m "feat(bootstrap): seed openssh for git over SSH"
```

---

## Task 2: Publish `bootstrap-dev.samura-2` and merge packages

**Files:** none (release operation)
**Worktree:** `git-ssh-keys-packages`

**Interfaces:**
- Consumes: Task 1 commit on `feature/git-ssh-keys-v2`.
- Produces: GitHub release `bootstrap-dev.samura-2` with `bootstrap-aarch64.zip` and `SHA256SUMS`; checksum for Task 3.

- [ ] **Step 1: Push the packages feature branch**

```bash
git push -u origin feature/git-ssh-keys-v2
```

- [ ] **Step 2: Dispatch the manual bootstrap workflow**

```bash
gh workflow run build-bootstrap-opencode.yml \
  --repo dunecache/samura-packages \
  --ref feature/git-ssh-keys-v2 \
  -f release_tag=bootstrap-dev.samura-2
```

- [ ] **Step 3: Watch the run**

```bash
gh run list --repo dunecache/samura-packages --workflow build-bootstrap-opencode.yml --limit 3
gh run watch <run-id> --repo dunecache/samura-packages
```

Expected: the audit step prints `bootstrap-aarch64.zip audit passed`; the run succeeds.

- [ ] **Step 4: Verify the release artifact**

```bash
mkdir -p /data/data/com.termux/files/usr/tmp/opencode/bootstrap-2
gh release download bootstrap-dev.samura-2 --repo dunecache/samura-packages \
  --pattern bootstrap-aarch64.zip --pattern SHA256SUMS \
  --dir /data/data/com.termux/files/usr/tmp/opencode/bootstrap-2
unzip -l /data/data/com.termux/files/usr/tmp/opencode/bootstrap-2/bootstrap-aarch64.zip | grep -E 'bin/ssh($| )|bin/ssh-keygen'
cat /data/data/com.termux/files/usr/tmp/opencode/bootstrap-2/SHA256SUMS
```

Expected: both `bin/ssh` and `bin/ssh-keygen` are listed; record the 64-hex checksum for Task 3.

- [ ] **Step 5: Merge packages to master**

Open a PR and squash-merge (keep the local branch checked out in the worktree):

```bash
gh pr create --repo dunecache/samura-packages --base master --head feature/git-ssh-keys-v2 \
  --title "Seed openssh for git over SSH" \
  --body "Adds openssh to the bootstrap seed and requires bin/ssh and bin/ssh-keygen in the audit. Bootstrap-dev.samura-2 built from this branch."
gh pr merge --repo dunecache/samura-packages --squash <pr-number>
```

Expected: master contains the Task 1 commit.

---

## Task 3: Pin `bootstrap-dev.samura-2` in the app

**Files:**
- Modify: `app/build.gradle:240-241`
- Worktree: `git-ssh-keys` (app)

**Interfaces:**
- Consumes: `SHA256SUMS` from Task 2.
- Produces: Gradle `downloadBootstraps` fetches the new bootstrap with matching checksum.

- [ ] **Step 1: Update the checksum and URL**

Replace the checksum string on line 240 with the 64-hex value from Task 2 and change the release tag in the URL on line 241 from `bootstrap-dev.samura-1` to `bootstrap-dev.samura-2`.

- [ ] **Step 2: Verify**

```bash
grep -n 'bootstrap-dev.samura-2\|8d462236' app/build.gradle
```

Expected: the URL uses `bootstrap-dev.samura-2`; the old checksum is gone.

- [ ] **Step 3: Commit and push**

```bash
git add app/build.gradle
git commit -m "build: pin bootstrap-dev.samura-2"
git push -u origin feature/git-ssh-keys-v2
```

- [ ] **Step 4: Watch CI**

```bash
gh run list --repo dunecache/samura-app --limit 3
gh run watch <run-id> --repo dunecache/samura-app
```

Expected: `Build APK + unit tests (samura)` succeeds (the new bootstrap downloads and the existing tests pass).

---

## Task 4: Add `SshKeys` policy helpers

**Files:**
- Create: `app/src/main/java/com/termux/app/backend/SshKeys.java`
- Create: `app/src/test/java/com/termux/app/backend/SshKeysTest.java`
- Worktree: `git-ssh-keys` (app)

**Interfaces:**
- Produces (in package `com.termux.app.backend`; class and API public so `TermuxService` and `HomeActivity` in `com.termux.app` can use them):

```java
public final class SshKeys {
    public static final String SSH_DIR = ".ssh";
    public static final String PRIVATE_NAME = "id_samura";
    public static final String PUBLIC_NAME = "id_samura.pub";
    public static final String CONFIG_NAME = "config";
    public static final String BEGIN_MARK = "# samura-git-ssh begin";
    public static final String END_MARK = "# samura-git-ssh end";

    public static final class Status {
        public final boolean present;
        public final String publicKey; // "" when absent or .pub missing
        public final String error;     // "" on success
        public Status(boolean present, String publicKey, String error)
    }

    public static File sshDir(File homeDir);
    public static File privateKey(File homeDir);
    public static File publicKey(File homeDir);
    public static File configFile(File homeDir);
    public static Status status(File homeDir);
    public static String subline(Status status); // "Key ready" / "Not set up"
    public static String configBlock();          // canonical block, trailing newline
    public static String mergeConfig(String existing);
    public static String removeConfigBlock(String existing);
    public static boolean applyConfig(File homeDir);
    public static boolean removeConfig(File homeDir);
    public static boolean writePublicKey(File homeDir, String publicKey);
    public static boolean delete(File homeDir);
    // package-private, used by SshKeygenProcess:
    static boolean writeText(File file, String text, boolean privateFile);
}
```

- `configBlock()` returns exactly:

```text
# samura-git-ssh begin
Host github.com gitlab.com
  IdentityFile ~/.ssh/id_samura
  IdentitiesOnly yes
  StrictHostKeyChecking accept-new
# samura-git-ssh end
```

- `mergeConfig`: if a `BEGIN_MARK` exists, replace from that line through the matching `END_MARK` line (or through end if `END` is missing); otherwise append, inserting one blank-line separator when `existing` is non-empty. `removeConfigBlock`: delete the marked lines and at most one preceding blank line; return input unchanged when no `BEGIN_MARK`.
- `status`: present iff `privateKey` is a file; `publicKey` is trimmed `.pub` contents or `""`.
- `delete`: remove private, public, `.import.tmp`, and the marked config block; return false only if a delete/write failed; succeed when nothing exists.
- `writeText`: ensure parent dirs exist, write via temp file + rename (fallback to direct write), best-effort mode 600 for private/config and 644 for public.

- [ ] **Step 1: Write the failing test**

Create `SshKeysTest.java` with `tmpHome()` creating `/tmp/sam-ssh-test-<nanoTime>`. Include these tests (assertions as shown):

```java
@Test public void statusAbsentWhenNoPrivateKey() {
    SshKeys.Status s = SshKeys.status(tmpHome());
    assertFalse(s.present);
    assertEquals("", s.publicKey);
    assertEquals("", s.error);
}

@Test public void statusPresentWithEmptyPublicKey() throws Exception {
    File home = tmpHome();
    assertTrue(SshKeys.sshDir(home).mkdirs());
    Files.write(SshKeys.privateKey(home).toPath(), "PRIVATE".getBytes(StandardCharsets.UTF_8));
    SshKeys.Status s = SshKeys.status(home);
    assertTrue(s.present);
    assertEquals("", s.publicKey);
}

@Test public void statusReadsPublicKey() throws Exception {
    File home = tmpHome();
    assertTrue(SshKeys.sshDir(home).mkdirs());
    Files.write(SshKeys.privateKey(home).toPath(), "PRIVATE".getBytes(StandardCharsets.UTF_8));
    Files.write(SshKeys.publicKey(home).toPath(),
        "ssh-ed25519 AAAA samura\n".getBytes(StandardCharsets.UTF_8));
    SshKeys.Status s = SshKeys.status(home);
    assertTrue(s.present);
    assertEquals("ssh-ed25519 AAAA samura", s.publicKey);
}

@Test public void sublineReflectsPresence() {
    assertEquals("Not set up", SshKeys.subline(new SshKeys.Status(false, "", "")));
    assertEquals("Key ready", SshKeys.subline(new SshKeys.Status(true, "k", "")));
}

@Test public void mergeConfigAppendsBlockToEmptyConfig() {
    assertEquals(SshKeys.configBlock(), SshKeys.mergeConfig(""));
}

@Test public void mergeConfigPreservesUserLines() {
    String existing = "Host work\n  User me\n";
    String merged = SshKeys.mergeConfig(existing);
    assertTrue(merged.startsWith(existing));
    assertEquals(merged.indexOf(SshKeys.BEGIN_MARK), merged.lastIndexOf(SshKeys.BEGIN_MARK));
    assertTrue(merged.contains("Host work"));
}

@Test public void mergeConfigReplacesExistingBlock() {
    String existing = "a\n" + SshKeys.configBlock() + "b\n";
    assertEquals("a\n" + SshKeys.configBlock() + "b\n", SshKeys.mergeConfig(existing));
}

@Test public void removeConfigBlockDropsOnlyMarkedBlock() {
    String existing = "a\n\n" + SshKeys.configBlock() + "b\n";
    assertEquals("a\nb\n", SshKeys.removeConfigBlock(existing));
}

@Test public void deleteOnEmptyHomeSucceeds() {
    File home = tmpHome();
    assertTrue(SshKeys.delete(home));
    assertFalse(SshKeys.privateKey(home).exists());
}

@Test public void deleteRemovesFilesAndBlockKeepsUserLines() throws Exception {
    File home = tmpHome();
    assertTrue(SshKeys.sshDir(home).mkdirs());
    Files.write(SshKeys.privateKey(home).toPath(), "PRIVATE".getBytes(StandardCharsets.UTF_8));
    Files.write(SshKeys.publicKey(home).toPath(), "PUB".getBytes(StandardCharsets.UTF_8));
    Files.write(SshKeys.configFile(home).toPath(),
        ("Host work\n  User me\n\n" + SshKeys.configBlock()).getBytes(StandardCharsets.UTF_8));
    assertTrue(SshKeys.delete(home));
    assertFalse(SshKeys.privateKey(home).exists());
    assertFalse(SshKeys.publicKey(home).exists());
    String config = new String(Files.readAllBytes(SshKeys.configFile(home).toPath()),
        StandardCharsets.UTF_8);
    assertEquals("Host work\n  User me\n", config);
}
```

- [ ] **Step 2: Implement `SshKeys.java`**

Use `java.io.File`, `java.nio.file.Files`, `java.nio.charset.StandardCharsets`; no Android imports. Implement the signatures above. For `mergeConfig`/`removeConfigBlock`, follow the line-span rules in Interfaces. `applyConfig` reads `configFile`, merges, and writes; `removeConfig` deletes the config file when the result is blank.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/termux/app/backend/SshKeys.java \
        app/src/test/java/com/termux/app/backend/SshKeysTest.java
git commit -m "feat(backend): add SshKeys policy helpers"
```

- [ ] **Step 4: Push and verify in CI**

```bash
git push
gh run list --repo dunecache/samura-app --limit 3
gh run watch <run-id> --repo dunecache/samura-app
```

Expected: `Build APK + unit tests (samura)` succeeds, including `SshKeysTest`.

---

## Task 5: Add `SshKeygenProcess`

**Files:**
- Create: `app/src/main/java/com/termux/app/backend/SshKeygenProcess.java`
- Create: `app/src/test/java/com/termux/app/backend/SshKeygenProcessTest.java`
- Worktree: `git-ssh-keys` (app)

**Interfaces:**
- Consumes: `SshKeys` from Task 4.
- Produces (package `com.termux.app.backend`):

```java
public final class SshKeygenProcess {
    public interface CommandRunner {
        Result run(List<String> argv, Map<String, String> env, File cwd);
    }

    public static final class Result {
        public final int exitCode;
        public final String stdout;
        public final String stderr;
        public Result(int exitCode, String stdout, String stderr)
    }

    public static List<String> generateArgv(String sshKeygenPath, File privateKey, String comment);
    public static List<String> deriveArgv(String sshKeygenPath, File privateKey);

    public static SshKeys.Status generate(CommandRunner runner, File prefix,
        Map<String, String> env, File homeDir, String comment);

    public static SshKeys.Status importKey(CommandRunner runner, File prefix,
        Map<String, String> env, File homeDir, String privateKeyText);

    public static final class ProcessRunner implements CommandRunner {
        // Runs prefix/bin/ssh-keygen via ManagedProcess.startAttached,
        // reads stdout to EOF, waits up to 30s, returns Result.
    }
}
```

- `generateArgv` is exactly `[sshKeygen, "-q", "-t", "ed25519", "-N", "", "-C", comment, "-f", privateKey.getAbsolutePath()]`.
- `deriveArgv` is exactly `[sshKeygen, "-y", "-f", privateKey.getAbsolutePath()]`.
- `generate`: if `SshKeys.privateKey(homeDir)` exists, return `Status(true, status.publicKey, "Key already exists")` without running the runner; otherwise `mkdirs` `.ssh`, run generate, delete partial key files on nonzero exit and return `Status(false, "", "Couldn't generate key")`; on success `applyConfig` and return `SshKeys.status(homeDir)`.
- `importKey`: blank input -> `Status(false, "", "Paste a private key first")`; write trimmed text + `\n` to `~/.ssh/id_samura.import.tmp`; run `deriveArgv` on the temp; nonzero exit or blank stdout -> delete temp and return `Status(current.present, current.publicKey, "Couldn't import key")`; on success move temp to `id_samura` (rename, fallback overwrite), write `stdout.trim()` via `writePublicKey`, `applyConfig`, return `SshKeys.status(homeDir)`.
- `ProcessRunner` uses `ManagedProcess.startAttached` with a no-op stderr listener, reads stdout fully, waits 30s, destroys if still alive; returns exit `-1` on exception.

- [ ] **Step 1: Write the failing test**

Create `SshKeygenProcessTest.java` with `tmpHome()` as in Task 4. Include:

```java
@Test public void generateArgvUsesEd25519AndNoPassphrase() {
    assertEquals(Arrays.asList("/p/bin/ssh-keygen", "-q", "-t", "ed25519", "-N", "",
            "-C", "samura", "-f", "/h/.ssh/id_samura"),
        SshKeygenProcess.generateArgv("/p/bin/ssh-keygen", new File("/h/.ssh/id_samura"), "samura"));
}

@Test public void deriveArgvUsesDashY() {
    assertEquals(Arrays.asList("/p/bin/ssh-keygen", "-y", "-f", "/h/.ssh/id_samura"),
        SshKeygenProcess.deriveArgv("/p/bin/ssh-keygen", new File("/h/.ssh/id_samura")));
}

@Test public void generateWritesKeyConfigAndReturnsPublicKey() throws Exception {
    File home = tmpHome();
    SshKeygenProcess.CommandRunner runner = new SshKeygenProcess.CommandRunner() {
        @Override public SshKeygenProcess.Result run(List<String> argv,
                Map<String, String> env, File cwd) {
            File key = new File(argv.get(argv.size() - 1));
            try {
                Files.write(key.toPath(), "PRIVATE".getBytes(StandardCharsets.UTF_8));
                Files.write(new File(key.getPath() + ".pub").toPath(),
                    "ssh-ed25519 AAAA samura\n".getBytes(StandardCharsets.UTF_8));
            } catch (Exception e) { throw new RuntimeException(e); }
            return new SshKeygenProcess.Result(0, "", "");
        }
    };
    SshKeys.Status s = SshKeygenProcess.generate(runner, new File("/p"),
        Collections.<String, String>emptyMap(), home, "samura");
    assertTrue(s.present);
    assertEquals("ssh-ed25519 AAAA samura", s.publicKey);
    assertTrue(SshKeys.configFile(home).isFile());
}

@Test public void generateRefusesWhenKeyExists() throws Exception {
    File home = tmpHome();
    assertTrue(SshKeys.sshDir(home).mkdirs());
    Files.write(SshKeys.privateKey(home).toPath(), "OLD".getBytes(StandardCharsets.UTF_8));
    final boolean[] called = {false};
    SshKeygenProcess.CommandRunner runner = new SshKeygenProcess.CommandRunner() {
        @Override public SshKeygenProcess.Result run(List<String> argv,
                Map<String, String> env, File cwd) {
            called[0] = true;
            return new SshKeygenProcess.Result(0, "", "");
        }
    };
    SshKeys.Status s = SshKeygenProcess.generate(runner, new File("/p"),
        Collections.<String, String>emptyMap(), home, "samura");
    assertTrue(s.present);
    assertEquals("Key already exists", s.error);
    assertFalse(called[0]);
    assertEquals("OLD", new String(Files.readAllBytes(SshKeys.privateKey(home).toPath()),
        StandardCharsets.UTF_8));
}

@Test public void importRejectsInvalidKeyAndLeavesNoTemp() throws Exception {
    File home = tmpHome();
    SshKeygenProcess.CommandRunner runner = new SshKeygenProcess.CommandRunner() {
        @Override public SshKeygenProcess.Result run(List<String> argv,
                Map<String, String> env, File cwd) {
            return new SshKeygenProcess.Result(1, "", "invalid format");
        }
    };
    SshKeys.Status s = SshKeygenProcess.importKey(runner, new File("/p"),
        Collections.<String, String>emptyMap(), home, "not a key");
    assertFalse(s.present);
    assertEquals("Couldn't import key", s.error);
    assertFalse(new File(SshKeys.sshDir(home),
        SshKeys.PRIVATE_NAME + ".import.tmp").exists());
    assertFalse(SshKeys.privateKey(home).exists());
}

@Test public void importValidKeyWritesPrivateAndDerivedPublic() throws Exception {
    File home = tmpHome();
    SshKeygenProcess.CommandRunner runner = new SshKeygenProcess.CommandRunner() {
        @Override public SshKeygenProcess.Result run(List<String> argv,
                Map<String, String> env, File cwd) {
            return new SshKeygenProcess.Result(0, "ssh-ed25519 AAAA derived\n", "");
        }
    };
    SshKeys.Status s = SshKeygenProcess.importKey(runner, new File("/p"),
        Collections.<String, String>emptyMap(), home, "PRIVATE TEXT");
    assertTrue(s.present);
    assertEquals("ssh-ed25519 AAAA derived", s.publicKey);
    assertTrue(SshKeys.privateKey(home).isFile());
    assertTrue(SshKeys.configFile(home).isFile());
}

@Test public void importLeavesExistingKeyUntouchedOnFailure() throws Exception {
    File home = tmpHome();
    assertTrue(SshKeys.sshDir(home).mkdirs());
    Files.write(SshKeys.privateKey(home).toPath(), "OLD".getBytes(StandardCharsets.UTF_8));
    SshKeygenProcess.CommandRunner runner = new SshKeygenProcess.CommandRunner() {
        @Override public SshKeygenProcess.Result run(List<String> argv,
                Map<String, String> env, File cwd) {
            return new SshKeygenProcess.Result(1, "", "bad");
        }
    };
    SshKeys.Status s = SshKeygenProcess.importKey(runner, new File("/p"),
        Collections.<String, String>emptyMap(), home, "bad key");
    assertTrue(s.present);
    assertEquals("Couldn't import key", s.error);
    assertEquals("OLD", new String(Files.readAllBytes(SshKeys.privateKey(home).toPath()),
        StandardCharsets.UTF_8));
}
```

- [ ] **Step 2: Implement `SshKeygenProcess.java`**

Add the argv builders, `generate`, `importKey`, and `ProcessRunner` as specified. Keep `SshKeys.writeText` package-private; call it with `privateFile=true` for temp/private and `false` for public.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/termux/app/backend/SshKeygenProcess.java \
        app/src/test/java/com/termux/app/backend/SshKeygenProcessTest.java
git commit -m "feat(backend): add bundled ssh-keygen adapter"
```

- [ ] **Step 4: Push and verify in CI**

```bash
git push
gh run list --repo dunecache/samura-app --limit 3
gh run watch <run-id> --repo dunecache/samura-app
```

Expected: CI succeeds, including `SshKeygenProcessTest`.

---

## Task 6: Expose SSH key operations on `TermuxService`

**Files:**
- Modify: `app/src/main/java/com/termux/app/TermuxService.java` (add methods near `samuraConnectProvider`, ~line 782; extract env builder from `startSamuraBackend`, ~line 797)
- Worktree: `git-ssh-keys` (app)

**Interfaces:**
- Consumes: `SshKeys`, `SshKeygenProcess` from Tasks 4-5.
- Produces (public methods on `TermuxService`):

```java
public SshKeys.Status getSamuraSshKeyStatus();
public SshKeys.Status samuraGenerateSshKey();
public SshKeys.Status samuraImportSshKey(String privateKeyText);
public boolean samuraDeleteSshKey();
```

- `getSamuraSshKeyStatus` returns `SshKeys.status(TermuxConstants.TERMUX_HOME_DIR)`.
- `samuraGenerateSshKey` returns `SshKeygenProcess.generate(new SshKeygenProcess.ProcessRunner(), TermuxConstants.TERMUX_PREFIX_DIR, samuraSshEnv(), TermuxConstants.TERMUX_HOME_DIR, "samura")`.
- `samuraImportSshKey(text)` returns `SshKeygenProcess.importKey(...)` with the same runner/prefix/env/home.
- `samuraDeleteSshKey` returns `SshKeys.delete(TermuxConstants.TERMUX_HOME_DIR)`.
- `samuraSshEnv()` builds `EnvBuilder` via the extracted `samuraEnvBuilder()` and returns `envBuilder.bionicEnv(envBuilder.baseEnv())`.

- [ ] **Step 1: Extract the env builder**

Move the `EnvBuilder` construction currently inside `startSamuraBackend` into `private EnvBuilder samuraEnvBuilder()` returning the same configuration (`TERMUX_PREFIX_DIR_PATH`, `TERMUX_HOME_DIR_PATH`, home `/tmp`, `TimeZone.getDefault().getID()`, `LANG`, `TERM`, `BuildConfig.VERSION_NAME`, `ANDROID_ROOT`, `PATH`). Have `startSamuraBackend` call it.

- [ ] **Step 2: Add the four service methods**

Place them before `startSamuraBackend`, after `samuraConnectProvider`. Add imports `com.termux.app.backend.SshKeys` and `com.termux.app.backend.SshKeygenProcess`.

- [ ] **Step 3: Commit**

```bash
git add app/src/main/java/com/termux/app/TermuxService.java
git commit -m "feat(service): expose SSH key operations"
```

---

## Task 7: Add SSH keys row and sheets to `HomeActivity`

**Files:**
- Modify: `app/src/main/java/com/termux/app/HomeActivity.java`
  - imports near top: `android.content.ClipData`, `android.content.ClipboardManager`, `android.text.InputType`, `com.termux.app.backend.SshKeys`
  - fields near other dialog fields: `private BottomSheetDialog mSshKeysDialog; private LinearLayout mSshKeysContent; private TextView mSshKeysSubline;`
  - `showSessionsSheet()` around line 4890: insert the SSH row after `content.addView(newButton);`
  - new methods near `showSessionsSheet`/`showContextSheet` (~line 4824/5840)
- Worktree: `git-ssh-keys` (app)

**Interfaces:**
- Consumes: the four `TermuxService` methods from Task 6 and `SshKeys.subline` from Task 4.
- Produces: sessions-sheet row and two sheets (`SSH keys`, `Import key`).

- [ ] **Step 1: Add the sessions-sheet row**

After `content.addView(newButton);` in `showSessionsSheet`, add a vertical, clickable, focusable row with `minimumHeight(dp(44))`, padding `dp(12),dp(10),dp(12),dp(10)`, background `selectableRowDrawable(false)`, top margin `dp(10)`:
- Title `TextView`: `"SSH keys"`, 14sp, `mInkColor`.
- Subline `TextView`: `SshKeys.subline(mService.getSamuraSshKeyStatus())`, 12sp, `mMuteColor`; store it in `mSshKeysSubline`.
- Click opens `showSshKeysSheet()` (keep the sessions sheet open underneath; do not dismiss).

Add helpers:
```java
private String sshSubline() {
    return SshKeys.subline(mService == null ? null : mService.getSamuraSshKeyStatus());
}
private void updateSshKeysSubline() {
    if (mSshKeysSubline != null) mSshKeysSubline.setText(sshSubline());
}
```

- [ ] **Step 2: Add `showSshKeysSheet()` and `renderSshKeysSheet()`**

`showSshKeysSheet()`: if `mService == null` return; create `BottomSheetDialog`, vertical `LinearLayout` with padding `dp(18),dp(22),dp(18),dp(18)`, assign `mSshKeysDialog`/`mSshKeysContent`, clear both in the dismiss listener, set content, call `styleSheet(dialog)`, call `renderSshKeysSheet()`, then `dialog.show()`.

`renderSshKeysSheet()`: if `mSshKeysContent == null || mService == null` return; `removeAllViews()`, then build:
- Heading `"SSH keys"` (17sp, bold, `mInkColor`).
- Intro `"Use a key for private git clones and pushes over SSH."` (14sp, `mMuteColor`).
- State line `"Key ready"` or `"No key yet"` (14sp, `MEDIUM`, `mInkColor`).
- If absent: a horizontal row with equal-weight buttons `"Generate key"` (primary) and `"Import key"` (secondary). Generate runs `mService.samuraGenerateSshKey()` on a worker and on success toasts `"Key generated"`; Import opens `showImportSshKeySheet()`.
- If present: label `"Public key"` (13sp, `mMuteColor`); a monospace, selectable `TextView` with `status.publicKey` (or `"Public key missing. Generate a new key."` when empty), padded `dp(12),dp(10)`, background `selectableRowDrawable(false)`; a full-width `"Copy public key"` primary button (disabled when `publicKey` is empty) that writes `ClipData.newPlainText("SSH public key", status.publicKey)` to `ClipboardManager` and toasts `"Public key copied"`; a full-width `"Remove key"` secondary button that runs `mService.samuraDeleteSshKey()` on a worker and toasts `"Key removed"` or `"Couldn't remove key"`.
- Every worker result posts to `mMainHandler`, then calls `renderSshKeysSheet()` and `updateSshKeysSubline()`; an error `status.error` is toasted instead of the success message.

Add helpers:
```java
private interface SshAction { SshKeys.Status run(); }
private TextView actionButton(String text, boolean primary); // 14sp, MEDIUM, centered, minHeight dp(44), padding dp(16),dp(10), background home_send_background or selectableRowDrawable(false)
private LinearLayout.LayoutParams weightParams(int weight, int marginEnd);
private void runSshKeyAction(final SshAction action, final String successMessage);
private void runSshDelete();
```
Capture `final TermuxService service = mService;` before spawning the worker so the action does not race a nulled field.

- [ ] **Step 3: Add `showImportSshKeySheet()`**

Create a `BottomSheetDialog` with vertical content (same padding) containing:
- Heading `"Import key"` (17sp, bold).
- Intro `"Paste an unencrypted private key (OpenSSH format)."` (14sp, `mMuteColor`).
- Multiline `EditText`: `InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD`, monospace, 12sp, `minLines(6)`, top-start gravity, hint `"-----BEGIN OPENSSH PRIVATE KEY-----"`, padding `dp(12),dp(10)`, background `selectableRowDrawable(false)`.
- Full-width `"Import"` primary button: blank input -> toast `"Paste a private key first"`; otherwise dismiss this sheet and run `service.samuraImportSshKey(text)` via `runSshKeyAction(..., "Key imported")`.

Call `styleSheet(dialog)` and `dialog.show()`.

- [ ] **Step 4: Commit and push**

```bash
git add app/src/main/java/com/termux/app/HomeActivity.java
git commit -m "feat(home): add SSH keys sheet"
git push
gh run list --repo dunecache/samura-app --limit 3
gh run watch <run-id> --repo dunecache/samura-app
```

Expected: `Build APK + unit tests (samura)` succeeds.

---

## Task 8: Device verification and docs

**Files:**
- Commit (parent repo): `docs/superpowers/specs/2026-12-17-git-ssh-keys-design.md`, `docs/superpowers/plans/2026-12-17-git-ssh-keys.md`
- No code changes expected unless verification finds a bug.

**Interfaces:**
- Consumes: green app CI from Task 7 and the APK artifact.
- Produces: verified behavior on device and committed docs.

- [ ] **Step 1: Get the APK installed**

Ask the user whether to download the CI APK. Only on request, download the artifact and copy it to `~/storage/downloads/`; the user tap-installs it.

- [ ] **Step 2: Verify on device (user report)**

1. Sessions sheet shows `SSH keys` with `Not set up`.
2. Tap `SSH keys` -> `Generate key` -> `Key ready`, public key shown; `Copy public key` copies it.
3. Add the public key to GitHub, then in a Samura session ask OpenCode to run a private `git clone git@github.com:<owner>/<repo>.git`; clone succeeds without a host-key prompt.
4. `Import key` with a valid unencrypted key replaces the key; invalid paste shows `Couldn't import key` and leaves the previous key working.
5. `Remove key` returns to `No key yet`; a later `cat ~/.ssh/config` in a session shows user lines preserved and no `samura-git-ssh` block.
6. No private key text appears in logs, toasts, or the UI after import.

- [ ] **Step 3: Fix any failures**

If device verification fails, fix on `feature/git-ssh-keys-v2`, commit, push, wait for CI, and ask the user to retest before continuing.

- [ ] **Step 4: Commit docs in the parent repo**

Stage only the spec and plan (do not stage spike fixtures):

```bash
git add docs/superpowers/specs/2026-12-17-git-ssh-keys-design.md \
        docs/superpowers/plans/2026-12-17-git-ssh-keys.md
git commit -m "docs: add git-over-SSH design and implementation plan"
```

- [ ] **Step 5: Merge app branch**

After verification, create and merge the app PR from `feature/git-ssh-keys-v2` to `master`, then close any related issue per the project workflow.

---

## Self-Review Notes

- Spec coverage: bootstrap seed/audit (Tasks 1-2), pin bump (Task 3), key layout/config/status/generate/import/delete (Tasks 4-5), service surface (Task 6), UI sheets/copy/error copy (Task 7), security/device verification (Task 8).
- Type consistency: `SshKeys.Status` (`present`, `publicKey`, `error`) is used unchanged by `SshKeygenProcess`, `TermuxService`, and `HomeActivity`. Method names match the spec (`getSamuraSshKeyStatus`, `samuraGenerateSshKey`, `samuraImportSshKey`, `samuraDeleteSshKey`).
- Review Focus: all five inputs have named tests in Tasks 4-5.
- Proportion: code blocks are test assertions and exact copy/signatures; UI bodies are described, not transcribed.
