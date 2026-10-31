package com.gathin.tvhome;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The maintenance page's HTTP plumbing (SimpleHttp). Plain JVM tests: one request per connection,
 * bodies streamed as they come, headers case-insensitive, query parameters URL-decoded.
 */
public class SimpleHttpTest {

    private SimpleHttp server;

    private SimpleHttp start(SimpleHttp.Handler handler) {
        server = new SimpleHttp(0, handler);
        assertTrue(server.start());
        assertTrue("ephemeral port bound", server.port() > 0);
        return server;
    }

    @After
    public void stop() {
        if (server != null) server.stop();
    }

    private static HttpURLConnection get(int port, String path) throws Exception {
        return (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
    }

    private static String body(HttpURLConnection c) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = c.getResponseCode() < 400 ? c.getInputStream() : c.getErrorStream()) {
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
        }
        return out.toString("UTF-8");
    }

    @Test
    public void answersAHttpGetWithTheHandlerResponse() throws Exception {
        start(req -> SimpleHttp.Resp.json(200, "{\"ok\":true,\"path\":\"" + req.path + "\"}"));
        HttpURLConnection c = get(server.port(), "/api/hello?x=1");
        assertEquals(200, c.getResponseCode());
        assertEquals("{\"ok\":true,\"path\":\"/api/hello\"}", body(c));
    }

    @Test
    public void decodesQueryParametersAndHeaders() throws Exception {
        start(req -> SimpleHttp.Resp.json(200, "{\"t\":\"" + req.params.get("t")
                + "\",\"h\":\"" + req.header("X-ToKeN") + "\"}"));
        HttpURLConnection c = get(server.port(), "/?t=ab%20cd%2Bef");
        c.setRequestProperty("x-token", "tok-1");
        String b = body(c);
        assertTrue(b, b.contains("\"t\":\"ab cd+ef\""));
        assertTrue(b, b.contains("\"h\":\"tok-1\""));
    }

    @Test
    public void streamsAPutBodyToTheHandler() throws Exception {
        byte[] payload = new byte[1024 * 1024 + 137];
        new Random(3).nextBytes(payload);
        AtomicInteger got = new AtomicInteger();
        start(req -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try {
                req.streamBody(out, 10_000_000);
            } catch (Exception e) {
                return SimpleHttp.Resp.json(500, "{}");
            }
            got.set(out.size());
            byte[] received = out.toByteArray();
            return SimpleHttp.Resp.json(200, "{\"match\":" + assertArrayEqualsQuiet(payload, received) + "}");
        });
        HttpURLConnection c = get(server.port(), "/api/install?name=big.apk");
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.setFixedLengthStreamingMode(payload.length);
        try (OutputStream out = c.getOutputStream()) {
            out.write(payload);
        }
        assertEquals(200, c.getResponseCode());
        assertEquals(payload.length, got.get());
        String b = body(c);
        assertTrue(b, b.contains("\"match\":true"));
    }

    private static boolean assertArrayEqualsQuiet(byte[] a, byte[] b) {
        for (int i = 0; i < a.length; i++) if (a[i] != b[i]) return false;
        return true;
    }

    @Test
    public void rejectsABodyOverTheHandlerLimitWithTheHandlersError() throws Exception {
        start(req -> {
            req.readBody(64);
            return SimpleHttp.Resp.json(200, "{}");
        });
        HttpURLConnection c = get(server.port(), "/");
        c.setRequestMethod("PUT");
        c.setDoOutput(true);
        c.getOutputStream().write(new byte[1000]);
        int code = c.getResponseCode();
        assertTrue("handler exception becomes 500, got " + code, code == 500);
    }

    @Test
    public void unknownPathsAre404AndHandlerExceptionsAre500() throws Exception {
        start(req -> {
            if (req.path.equals("/boom")) throw new IllegalStateException("kaputt \"quoted\"");
            return SimpleHttp.Resp.json(404, "{\"ok\":false}");
        });
        assertEquals(404, get(server.port(), "/nope").getResponseCode());
        HttpURLConnection boom = get(server.port(), "/boom");
        assertEquals(500, boom.getResponseCode());
        String b = body(boom);
        assertTrue(b, b.contains("kaputt quoted"));   // quotes sanitised for JSON
    }

    @Test
    public void handlesConcurrentRequests() throws Exception {
        start(req -> SimpleHttp.Resp.text(200, "pong " + req.params.get("i")));
        int threads = 4, per = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger failures = new AtomicInteger();
        for (int t = 0; t < threads; t++) {
            final int base = t * 100;
            pool.execute(() -> {
                try {
                    for (int i = 0; i < per; i++) {
                        HttpURLConnection c = get(server.port(), "/?i=" + (base + i));
                        if (c.getResponseCode() != 200) failures.incrementAndGet();
                        else if (!("pong " + (base + i)).equals(body(c))) failures.incrementAndGet();
                    }
                } catch (Exception e) {
                    failures.incrementAndGet();
                } finally {
                    done.countDown();
                }
            });
        }
        assertTrue("concurrent round finished", done.await(30, TimeUnit.SECONDS));
        pool.shutdownNow();
        assertEquals(0, failures.get());
    }

    @Test
    public void stopShutsTheListenerDown() throws Exception {
        start(req -> SimpleHttp.Resp.text(200, "x"));
        int port = server.port();
        assertEquals("x", body(get(port, "/")));
        server.stop();
        HttpURLConnection c = get(port, "/");
        try {
            c.setConnectTimeout(2000);
            c.getResponseCode();
            assertTrue("expected the port to be closed", false);
        } catch (Exception refused) {
            assertTrue(refused.getMessage(), true);
        }
    }
}
