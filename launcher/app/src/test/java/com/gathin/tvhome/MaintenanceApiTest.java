package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Regression suite for the maintenance HTTP routes and the bundled web page (assets/web/app.js).
 * Drives the real {@link SimpleHttp} server wired to {@link MaintenanceApi#buildRouter} so route
 * mismatches (like PUT /install vs PUT /api/install) and unwanted token gates fail here before
 * reaching the TV.
 */
public class MaintenanceApiTest {

    private SimpleHttp server;
    private final AtomicReference<String> lastInstallName = new AtomicReference<>();
    private final AtomicReference<byte[]> lastInstallBytes = new AtomicReference<>();

    private final MaintenanceApi.Endpoints stub = new MaintenanceApi.Endpoints() {
        @Override public SimpleHttp.Resp asset(String name, String type) { return SimpleHttp.Resp.text(200, name); }
        @Override public SimpleHttp.Resp icon(String pkg) { return SimpleHttp.Resp.bytes(200, "image/png", pkg.getBytes(StandardCharsets.UTF_8)); }
        @Override public SimpleHttp.Resp status() { return ok("status"); }
        @Override public SimpleHttp.Resp apps() { return ok("apps"); }
        @Override public SimpleHttp.Resp launch(SimpleHttp.Req req) { return ok("launch"); }
        @Override public SimpleHttp.Resp uninstall(SimpleHttp.Req req) { return ok("uninstall"); }
        @Override public SimpleHttp.Resp install(SimpleHttp.Req req) throws Exception {
            lastInstallName.set(req.params.get("name"));
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            req.streamBody(out, 1024 * 1024);
            lastInstallBytes.set(out.toByteArray());
            return ok("install");
        }
        @Override public SimpleHttp.Resp lastResult() { return ok("last"); }
        @Override public SimpleHttp.Resp configGet() { return ok("configGet"); }
        @Override public SimpleHttp.Resp configPut(SimpleHttp.Req req) { return ok("configPut"); }
        @Override public SimpleHttp.Resp configReset() { return ok("configReset"); }
        @Override public SimpleHttp.Resp configHistory() { return ok("configHistory"); }
        @Override public SimpleHttp.Resp configRestore(SimpleHttp.Req req) { return ok("configRestore"); }
        @Override public SimpleHttp.Resp wallpaperPut(SimpleHttp.Req req) { return ok("wallpaperPut"); }
        @Override public SimpleHttp.Resp wallpaperDelete() { return ok("wallpaperDelete"); }
        @Override public SimpleHttp.Resp restartHome() { return ok("restartHome"); }
        @Override public SimpleHttp.Resp stopService() { return ok("stopService"); }
    };

    private static SimpleHttp.Resp ok(String tag) {
        return SimpleHttp.Resp.json(200, "{\"ok\":true,\"endpoint\":\"" + tag + "\"}");
    }

    @Before
    public void setUp() {
        MaintenanceRouter router = MaintenanceApi.buildRouter(stub);
        server = new SimpleHttp(0, router::dispatch);
        assertTrue(server.start());
    }

    @After
    public void tearDown() {
        if (server != null) server.stop();
    }

    private HttpURLConnection request(String method, String path, byte[] body) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://127.0.0.1:" + server.port() + path).openConnection();
        c.setRequestMethod(method);
        if (body != null) {
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = c.getOutputStream()) {
                out.write(body);
            }
        }
        return c;
    }

    private static String readBody(HttpURLConnection c) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream()) {
            byte[] buf = new byte[4096];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }

    private static String readWebAppJs() throws Exception {
        File f = new File("src/main/assets/web/app.js");
        if (!f.isFile()) f = new File("app/src/main/assets/web/app.js");
        assertTrue("app.js must exist at " + f.getAbsolutePath(), f.isFile());
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    /** Extracts every method + path that app.js sends via api(), xhr.open(), or <img src>. */
    private static List<String[]> extractWebCalls(String js) {
        List<String[]> calls = new ArrayList<>();
        // api("/api/...", { method: "POST", ... }) or api("/api/...")
        Matcher apiCall = Pattern.compile("api\\(\"([^\"]+)\"(?:,\\s*\\{[^}]*method:\\s*\"([A-Z]+)\")?")
                .matcher(js);
        while (apiCall.find()) {
            String path = apiCall.group(1);
            String method = apiCall.group(2) == null ? "GET" : apiCall.group(2);
            calls.add(new String[]{method, path});
        }
        // xhr.open("PUT", API + "/api/install?name=" + ...)
        Matcher xhrCall = Pattern.compile("xhr\\.open\\(\"([A-Z]+)\",\\s*API\\s*\\+\\s*\"([^\"]+)\"")
                .matcher(js);
        while (xhrCall.find()) {
            String path = xhrCall.group(2);
            if (path.endsWith("=")) path = path + "sample.apk";
            calls.add(new String[]{xhrCall.group(1), path});
        }
        // <img ... src="/api/icon/${a.package}">
        Matcher imgCall = Pattern.compile("src=\"(/api/icon/)\\$\\{[^}]+\\}[^\"]*\"").matcher(js);
        while (imgCall.find()) {
            calls.add(new String[]{"GET", imgCall.group(1) + "com.example.demo"});
        }
        return calls;
    }

    @Test
    public void everyWebPageRequestMatchesARegisteredRouteWithoutToken() throws Exception {
        String js = readWebAppJs();
        List<String[]> calls = extractWebCalls(js);
        assertFalse("app.js must contain API calls", calls.isEmpty());
        for (String[] call : calls) {
            String method = call[0], path = call[1];
            byte[] payload = ("POST".equals(method) || "PUT".equals(method))
                    ? "{}".getBytes(StandardCharsets.UTF_8) : null;
            HttpURLConnection c = request(method, path, payload);
            assertEquals("app.js call " + method + " " + path + " must match a route without token",
                    200, c.getResponseCode());
        }
    }

    @Test
    public void apkUploadFromWebPagePathStreamsWithoutToken() throws Exception {
        String js = readWebAppJs();
        Matcher m = Pattern.compile("xhr\\.open\\(\"([A-Z]+)\",\\s*API\\s*\\+\\s*\"([^\"]+)\"").matcher(js);
        assertTrue("app.js must open an XHR for APK upload", m.find());
        String method = m.group(1);
        String prefix = m.group(2);
        byte[] apk = "PK\003\004fake-apk-payload".getBytes(StandardCharsets.UTF_8);
        String name = "TVBox_q215613905_20260914-1520-java.apk";

        HttpURLConnection c = request(method, prefix + name, apk);
        assertEquals("APK upload must succeed without X-Token", 200, c.getResponseCode());
        assertEquals(name, lastInstallName.get());
        assertEquals(apk.length, lastInstallBytes.get().length);
    }

    @Test
    public void unknownRoutesReturn404AndStaticAssetsReturn200() throws Exception {
        assertEquals(200, request("GET", "/", null).getResponseCode());
        assertEquals(200, request("GET", "/app.js", null).getResponseCode());
        assertEquals(200, request("GET", "/style.css", null).getResponseCode());

        HttpURLConnection missing = request("PUT", "/install?name=a.apk", "x".getBytes(StandardCharsets.UTF_8));
        assertEquals(404, missing.getResponseCode());
        assertEquals("{\"ok\":false,\"error\":\"not found\"}", readBody(missing));
    }

    @Test
    public void webPageHasNoPairingTokenPromptOrHeader() throws Exception {
        String js = readWebAppJs();
        assertFalse("app.js should not send X-Token", js.contains("X-Token"));
        assertFalse("app.js should not store maint_token", js.contains("maint_token"));
        assertFalse("app.js should not prompt for pairing code", js.contains("配对码"));
    }

    @Test
    public void maintenanceUrlContainsNoTokenQuery() {
        assertEquals("http://192.168.1.199:8355/", Maintenance.formatUrl("192.168.1.199"));
        assertNull(Maintenance.formatUrl(null));
        assertNull(Maintenance.formatUrl(""));
    }
}
