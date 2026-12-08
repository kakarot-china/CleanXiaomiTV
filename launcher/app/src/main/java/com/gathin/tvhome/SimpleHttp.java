package com.gathin.tvhome;

import android.os.Process;
import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A minimal HTTP/1.1 server, just enough for the maintenance page the phone talks to (see
 * {@link Maintenance}): one request per connection, GET/POST/PUT/DELETE, a Content-Length body
 * streamed straight to the handler, then the socket closes. No keep-alive, no chunked encoding,
 * no TLS — the request shapes are fixed here, and every reader (browser fetch, curl) copes.
 *
 * Handlers run on a small background-thread pool; the accept loop never touches the main thread,
 * so an idle server is one socket blocked in accept() and nothing else.
 */
final class SimpleHttp {
    private static final String TAG = "TvHome.SimpleHttp";

    /** One request, already parsed; the body is unread and must be consumed (or ignored) by the handler. */
    interface Handler {
        Resp handle(Req req) throws Exception;
    }

    /** Everything a handler answers with; the body is complete before the response is written. */
    static final class Resp {
        final int status;
        final String contentType;
        final byte[] body;

        private Resp(int status, String contentType, byte[] body) {
            this.status = status;
            this.contentType = contentType;
            this.body = body;
        }

        static Resp json(int status, String body) {
            return new Resp(status, "application/json; charset=utf-8",
                    body.getBytes(StandardCharsets.UTF_8));
        }

        static Resp text(int status, String body) {
            return new Resp(status, "text/plain; charset=utf-8",
                    body.getBytes(StandardCharsets.UTF_8));
        }

        static Resp bytes(int status, String contentType, byte[] body) {
            return new Resp(status, contentType, body);
        }
    }

    /** One parsed request. The body stream is the raw socket; close it by closing the exchange. */
    static final class Req {
        final String method;
        final String path;
        final Map<String, String> params;
        private final Map<String, String> headers;
        private final InputStream body;
        final long contentLength;
        private long bodyRead;

        Req(String method, String path, Map<String, String> params, Map<String, String> headers,
            InputStream body, long contentLength) {
            this.method = method;
            this.path = path;
            this.params = params;
            this.headers = headers;
            this.body = body;
            this.contentLength = contentLength;
        }

        String header(String name) {
            return headers.get(name.toLowerCase(Locale.US));
        }

        long unreadBodyBytes() {
            return Math.max(0, contentLength - bodyRead);
        }

        /** Reads the whole body into memory; refuse anything above `max` without buffering it. */
        byte[] readBody(long max) throws IOException {
            if (contentLength > max) throw new IOException("body too large: " + contentLength);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            copy(out, contentLength, 64 * 1024);
            return out.toByteArray();
        }

        /** Streams the body into `out`; refuses to read more than `max` bytes. */
        void streamBody(OutputStream out, long max) throws IOException {
            if (contentLength > max) throw new IOException("body too large: " + contentLength);
            copy(out, contentLength, 64 * 1024);
        }

        /**
         * Copies exactly `length` bytes. Never "until EOF": browsers send a Content-Length body
         * and then hold the connection open for the response, so an extra read would block for
         * the socket timeout and kill the exchange.
         */
        private void copy(OutputStream out, long length, int buffer)
                throws IOException {
            byte[] buf = new byte[(int) Math.min(length == 0 ? 1 : length, buffer)];
            for (long left = length; left > 0; ) {
                int n = body.read(buf, 0, (int) Math.min(buf.length, left));
                if (n < 0) throw new IOException("body shorter than its Content-Length");
                out.write(buf, 0, n);
                bodyRead += n;
                left -= n;
            }
        }
    }

    private static final int MAX_LINE = 8 * 1024;
    private static final int MAX_HEADERS = 100;

    private final int port;
    private final Handler handler;
    private final AtomicInteger threadId = new AtomicInteger();
    private volatile ServerSocket socket;
    private volatile ExecutorService pool;
    private Thread acceptThread;

    SimpleHttp(int port, Handler handler) {
        this.port = port;
        this.handler = handler;
    }

    /** Opens the port and starts serving; returns false when the port is taken or the bind failed. */
    synchronized boolean start() {
        if (socket != null) return true;
        try {
            socket = new ServerSocket(port, 4, InetAddress.getByName("0.0.0.0"));
        } catch (IOException e) {
            Log.w(TAG, "listen " + port + ": " + e.getMessage());
            return false;
        }
        pool = Executors.newFixedThreadPool(3, r -> {
            Thread t = new Thread(r, "maint-http-" + threadId.incrementAndGet());
            t.setDaemon(true);
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            return t;
        });
        acceptThread = new Thread(this::acceptLoop, "maint-http-accept");
        acceptThread.setDaemon(true);
        acceptThread.start();
        return true;
    }

    synchronized void stop() {
        if (socket != null) try {
            socket.close();
        } catch (IOException ignored) {
        }
        socket = null;
        if (pool != null) pool.shutdownNow();
        pool = null;
        acceptThread = null;
    }

    /** The bound port (tests bind 0 and read back the ephemeral one); -1 before start. */
    synchronized int port() {
        return socket == null ? -1 : socket.getLocalPort();
    }

