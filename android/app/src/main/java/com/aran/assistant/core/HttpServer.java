package com.aran.assistant.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Minimal HTTP/1.1 server for Aran's localhost API and HUD.
 * Bound to 127.0.0.1 only; one request per connection; chunked streaming responses.
 */
public class HttpServer {
    public static final int DEFAULT_PORT = 8765;
    private static final int MAX_BODY = 1_000_000;
    private static final String LOCAL_HOSTS = ",localhost,127.0.0.1,::1,[::1],";

    public interface AssetSource {
        byte[] read(String name) throws IOException;
    }

    public interface BrainProvider {
        Brain get();
    }

    private final Config config;
    private final Store store;
    private final BrainProvider brains;
    private final AssetSource assets;
    private ServerSocket serverSocket;
    private ExecutorService pool;
    private Thread acceptThread;
    private volatile boolean running;
    private int port = DEFAULT_PORT;
    private final long startedAt = System.currentTimeMillis();

    public HttpServer(Config config, Store store, BrainProvider brains, AssetSource assets) {
        this.config = config;
        this.store = store;
        this.brains = brains;
        this.assets = assets;
    }

    public int port() { return port; }

    public synchronized void start(int preferredPort) throws IOException {
        if (running) return;
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        try {
            socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), preferredPort), 50);
        } catch (BindException e) {
            if (preferredPort == 0) throw e;
            socket.close();
            socket = new ServerSocket();
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 50);
        }
        this.serverSocket = socket;
        this.port = socket.getLocalPort();
        this.running = true;
        this.pool = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "aran-http-worker");
            t.setDaemon(true);
            return t;
        });
        this.acceptThread = new Thread(() -> {
            while (running) {
                try {
                    final Socket client = serverSocket.accept();
                    pool.execute(() -> handle(client));
                } catch (SocketException e) {
                    if (running) e.printStackTrace();
                    break;
                } catch (IOException e) {
                    if (running) e.printStackTrace();
                }
            }
        }, "aran-http-accept");
        this.acceptThread.setDaemon(true);
        this.acceptThread.start();
    }

    public synchronized void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) { }
        if (pool != null) pool.shutdownNow();
    }

    // ------------------------------------------------------------------ request parsing
    private static final class Request {
        String method;
        String path;
        Map<String, String> query = new HashMap<>();
        Map<String, String> headers = new HashMap<>();
        byte[] body = new byte[0];
        int port;
        boolean head;
    }

    private static final class HttpFail extends Exception {
        final int status;
        HttpFail(int status, String message) { super(message); this.status = status; }
    }

    private static String readLine(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') out.write(c);
            if (out.size() > max) throw new IOException("line too long");
        }
        if (c == -1 && out.size() == 0) return null;
        return new String(out.toByteArray(), StandardCharsets.ISO_8859_1);
    }

    private Request readRequest(InputStream in) throws IOException, HttpFail {
        String line = readLine(in, 8192);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 3) throw new HttpFail(400, "Bad request");
        Request req = new Request();
        req.method = parts[0].toUpperCase(Locale.ROOT);
        req.head = "HEAD".equals(req.method);
        String target = parts[1];
        if (target.startsWith("http://") || target.startsWith("https://")) {
            try {
                URL u = new URL(target);
                target = u.getFile();
            } catch (Exception ignored) { }
        }
        int q = target.indexOf('?');
        String rawQuery = "";
        if (q >= 0) { rawQuery = target.substring(q + 1); target = target.substring(0, q); }
        req.path = target;
        req.query = parseQuery(rawQuery);
        for (int i = 0; i < 120; i++) {
            String header = readLine(in, 16384);
            if (header == null || header.isEmpty()) break;
            int colon = header.indexOf(':');
            if (colon <= 0) continue;
            String key = header.substring(0, colon).trim().toLowerCase(Locale.ROOT);
            String value = header.substring(colon + 1).trim();
            if ("host".equals(key) || "origin".equals(key) || "content-type".equals(key)
                    || "content-length".equals(key) || "transfer-encoding".equals(key)
                    || "sec-fetch-site".equals(key) || "authorization".equals(key)) {
                req.headers.put(key, value);
            }
        }
        String te = req.headers.get("transfer-encoding");
        if (te != null && te.toLowerCase(Locale.ROOT).contains("chunked")) {
            req.body = readChunked(in, MAX_BODY);
        } else if (req.headers.containsKey("content-length")) {
            int length;
            try { length = Integer.parseInt(req.headers.get("content-length")); }
            catch (NumberFormatException e) { throw new HttpFail(400, "Invalid Content-Length"); }
            if (length < 0) throw new HttpFail(400, "Invalid Content-Length");
            if (length > MAX_BODY) throw new HttpFail(413, "Request body too large");
            byte[] body = new byte[length];
            int read = 0;
            while (read < length) {
                int n = in.read(body, read, length - read);
                if (n < 0) throw new IOException("unexpected end of body");
                read += n;
            }
            req.body = body;
        }
        return req;
    }

    private static byte[] readChunked(InputStream in, int max) throws IOException, HttpFail {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        while (true) {
            String sizeLine = readLine(in, 64);
            if (sizeLine == null) throw new HttpFail(400, "Bad chunked body");
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi);
            int size;
            try { size = Integer.parseInt(sizeLine.trim(), 16); }
            catch (NumberFormatException e) { throw new HttpFail(400, "Bad chunked body"); }
            if (size == 0) {
                String trailer;
                do { trailer = readLine(in, 8192); } while (trailer != null && !trailer.isEmpty());
                break;
            }
            if (out.size() + size > max) throw new HttpFail(413, "Request body too large");
            byte[] buf = new byte[size];
            int read = 0;
            while (read < size) {
                int n = in.read(buf, read, size - read);
                if (n < 0) throw new IOException("unexpected end of chunk");
                read += n;
            }
            out.write(buf);
            readLine(in, 8); // trailing CRLF
        }
        return out.toByteArray();
    }

    private static Map<String, String> parseQuery(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        for (String pair : raw.split("&")) {
            int eq = pair.indexOf('=');
            String key = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                out.put(URLDecoder.decode(key, "UTF-8"), URLDecoder.decode(value, "UTF-8"));
            } catch (Exception ignored) { }
        }
        return out;
    }

    // ------------------------------------------------------------------ connection handler
    private void handle(Socket socket) {
        try {
            socket.setSoTimeout(30000);
            InputStream in = new BufferedInputStream(socket.getInputStream());
            OutputStream out = new BufferedOutputStream(socket.getOutputStream());
            Request req;
            try {
                req = readRequest(in);
            } catch (HttpFail fail) {
                sendError(out, null, fail.status, fail.getMessage());
                return;
            }
            if (req == null) return;
            req.port = socket.getLocalPort();
            try {
                dispatch(req, out);
            } catch (HttpFail fail) {
                sendError(out, req, fail.status, fail.getMessage());
            } catch (IOException e) {
                // client went away; nothing more to send
            } catch (Exception e) {
                try { sendError(out, req, 500, "Internal server error"); } catch (IOException ignored) { }
            }
            out.flush();
        } catch (IOException ignored) {
        } finally {
            try { socket.close(); } catch (IOException ignored) { }
        }
    }

    // ------------------------------------------------------------------ guards & responses
    private String hostname(String hostHeader) {
        String host = hostHeader == null ? "" : hostHeader.trim().toLowerCase(Locale.ROOT);
        if (host.isEmpty()) return "";
        if (host.startsWith("[")) {
            int end = host.indexOf(']');
            return end > 0 ? host.substring(1, end) : host;
        }
        int colon = host.indexOf(':');
        return colon >= 0 ? host.substring(0, colon) : host;
    }

    private boolean hostOk(Request req) {
        String host = hostname(req.headers.get("host"));
        return host.equals("127.0.0.1") || host.equals("localhost") || host.equals("::1");
    }

    private boolean originOk(Request req) {
        String origin = req.headers.get("origin");
        if (origin == null) return true;
        try {
            URL u = new URL(origin);
            if (!"http".equalsIgnoreCase(u.getProtocol())) return false;
            int p = u.getPort() == -1 ? 80 : u.getPort();
            if (p != req.port) return false;
            String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
            return host.equals("127.0.0.1") || host.equals("localhost") || host.equals("::1") || host.equals("[::1]");
        } catch (Exception e) { return false; }
    }

    private void guard(Request req, boolean needJson) throws HttpFail {
        if (!hostOk(req)) throw new HttpFail(403, "Host not allowed");
        if (!originOk(req)) throw new HttpFail(403, "Origin not allowed");
        if ((req.method.equals("POST") || req.method.equals("DELETE") || req.method.equals("PUT") || req.method.equals("PATCH"))
                && "cross-site".equalsIgnoreCase(req.headers.getOrDefault("sec-fetch-site", ""))) {
            throw new HttpFail(403, "Cross-site request blocked");
        }
        if (needJson) {
            String ctype = req.headers.getOrDefault("content-type", "");
            int semi = ctype.indexOf(';');
            if (semi >= 0) ctype = ctype.substring(0, semi);
            if (!ctype.trim().toLowerCase(Locale.ROOT).equals("application/json"))
                throw new HttpFail(415, "Content-Type must be application/json");
        }
    }

    private static void securityHeaders(StringBuilder sb) {
        sb.append("X-Content-Type-Options: nosniff\r\n");
        sb.append("X-Frame-Options: DENY\r\n");
        sb.append("Referrer-Policy: no-referrer\r\n");
        sb.append("Permissions-Policy: camera=(), microphone=(self), geolocation=()\r\n");
        sb.append("Cross-Origin-Resource-Policy: same-origin\r\n");
        sb.append("Content-Security-Policy: default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data:; connect-src 'self'; media-src 'self' blob:; frame-ancestors 'none'; "
                + "base-uri 'none'; form-action 'self'\r\n");
    }

    private static String reason(int status) {
        switch (status) {
            case 200: return "OK";
            case 204: return "No Content";
            case 400: return "Bad Request";
            case 401: return "Unauthorized";
            case 403: return "Forbidden";
            case 404: return "Not Found";
            case 405: return "Method Not Allowed";
            case 413: return "Payload Too Large";
            case 415: return "Unsupported Media Type";
            default: return "Internal Server Error";
        }
    }

    private void sendBytes(Request req, OutputStream out, int status, String contentType, byte[] body,
                           String cache, String extraHeaders) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(status).append(' ').append(reason(status)).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Cache-Control: ").append(cache).append("\r\n");
        sb.append("Connection: close\r\n");
        securityHeaders(sb);
        if (extraHeaders != null) sb.append(extraHeaders);
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        if (req == null || !req.head) out.write(body);
        out.flush();
    }

    private void sendJson(Request req, OutputStream out, int status, JSONObject payload) throws IOException {
        sendBytes(req, out, status, "application/json; charset=utf-8",
                payload.toString().getBytes(StandardCharsets.UTF_8), "no-store", null);
    }

    private void sendError(OutputStream out, Request req, int status, String message) throws IOException {
        JSONObject err = new JSONObject();
        JSONObject body = new JSONObject();
        try {
            err.put("message", message);
            err.put("type", "aran_error");
            body.put("error", err);
        } catch (Exception ignored) { }
        sendBytes(req, out, status, "application/json; charset=utf-8",
                body.toString().getBytes(StandardCharsets.UTF_8), "no-store", null);
    }

    private static void beginChunked(Request req, OutputStream out, String contentType) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 200 OK\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("X-Accel-Buffering: no\r\n");
        sb.append("Transfer-Encoding: chunked\r\n");
        sb.append("Connection: close\r\n");
        securityHeaders(sb);
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void writeChunk(OutputStream out, byte[] data) throws IOException {
        if (data == null || data.length == 0) return;
        out.write((Integer.toHexString(data.length) + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(data);
        out.write("\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    private static void writeChunk(OutputStream out, String text) throws IOException {
        writeChunk(out, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void endChunked(OutputStream out) throws IOException {
        out.write("0\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        out.flush();
    }

    // ------------------------------------------------------------------ dispatch
    private void dispatch(Request req, OutputStream out) throws Exception {
        if (req.method.equals("OPTIONS")) {
            String head = "HTTP/1.1 204 No Content\r\nAllow: GET, HEAD, POST, DELETE\r\nContent-Length: 0\r\n"
                    + "Connection: close\r\n\r\n";
            out.write(head.getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return;
        }
        if (req.method.equals("GET") || req.method.equals("HEAD")) {
            guard(req, false);
            if (req.path.equals("/") || req.path.equals("/index.html")) {
                serveAsset(req, out, "index.html", null);
                return;
            }
            if (req.path.startsWith("/static/")) {
                String name = req.path.substring("/static/".length());
                if (!name.matches("[A-Za-z0-9._-]+") || name.startsWith(".")) throw new HttpFail(404, "Not found");
                serveAsset(req, out, name, null);
                return;
            }
            if (req.path.equals("/favicon.ico")) {
                serveAsset(req, out, "favicon.svg", "image/svg+xml");
                return;
            }
            if (req.path.equals("/health")) {
                JSONObject health = new JSONObject();
                health.put("status", "ok");
                health.put("name", config.assistantName);
                health.put("version", Config.VERSION);
                health.put("uptime_seconds", Math.round((System.currentTimeMillis() - startedAt) / 100.0) / 10.0);
                sendJson(req, out, 200, health);
                return;
            }
            routeGet(req, out);
            return;
        }
        if (req.method.equals("POST")) { routePost(req, out); return; }
        if (req.method.equals("DELETE")) {
            guard(req, false);
            Matcher m = Pattern.compile("/v1/memory/(\\d+)").matcher(req.path);
            if (m.matches()) {
                boolean deleted = store.deleteMemoryId(Long.parseLong(m.group(1)));
                JSONObject result = new JSONObject();
                result.put("deleted", deleted);
                sendJson(req, out, 200, result);
                return;
            }
            throw new HttpFail(404, "Not found");
        }
        throw new HttpFail(405, "Method not allowed");
    }

    private void serveAsset(Request req, OutputStream out, String name, String forcedType) throws Exception {
        byte[] data = assets.read(name);
        if (data == null) throw new HttpFail(404, "Not found");
        String type = forcedType != null ? forcedType : contentType(name);
        sendBytes(req, out, 200, type, data, "no-cache", null);
    }

    private static String contentType(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        if (low.endsWith(".html")) return "text/html; charset=utf-8";
        if (low.endsWith(".js")) return "text/javascript; charset=utf-8";
        if (low.endsWith(".css")) return "text/css; charset=utf-8";
        if (low.endsWith(".svg")) return "image/svg+xml";
        if (low.endsWith(".png")) return "image/png";
        if (low.endsWith(".ico")) return "image/x-icon";
        if (low.endsWith(".json")) return "application/json; charset=utf-8";
        return "application/octet-stream";
    }

    // ------------------------------------------------------------------ GET routes
    private void routeGet(Request req, OutputStream out) throws Exception {
        Brain brain = brains.get();
        if (req.path.equals("/v1/info")) {
            Engine.EngineRouter engine = brain.engine();
            JSONArray models = new JSONArray();
            for (String m : engine.models()) models.put(m);
            JSONObject info = new JSONObject();
            info.put("name", config.assistantName);
            info.put("version", Config.VERSION);
            info.put("wake_word", config.wakeWord);
            info.put("call_me", config.callMe);
            info.put("model", models.length() > 0 ? models.optString(0) : JSONObject.NULL);
            info.put("models", models);
            info.put("providers", engine.providersStatus());
            JSONArray features = new JSONArray();
            for (String f : new String[]{"streaming", "tools", "memory", "reminders", "approvals",
                    "openai_compatible_api", "voice_ui", "android_native"}) features.put(f);
            info.put("features", features);
            info.put("pending_approvals", store.countPending());
            info.put("telemetry", false);
            sendJson(req, out, 200, info);
            return;
        }
        if (req.path.equals("/v1/models")) {
            JSONArray data = new JSONArray();
            for (String model : brain.engine().models()) {
                JSONObject item = new JSONObject();
                item.put("id", model);
                item.put("object", "model");
                item.put("created", 0);
                item.put("owned_by", "aran");
                data.put(item);
            }
            JSONObject payload = new JSONObject();
            payload.put("object", "list");
            payload.put("data", data);
            sendJson(req, out, 200, payload);
            return;
        }
        if (req.path.equals("/v1/actions")) {
            int limit = 100;
            if (req.query.containsKey("limit")) {
                try { limit = Integer.parseInt(req.query.get("limit")); }
                catch (NumberFormatException e) { throw new HttpFail(400, "Invalid limit"); }
            }
            JSONArray actions = new JSONArray();
            for (Store.Action a : store.recentActions(limit)) {
                JSONObject row = new JSONObject();
                row.put("id", a.id);
                row.put("ts", a.ts);
                row.put("channel", a.channel);
                row.put("tool", a.tool);
                row.put("args", a.args);
                row.put("result", a.result);
                actions.put(row);
            }
            JSONObject payload = new JSONObject();
            payload.put("actions", actions);
            sendJson(req, out, 200, payload);
            return;
        }
        if (req.path.equals("/v1/memory")) {
            JSONArray facts = new JSONArray();
            for (Store.MemFact m : store.listMemory(200)) {
                JSONObject row = new JSONObject();
                row.put("id", m.id);
                row.put("fact", m.fact);
                row.put("ts", m.ts);
                facts.put(row);
            }
            JSONObject payload = new JSONObject();
            payload.put("facts", facts);
            sendJson(req, out, 200, payload);
            return;
        }
        if (req.path.equals("/v1/reminders")) {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH);
            JSONArray reminders = new JSONArray();
            for (Store.Reminder r : store.listReminders(false)) {
                JSONObject row = new JSONObject();
                row.put("id", r.id);
                row.put("due", r.due);
                row.put("when", fmt.format(new Date((long) (r.due * 1000))));
                row.put("text", r.text);
                reminders.put(row);
            }
            JSONObject payload = new JSONObject();
            payload.put("reminders", reminders);
            sendJson(req, out, 200, payload);
            return;
        }
        if (req.path.equals("/v1/approvals/pending")) {
            JSONArray pending = new JSONArray();
            for (Store.Approval a : store.listPendingApprovals()) {
                JSONObject row = new JSONObject();
                row.put("id", a.id);
                row.put("conversation_id", a.conversationId);
                row.put("action", a.action);
                row.put("description", a.description);
                row.put("created", a.created);
                pending.put(row);
            }
            JSONObject payload = new JSONObject();
            payload.put("approvals", pending);
            sendJson(req, out, 200, payload);
            return;
        }
        if (req.path.equals("/v1/notifications")) {
            SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ENGLISH);
            JSONArray reminders = new JSONArray();
            for (Store.Reminder r : store.dueReminders(System.currentTimeMillis() / 1000.0)) {
                JSONObject row = new JSONObject();
                row.put("id", r.id);
                row.put("text", r.text);
                row.put("when", fmt.format(new Date((long) (r.due * 1000))));
                reminders.put(row);
            }
            JSONObject payload = new JSONObject();
            payload.put("reminders", reminders);
            sendJson(req, out, 200, payload);
            return;
        }
        throw new HttpFail(404, "Not found");
    }

    // ------------------------------------------------------------------ POST routes
    private JSONObject jsonBody(Request req) throws HttpFail {
        if (req.body == null || req.body.length == 0) return new JSONObject();
        try {
            String text = new String(req.body, StandardCharsets.UTF_8).trim();
            if (text.isEmpty()) return new JSONObject();
            if (!text.startsWith("{")) throw new HttpFail(400, "JSON body must be an object");
            return new JSONObject(text);
        } catch (HttpFail e) {
            throw e;
        } catch (Exception e) {
            throw new HttpFail(400, "Invalid JSON body");
        }
    }

    private void routePost(Request req, OutputStream out) throws Exception {
        Brain brain = brains.get();
        if (req.path.equals("/v1/reply") || req.path.equals("/v1/reply/stream") || req.path.equals("/v1/chat/completions")) {
            guard(req, true);
            JSONObject body = jsonBody(req);
            JSONArray messages = body.optJSONArray("messages");
            if (messages == null || messages.length() == 0) throw new HttpFail(400, "messages must be a non-empty list");
            if (messages.length() > 80) {
                JSONArray trimmed = new JSONArray();
                for (int i = messages.length() - 80; i < messages.length(); i++) trimmed.put(messages.opt(i));
                messages = trimmed;
            }
            Object convObj = body.opt("conversation_id");
            if (convObj == null || JSONObject.NULL.equals(convObj) || String.valueOf(convObj).isEmpty())
                convObj = body.opt("user");
            if (convObj == null || JSONObject.NULL.equals(convObj) || String.valueOf(convObj).isEmpty())
                convObj = "hud";
            String conversationId = String.valueOf(convObj);
            if (conversationId.length() > 80) conversationId = conversationId.substring(0, 80);

            if (req.path.equals("/v1/reply")) {
                Brain.ReplyResult result = brain.reply(conversationId, messages);
                JSONObject payload = new JSONObject();
                payload.put("text", result.text);
                payload.put("approval_pending", result.pending);
                payload.put("conversation_id", conversationId);
                sendJson(req, out, 200, payload);
                return;
            }

            if (req.path.equals("/v1/reply/stream")) {
                final boolean events = body.optBoolean("events", false);
                beginChunked(req, out, "text/plain; charset=utf-8");
                try {
                    brain.replyEvents(conversationId, messages, new Brain.Sink() {
                        @Override public void text(String chunk) throws IOException { writeChunk(out, chunk); }
                        @Override public void event(JSONObject event) throws IOException {
                            if (events) writeChunk(out, "\u001e" + event.toString() + "\n");
                        }
                    });
                } catch (IOException e) {
                    return;
                } catch (Exception e) {
                    if (events) {
                        JSONObject err = new JSONObject();
                        err.put("type", "error");
                        writeChunk(out, "\u001e" + err.toString() + "\n");
                    }
                    writeChunk(out, " Sorry, something went wrong there.");
                }
                endChunked(out);
                return;
            }

            // OpenAI-compatible /v1/chat/completions
            final boolean stream = body.optBoolean("stream", false);
            String model = body.optString("model", "");
            if (model.isEmpty()) {
                java.util.List<String> models = brain.engine().models();
                model = models.isEmpty() ? config.assistantName.toLowerCase(Locale.ROOT) : models.get(0);
            }
            final String completionId = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "").substring(0, 24);
            final long created = System.currentTimeMillis() / 1000L;
            if (!stream) {
                Brain.ReplyResult result = brain.reply(conversationId, messages);
                int words = result.text.trim().isEmpty() ? 0 : result.text.trim().split("\\s+").length;
                JSONObject message = new JSONObject();
                message.put("role", "assistant");
                message.put("content", result.text);
                JSONObject choice = new JSONObject();
                choice.put("index", 0);
                choice.put("message", message);
                choice.put("finish_reason", "stop");
                JSONArray choices = new JSONArray();
                choices.put(choice);
                JSONObject usage = new JSONObject();
                usage.put("prompt_tokens", 0);
                usage.put("completion_tokens", words);
                usage.put("total_tokens", words);
                JSONObject payload = new JSONObject();
                payload.put("id", completionId);
                payload.put("object", "chat.completion");
                payload.put("created", created);
                payload.put("model", model);
                payload.put("choices", choices);
                payload.put("usage", usage);
                sendJson(req, out, 200, payload);
                return;
            }
            beginChunked(req, out, "text/event-stream; charset=utf-8");
            final String finalModel = model;
            try {
                brain.replyEvents(conversationId, messages, new Brain.Sink() {
                    @Override public void text(String chunk) throws IOException {
                        if (chunk == null || chunk.isEmpty()) return;
                        JSONObject delta = new JSONObject();
                        try { delta.put("content", chunk); }
                        catch (Exception e) { throw new IOException("encode failed", e); }
                        writeChunk(out, "data: " + sseChunk(completionId, created, finalModel, delta, null) + "\n\n");
                    }
                    @Override public void event(JSONObject event) { }
                });
                writeChunk(out, "data: " + sseChunk(completionId, created, finalModel, new JSONObject(), "stop") + "\n\n");
                writeChunk(out, "data: [DONE]\n\n");
            } catch (IOException e) {
                return;
            } catch (Exception e) {
                JSONObject err = new JSONObject();
                JSONObject inner = new JSONObject();
                inner.put("message", "Internal server error");
                inner.put("type", "aran_error");
                err.put("error", inner);
                writeChunk(out, "data: " + err + "\n\n");
                writeChunk(out, "data: [DONE]\n\n");
            }
            endChunked(out);
            return;
        }

        Matcher m = Pattern.compile("/v1/approvals/([A-Za-z0-9_-]+)/(approve|deny)").matcher(req.path);
        if (m.matches()) {
            guard(req, true);
            jsonBody(req);
            JSONObject result = brain.resolveApproval(m.group(1), m.group(2).equals("approve"));
            if (!result.optBoolean("ok", false)) throw new HttpFail(404, result.optString("error", "Not found"));
            sendJson(req, out, 200, result);
            return;
        }
        throw new HttpFail(404, "Not found");
    }

    private static String sseChunk(String id, long created, String model, JSONObject delta, String finishReason) {
        try {
            JSONObject choice = new JSONObject();
            choice.put("index", 0);
            choice.put("delta", delta);
            choice.put("finish_reason", finishReason == null ? JSONObject.NULL : finishReason);
            JSONArray choices = new JSONArray();
            choices.put(choice);
            JSONObject chunk = new JSONObject();
            chunk.put("id", id);
            chunk.put("object", "chat.completion.chunk");
            chunk.put("created", created);
            chunk.put("model", model);
            chunk.put("choices", choices);
            return chunk.toString();
        } catch (Exception e) { return "{}"; }
    }
}
