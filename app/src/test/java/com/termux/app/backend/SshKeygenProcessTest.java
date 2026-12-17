package com.termux.app.backend;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SshKeygenProcessTest {
    private static File tmpHome() {
        File root = new File(System.getProperty("java.io.tmpdir"),
            "sam-sshkg-test-" + System.nanoTime());
        assertTrue(root.mkdirs());
        return root;
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    @Test public void generateArgvUsesEd25519AndNoPassphrase() {
        assertEquals(Arrays.asList("/p/bin/ssh-keygen", "-q", "-t", "ed25519",
                "-N", "", "-C", "samura", "-f", "/h/.ssh/id_samura"),
            SshKeygenProcess.generateArgv("/p/bin/ssh-keygen",
                new File("/h/.ssh/id_samura"), "samura"));
    }

    @Test public void deriveArgvUsesDashY() {
        assertEquals(Arrays.asList("/p/bin/ssh-keygen", "-y", "-f",
                "/h/.ssh/id_samura"),
            SshKeygenProcess.deriveArgv("/p/bin/ssh-keygen",
                new File("/h/.ssh/id_samura")));
    }

    @Test public void generateWritesKeyConfigAndReturnsPublicKey() throws Exception {
        File home = tmpHome();
        try {
            SshKeygenProcess.CommandRunner runner = new SshKeygenProcess.CommandRunner() {
                @Override public SshKeygenProcess.Result run(List<String> argv,
                        Map<String, String> env, File cwd) {
                    File key = new File(argv.get(argv.size() - 1));
                    try {
                        Files.write(key.toPath(),
                            "PRIVATE".getBytes(StandardCharsets.UTF_8));
                        Files.write(new File(key.getPath() + ".pub").toPath(),
                            "ssh-ed25519 AAAA samura\n"
                                .getBytes(StandardCharsets.UTF_8));
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                    return new SshKeygenProcess.Result(0, "", "");
                }
            };
            SshKeys.Status s = SshKeygenProcess.generate(runner, new File("/p"),
                Collections.<String, String>emptyMap(), home, "samura");
            assertTrue(s.present);
            assertEquals("ssh-ed25519 AAAA samura", s.publicKey);
            assertTrue(SshKeys.configFile(home).isFile());
        } finally {
            deleteTree(home);
        }
    }

    @Test public void generateRefusesWhenKeyExists() throws Exception {
        File home = tmpHome();
        try {
            assertTrue(SshKeys.sshDir(home).mkdirs());
            Files.write(SshKeys.privateKey(home).toPath(),
                "OLD".getBytes(StandardCharsets.UTF_8));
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
            assertEquals("OLD", new String(
                Files.readAllBytes(SshKeys.privateKey(home).toPath()),
                StandardCharsets.UTF_8));
        } finally {
            deleteTree(home);
        }
    }

    @Test public void importRejectsInvalidKeyAndLeavesNoTemp() throws Exception {
        File home = tmpHome();
        try {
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
        } finally {
            deleteTree(home);
        }
    }

    @Test public void importValidKeyWritesPrivateAndDerivedPublic() throws Exception {
        File home = tmpHome();
        try {
            SshKeygenProcess.CommandRunner runner = new SshKeygenProcess.CommandRunner() {
                @Override public SshKeygenProcess.Result run(List<String> argv,
                        Map<String, String> env, File cwd) {
                    return new SshKeygenProcess.Result(0,
                        "ssh-ed25519 AAAA derived\n", "");
                }
            };
            SshKeys.Status s = SshKeygenProcess.importKey(runner, new File("/p"),
                Collections.<String, String>emptyMap(), home, "PRIVATE TEXT");
            assertTrue(s.present);
            assertEquals("ssh-ed25519 AAAA derived", s.publicKey);
            assertTrue(SshKeys.privateKey(home).isFile());
            assertTrue(SshKeys.configFile(home).isFile());
        } finally {
            deleteTree(home);
        }
    }

    @Test public void importLeavesExistingKeyUntouchedOnFailure() throws Exception {
        File home = tmpHome();
        try {
            assertTrue(SshKeys.sshDir(home).mkdirs());
            Files.write(SshKeys.privateKey(home).toPath(),
                "OLD".getBytes(StandardCharsets.UTF_8));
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
            assertEquals("OLD", new String(
                Files.readAllBytes(SshKeys.privateKey(home).toPath()),
                StandardCharsets.UTF_8));
        } finally {
            deleteTree(home);
        }
    }
}