    private void acceptLoop() {
        while (true) {
            ServerSocket s = socket;
            if (s == null || s.isClosed()) return;
            try {
                Socket conn = s.accept();
                ExecutorService p = pool;
                if (p == null) return;
                conn.setSoTimeout(30_000);   // per-read; a slow-but-flowing upload stays alive
                try {
                    p.execute(() -> serve(conn));
                } catch (RejectedExecutionException shuttingDown) {
                    try {
                        conn.close();
                    } catch (IOException ignored) {
                    }
                }
            } catch (SocketException closed) {
                return;   // stop() closed the socket
            } catch (IOException e) {
                Log.w(TAG, "accept: " + e.getMessage());
            }
        }
    }

    /** Reads one request, hands it to the handler, writes the answer, and closes. */
    private void serve(Socket conn) {
        try (Socket c = conn) {
            InputStream in = new BufferedInputStream(c.getInputStream(), 16 * 1024);
            OutputStream out = c.getOutputStream();
            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] parts = line.split(" ");
            if (parts.length != 3) {
                write(out, 400, "text/plain", "bad request line".getBytes(StandardCharsets.UTF_8));
                return;
            }
            Map<String, String> headers = new LinkedHashMap<>();
            for (int i = 0; i < MAX_HEADERS; i++) {
                String h = readLine(in);
                if (h == null) return;
                if (h.isEmpty()) break;
                int colon = h.indexOf(':');
                if (colon > 0) headers.put(h.substring(0, colon).trim().toLowerCase(Locale.US),
                        h.substring(colon + 1).trim());
            }
            String target = parts[1];
            String path = target, query = "";
            int qm = target.indexOf('?');
            if (qm >= 0) {
                path = target.substring(0, qm);
                query = target.substring(qm + 1);
            }
            long length = 0;
            String cl = headers.get("content-length");
            if (cl != null) try {
                length = Long.parseLong(cl.trim());
            } catch (NumberFormatException bad) {
                write(out, 400, "text/plain", "bad content-length".getBytes(StandardCharsets.UTF_8));
                return;
            }
            Req req = new Req(parts[0], decode(path), decodeParams(query), headers, in, length);
            Resp resp;
            try {
                resp = handler.handle(req);
            } catch (Exception e) {
                Log.w(TAG, "handle " + parts[0] + " " + path + ": " + e);
                resp = Resp.json(500, "{\"ok\":false,\"error\":\"" + sanitize(e.toString()) + "\"}");
            }
            if (resp == null) resp = Resp.json(500, "{\"ok\":false,\"error\":\"no response\"}");
            write(out, resp.status, resp.contentType, resp.body);
            finishResponse(c, in, req.unreadBodyBytes());
        } catch (IOException broken) {
            // The phone hung up mid-request or mid-response; nothing to report a healthy page about.
        }
    }

    /**
     * Half-closes the write side and drains small unread request bodies so the OS sends a clean FIN
     * instead of a TCP RST when a handler answers early (e.g. 403/404 before reading the body).
     */
    private static void finishResponse(Socket c, InputStream in, long unread) {
        try {
            c.shutdownOutput();
            if (unread > 0 && unread <= 64 * 1024) {
                c.setSoTimeout(500);
                byte[] discard = new byte[(int) Math.min(unread, 8 * 1024)];
                for (long left = unread; left > 0; ) {
                    int n = in.read(discard, 0, (int) Math.min(discard.length, left));
                    if (n < 0) break;
                    left -= n;
                }
            } else if (in.available() > 0) {
                byte[] discard = new byte[8 * 1024];
                while (in.available() > 0 && in.read(discard) > 0) {
                    // discard buffered bytes
                }
            }
        } catch (IOException ignored) {
        }
    }

    private static void write(OutputStream out, int status, String contentType, byte[] body)
            throws IOException {
        String head = "HTTP/1.1 " + status + " " + reason(status) + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n"
                + "Cache-Control: no-store\r\n"
                + "\r\n";
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 413: return "Payload Too Large";
            case 500: return "Internal Server Error";
            default: return "Status";
        }
    }

    /** Reads one CRLF (or bare LF) terminated line, or null at end of stream; capped at MAX_LINE. */
    private static String readLine(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder(80);
        for (int i = 0; i < MAX_LINE; i++) {
            int c = in.read();
            if (c < 0) return b.length() == 0 ? null : b.toString();
            if (c == '\n') {
                int len = b.length();
                if (len > 0 && b.charAt(len - 1) == '\r') b.setLength(len - 1);
                return b.toString();
            }
            b.append((char) c);
        }
        throw new IOException("header line too long");
    }

    private static Map<String, String> decodeParams(String query) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            out.put(decode(eq < 0 ? pair : pair.substring(0, eq)),
                    eq < 0 ? "" : decode(pair.substring(eq + 1)));
        }
        return out;
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, "UTF-8");
        } catch (Exception bad) {
            return s;
        }
    }

    /** Keeps exception text out of the JSON string literal (quotes, backslashes, line breaks). */
    private static String sanitize(String s) {
        return s.replaceAll("[\"\\\\\\r\\n]", " ").replaceAll("\\s+", " ").trim();
    }
}
