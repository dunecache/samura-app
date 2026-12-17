package com.termux.app.backend;

import org.junit.Test;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SshKeysTest {
    private static File tmpHome() {
        File root = new File(System.getProperty("java.io.tmpdir"),
            "sam-ssh-test-" + System.nanoTime());
        assertTrue(root.mkdirs());
        return root;
    }

    private static void deleteTree(File f) {
        if (f == null) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    @Test public void statusAbsentWhenNoPrivateKey() {
        File home = tmpHome();
        try {
            SshKeys.Status s = SshKeys.status(home);
            assertFalse(s.present);
            assertEquals("", s.publicKey);
            assertEquals("", s.error);
        } finally {
            deleteTree(home);
        }
    }

    @Test public void statusPresentWithEmptyPublicKey() throws Exception {
        File home = tmpHome();
        try {
            assertTrue(SshKeys.sshDir(home).mkdirs());
            Files.write(SshKeys.privateKey(home).toPath(),
                "PRIVATE".getBytes(StandardCharsets.UTF_8));
            SshKeys.Status s = SshKeys.status(home);
            assertTrue(s.present);
            assertEquals("", s.publicKey);
        } finally {
            deleteTree(home);
        }
    }

    @Test public void statusReadsPublicKey() throws Exception {
        File home = tmpHome();
        try {
            assertTrue(SshKeys.sshDir(home).mkdirs());
            Files.write(SshKeys.privateKey(home).toPath(),
                "PRIVATE".getBytes(StandardCharsets.UTF_8));
            Files.write(SshKeys.publicKey(home).toPath(),
                "ssh-ed25519 AAAA samura\n".getBytes(StandardCharsets.UTF_8));
            SshKeys.Status s = SshKeys.status(home);
            assertTrue(s.present);
            assertEquals("ssh-ed25519 AAAA samura", s.publicKey);
        } finally {
            deleteTree(home);
        }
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
        assertEquals(merged.indexOf(SshKeys.BEGIN_MARK),
            merged.lastIndexOf(SshKeys.BEGIN_MARK));
        assertTrue(merged.contains("Host work"));
    }

    @Test public void mergeConfigReplacesExistingBlock() {
        String existing = "a\n" + SshKeys.configBlock() + "b\n";
        assertEquals("a\n" + SshKeys.configBlock() + "b\n",
            SshKeys.mergeConfig(existing));
    }

    @Test public void removeConfigBlockDropsOnlyMarkedBlock() {
        String existing = "a\n\n" + SshKeys.configBlock() + "b\n";
        assertEquals("a\nb\n", SshKeys.removeConfigBlock(existing));
    }

    @Test public void deleteOnEmptyHomeSucceeds() {
        File home = tmpHome();
        try {
            assertTrue(SshKeys.delete(home));
            assertFalse(SshKeys.privateKey(home).exists());
        } finally {
            deleteTree(home);
        }
    }

    @Test public void deleteRemovesFilesAndBlockKeepsUserLines() throws Exception {
        File home = tmpHome();
        try {
            assertTrue(SshKeys.sshDir(home).mkdirs());
            Files.write(SshKeys.privateKey(home).toPath(),
                "PRIVATE".getBytes(StandardCharsets.UTF_8));
            Files.write(SshKeys.publicKey(home).toPath(),
                "PUB".getBytes(StandardCharsets.UTF_8));
            Files.write(SshKeys.configFile(home).toPath(),
                ("Host work\n  User me\n\n" + SshKeys.configBlock())
                    .getBytes(StandardCharsets.UTF_8));
            assertTrue(SshKeys.delete(home));
            assertFalse(SshKeys.privateKey(home).exists());
            assertFalse(SshKeys.publicKey(home).exists());
            String config = new String(
                Files.readAllBytes(SshKeys.configFile(home).toPath()),
                StandardCharsets.UTF_8);
            assertEquals("Host work\n  User me\n", config);
        } finally {
            deleteTree(home);
        }
    }
}
