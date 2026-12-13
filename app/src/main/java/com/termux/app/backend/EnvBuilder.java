package com.termux.app.backend;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Builds per-child environments. Musl/OpenCode-only variables are scoped
 * to the OpenCode child env and never leak into bionic children.
 */
public final class EnvBuilder {

    public static final int SAMURA_PROXY_PORT = 18080;

    private final String prefix;
    private final String home;
    private final String tmpDir;
    private final String tz;
    private final String lang;
    private final String term;
    private final String versionName;
    private final String androidRoot;
    private final String path;

    public EnvBuilder(String prefix, String home, String tmpDir, String tz, String lang,
                      String term, String versionName, String androidRoot, String path) {
        this.prefix = prefix;
        this.home = home;
        this.tmpDir = tmpDir;
        this.tz = tz;
        this.lang = (lang == null || lang.isEmpty()) ? "en_US.UTF-8" : lang;
        this.term = (term == null || term.isEmpty()) ? "xterm-256color" : term;
        this.versionName = versionName;
        this.androidRoot = (androidRoot == null || androidRoot.isEmpty()) ? "/system" : androidRoot;
        this.path = path;
    }

    public Map<String, String> baseEnv() {
        Map<String, String> env = new LinkedHashMap<>();
        String cert = prefix + "/etc/tls/cert.pem";
        putIfPresent(env, "HOME", home);
        putIfPresent(env, "PREFIX", prefix);
        putIfPresent(env, "PATH", path);
        putIfPresent(env, "TMPDIR", tmpDir);
        putIfPresent(env, "TEMP", tmpDir);
        putIfPresent(env, "TMP", tmpDir);
        env.put("TERM", term);
        env.put("LANG", lang);
        putIfPresent(env, "TZ", tz);
        env.put("SHELL", prefix + "/bin/bash");
        env.put("ANDROID_ROOT", androidRoot);
        putIfPresent(env, "TERMUX_VERSION", versionName);
        env.put("LD_LIBRARY_PATH", prefix + "/lib");
        env.put("SSL_CERT_FILE", cert);
        env.put("NODE_EXTRA_CA_CERTS", cert);
        env.put("CURL_CA_BUNDLE", cert);
        return env;
    }

    public Map<String, String> openCodeEnv(Map<String, String> base) {
        Map<String, String> env = new LinkedHashMap<>(base);
        String proxy = "http://127.0.0.1:" + SAMURA_PROXY_PORT;
        env.put("LD_PRELOAD", prefix + "/libexec/opencode/lib/libresolvefix.so");
        env.put("LD_LIBRARY_PATH", prefix + "/libexec/opencode/lib:" + prefix + "/lib");
        env.put("HTTP_PROXY", proxy);
        env.put("http_proxy", proxy);
        env.put("HTTPS_PROXY", proxy);
        env.put("https_proxy", proxy);
        env.put("NO_PROXY", "localhost,127.0.0.1,::1");
        env.put("no_proxy", "localhost,127.0.0.1,::1");
        env.put("NODE_OPTIONS", "--dns-result-order=ipv4first");
        return env;
    }

    public Map<String, String> proxyEnv(Map<String, String> base) {
        Map<String, String> env = stripMuslAndProxyVars(base);
        env.put("PROXY_PORT", String.valueOf(SAMURA_PROXY_PORT));
        env.put("PROXY_DEBUG", "1");
        return env;
    }

    public Map<String, String> bionicEnv(Map<String, String> base) {
        Map<String, String> env = stripMuslAndProxyVars(base);
        env.put("LD_LIBRARY_PATH", prefix + "/lib");
        return env;
    }

    private Map<String, String> stripMuslAndProxyVars(Map<String, String> base) {
        Map<String, String> env = new LinkedHashMap<>(base);
        env.remove("LD_PRELOAD");
        env.remove("HTTP_PROXY");
        env.remove("http_proxy");
        env.remove("HTTPS_PROXY");
        env.remove("https_proxy");
        env.remove("NODE_OPTIONS");
        return env;
    }

    private static void putIfPresent(Map<String, String> env, String key, String value) {
        if (value != null) env.put(key, value);
    }
}
