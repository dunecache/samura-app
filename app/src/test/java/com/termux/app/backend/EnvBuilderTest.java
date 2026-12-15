package com.termux.app.backend;

import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class EnvBuilderTest {

    private static final String PREFIX = "/data/data/dev.samura/files/usr";
    private static final String HOME = "/data/data/dev.samura/files/home";

    private EnvBuilder builder() {
        return new EnvBuilder(PREFIX, HOME, HOME + "/tmp", "Europe/Berlin",
            "en_US.UTF-8", "xterm-256color", "0.1.0", "/system",
            PREFIX + "/bin:/system/bin");
    }

    @Test
    public void baseEnvHasCorePaths() {
        Map<String, String> env = builder().baseEnv();
        assertEquals(HOME, env.get("HOME"));
        assertEquals(PREFIX, env.get("PREFIX"));
        assertEquals(PREFIX + "/bin/bash", env.get("SHELL"));
        assertEquals(HOME + "/tmp", env.get("TMPDIR"));
        assertEquals(HOME + "/tmp", env.get("TEMP"));
        assertEquals(HOME + "/tmp", env.get("TMP"));
        assertEquals(PREFIX + "/etc/tls/cert.pem", env.get("SSL_CERT_FILE"));
        assertEquals(PREFIX + "/etc/tls/cert.pem", env.get("NODE_EXTRA_CA_CERTS"));
        assertEquals(PREFIX + "/etc/tls/cert.pem", env.get("CURL_CA_BUNDLE"));
        assertEquals(PREFIX + "/lib", env.get("LD_LIBRARY_PATH"));
        assertEquals("Europe/Berlin", env.get("TZ"));
        assertEquals("/system", env.get("ANDROID_ROOT"));
        assertEquals("0.1.0", env.get("TERMUX_VERSION"));
        assertNull(env.get("LD_PRELOAD"));
        assertNull(env.get("HTTP_PROXY"));
    }

    @Test
    public void acpChildEnvIsPlainBionic() {
        // The provisioned bionic acp child gets exactly this env: no
        // preload, no proxy vars, no musl library path (shim via RUNPATH).
        Map<String, String> env = builder().bionicEnv(builder().baseEnv());
        assertNull(env.get("LD_PRELOAD"));
        assertNull(env.get("HTTP_PROXY"));
        assertNull(env.get("HTTPS_PROXY"));
        assertNull(env.get("http_proxy"));
        assertNull(env.get("https_proxy"));
        assertNull(env.get("NODE_OPTIONS"));
        assertEquals(PREFIX + "/lib", env.get("LD_LIBRARY_PATH"));
        assertFalse(env.get("LD_LIBRARY_PATH").contains("libexec"));
    }

    @Test
    public void bionicEnvStripsUnsafeVars() {
        Map<String, String> dirty = new java.util.LinkedHashMap<>(builder().baseEnv());
        dirty.put("LD_PRELOAD", "/evil/preload.so");
        dirty.put("HTTP_PROXY", "http://127.0.0.1:9");
        dirty.put("NODE_OPTIONS", "--dns-result-order=ipv4first");
        dirty.put("LD_LIBRARY_PATH", "/evil/lib:" + PREFIX + "/lib");
        Map<String, String> env = builder().bionicEnv(dirty);
        assertNull(env.get("LD_PRELOAD"));
        assertNull(env.get("HTTP_PROXY"));
        assertNull(env.get("NODE_OPTIONS"));
        assertFalse(env.get("LD_LIBRARY_PATH").contains("libexec/opencode"));
    }
}
