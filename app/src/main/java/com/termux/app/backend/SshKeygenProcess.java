package com.termux.app.backend;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Adapter over the bundled {@code $PREFIX/bin/ssh-keygen} plus the
 * generate/import orchestration around {@link SshKeys}. The subprocess
 * runner is injected so policy tests never need a real binary.
 */
public final class SshKeygenProcess {

    public interface CommandRunner {
        Result run(List<String> argv, Map<String, String> env, File cwd);
    }

    public static final class Result {
        public final int exitCode;
        public final String stdout;
        public final String stderr;

        public Result(int exitCode, String stdout, String stderr) {
            this.exitCode = exitCode;
            this.stdout = stdout == null ? "" : stdout;
            this.stderr = stderr == null ? "" : stderr;
        }
    }

    public static List<String> generateArgv(String sshKeygenPath, File privateKey,
                                            String comment) {
        return Arrays.asList(sshKeygenPath, "-q", "-t", "ed25519", "-N", "",
            "-C", comment == null ? "" : comment, "-f", privateKey.getAbsolutePath());
    }

    public static List<String> deriveArgv(String sshKeygenPath, File privateKey) {
        return Arrays.asList(sshKeygenPath, "-y", "-f", privateKey.getAbsolutePath());
    }

    public static SshKeys.Status generate(CommandRunner runner, File prefix,
            Map<String, String> env, File homeDir, String comment) {
        if (homeDir == null || prefix == null) {
            return new SshKeys.Status(false, "", "Couldn't generate key");
        }
        File priv = SshKeys.privateKey(homeDir);
        if (priv.isFile()) {
            SshKeys.Status current = SshKeys.status(homeDir);
            return new SshKeys.Status(true, current.publicKey, "Key already exists");
        }
        File dir = SshKeys.sshDir(homeDir);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return new SshKeys.Status(false, "", "Couldn't generate key");
        }
        String keygen = new File(prefix, "bin/ssh-keygen").getAbsolutePath();
        Result r = runner.run(generateArgv(keygen, priv, comment), env, homeDir);
        if (r == null || r.exitCode != 0) {
            priv.delete();
            SshKeys.publicKey(homeDir).delete();
            return new SshKeys.Status(false, "", "Couldn't generate key");
        }
        SshKeys.applyConfig(homeDir);
        return SshKeys.status(homeDir);
    }

    public static SshKeys.Status importKey(CommandRunner runner, File prefix,
            Map<String, String> env, File homeDir, String privateKeyText) {
        if (homeDir == null || privateKeyText == null || privateKeyText.trim().isEmpty()) {
            return new SshKeys.Status(false, "", "Paste a private key first");
        }
        if (prefix == null) {
            return new SshKeys.Status(false, "", "Couldn't import key");
        }
        File dir = SshKeys.sshDir(homeDir);
        if (!dir.isDirectory() && !dir.mkdirs()) {
            return new SshKeys.Status(false, "", "Couldn't import key");
        }
        File temp = new File(dir, SshKeys.PRIVATE_NAME + ".import.tmp");
        String keygen = new File(prefix, "bin/ssh-keygen").getAbsolutePath();
        try {
            String keyText = privateKeyText.trim() + "\n";
            if (!SshKeys.writeText(temp, keyText, true)) {
                temp.delete();
                SshKeys.Status current = SshKeys.status(homeDir);
                return new SshKeys.Status(current.present, current.publicKey,
                    "Couldn't import key");
            }
            Result r = runner.run(deriveArgv(keygen, temp), env, homeDir);
            if (r == null || r.exitCode != 0 || r.stdout == null
                    || r.stdout.trim().isEmpty()) {
                temp.delete();
                SshKeys.Status current = SshKeys.status(homeDir);
                return new SshKeys.Status(current.present, current.publicKey,
                    "Couldn't import key");
            }
            File target = SshKeys.privateKey(homeDir);
            if (!temp.renameTo(target)) {
                if (!SshKeys.writeText(target, keyText, true)) {
                    temp.delete();
                    SshKeys.Status current = SshKeys.status(homeDir);
                    return new SshKeys.Status(current.present, current.publicKey,
                        "Couldn't import key");
                }
                temp.delete();
            }
            SshKeys.writePublicKey(homeDir, r.stdout);
            SshKeys.applyConfig(homeDir);
            return SshKeys.status(homeDir);
        } catch (Exception e) {
            temp.delete();
            SshKeys.Status current = SshKeys.status(homeDir);
            return new SshKeys.Status(current.present, current.publicKey,
                "Couldn't import key");
        }
    }

    public static final class ProcessRunner implements CommandRunner {
        @Override public Result run(List<String> argv, Map<String, String> env, File cwd) {
            ManagedProcess process = null;
            try {
                process = ManagedProcess.startAttached(argv, env, cwd,
                    new ManagedProcess.LineListener() {
                        @Override public void onLine(String line) {
                        }
                    });
                String out = readAll(process.stdout());
                int exit = process.waitFor(30_000);
                if (process.isAlive()) process.destroyGracefully(2000);
                return new Result(exit, out, "");
            } catch (Exception e) {
                if (process != null && process.isAlive()) {
                    process.destroyGracefully(2000);
                }
                return new Result(-1, "", e.getMessage() == null
                    ? "ssh-keygen failed" : e.getMessage());
            }
        }

        private static String readAll(InputStream in) throws java.io.IOException {
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[4096];
            int n;
            while ((n = in.read(chunk)) >= 0) {
                buffer.write(chunk, 0, n);
            }
            return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private SshKeygenProcess() {
    }
}
