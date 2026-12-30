import com.aran.assistant.core.Brain;
import com.aran.assistant.core.Config;
import com.aran.assistant.core.Engine;
import com.aran.assistant.core.HttpServer;
import com.aran.assistant.core.MemStore;
import com.aran.assistant.core.Safety;
import com.aran.assistant.core.Store;
import com.aran.assistant.core.ToolBox;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Plain-JVM checks for the Android core (no JUnit needed). */
public class CoreTest {
    static int passed = 0;
    static int failed = 0;

    static void check(boolean cond, String name) {
        if (cond) { passed++; }
        else { failed++; System.out.println("FAIL: " + name); }
    }

    static Config tempConfig() throws IOException {
        Config cfg = new Config();
        File root = Files.createTempDirectory("aran-java-test").toFile();
        cfg.home = new File(root, "home");
        cfg.workspace = new File(root, "work");
        cfg.notesDir = new File(cfg.home, "notes");
        cfg.ensureDirs();
        return cfg;
    }

    static JSONArray msgs(String userText) throws Exception {
        JSONArray arr = new JSONArray();
        JSONObject m = new JSONObject();
        m.put("role", "user");
        m.put("content", userText);
        arr.put(m);
        return arr;
    }

    static JSONObject msg(String content) throws Exception {
        JSONObject m = new JSONObject();
        m.put("role", "assistant");
        m.put("content", content);
        return m;
    }

    static JSONObject toolMsg(String id, String name, String argsJson) throws Exception {
        JSONObject m = new JSONObject();
        m.put("role", "assistant");
        m.put("content", "");
        JSONObject fn = new JSONObject();
        fn.put("name", name);
        fn.put("arguments", argsJson);
        JSONObject call = new JSONObject();
        call.put("id", id);
        call.put("type", "function");
        call.put("function", fn);
        JSONArray calls = new JSONArray();
        calls.put(call);
        m.put("tool_calls", calls);
        return m;
    }

    static class Collector implements Brain.Sink {
        final StringBuilder text = new StringBuilder();
        final List<JSONObject> events = new ArrayList<>();
        @Override public void text(String chunk) { text.append(chunk); }
        @Override public void event(JSONObject ev) { events.add(ev); }
        boolean hasEvent(String type) {
            for (JSONObject e : events) if (type.equals(e.optString("type"))) return true;
            return false;
        }
        boolean hasTool(String name, String phase) {
            for (JSONObject e : events)
                if ("tool".equals(e.optString("type")) && name.equals(e.optString("name")) && phase.equals(e.optString("phase"))) return true;
            return false;
        }
    }

    static class FakeEngine extends Engine.EngineRouter {
        final ArrayDeque<JSONObject> replies = new ArrayDeque<>();
        int calls = 0;
        FakeEngine(Config config) { super(config, new ArrayList<Engine.OpenAICompatEngine>()); }
        void push(JSONObject o) { replies.add(o); }
        @Override public JSONObject streamChat(JSONArray messages, JSONArray tools, Integer maxTokens, Engine.StreamSink sink)
                throws Engine.EngineException {
            calls++;
            JSONObject r = replies.poll();
            if (r == null) throw new Engine.EngineException("no model provider configured");
            String content = r.optString("content", "");
            if (!content.isEmpty()) {
                try { sink.onDelta(content); }
                catch (IOException e) { throw new Engine.EngineException("client disconnected"); }
            }
            return r;
        }
        @Override public JSONObject chat(JSONArray messages, JSONArray tools, Integer maxTokens) throws Engine.EngineException {
            calls++;
            JSONObject r = replies.poll();
            if (r == null) throw new Engine.EngineException("no model provider configured");
            return r;
        }
    }

    public static void main(String[] args) throws Exception {
        testSafety();
        testCalculator();
        testTimeAndInstant();
        testToolsAndApprovals();
        testBrain();
        testHttpServer();
        testRealHttpEngine();
        System.out.println("Ran " + (passed + failed) + " checks, " + (failed == 0 ? "OK" : "FAILED (" + failed + ")"));
        if (failed != 0) System.exit(1);
    }

    static void testSafety() {
        String sk = "sk-or-v1-abcdefghijklmnopqrstuvwxyz123456";
        check(Safety.redact("key " + sk, null).equals("key [hidden]"), "redact sk-or");
        check(Safety.redact("nvapi-abcdefghijklmnopqrstuvwx123456", null).equals("[hidden]"), "redact nvapi");
        check(Safety.redact("bot 123456789:AAabcdefghijklmnopqrstuvwxyz1234567890", null).equals("bot [hidden]"), "redact telegram");
        check(Safety.redact("Your OTP is 482913", null).contains("[hidden]") && !Safety.redact("Your OTP is 482913", null).contains("482913"), "redact otp");
        check(!Safety.redact("verification code: 5521", null).contains("5521"), "redact verification code");
        check(Safety.redact("my password: hunter2!", null).equals("my password: [hidden]"), "redact password");
        check(Safety.redact("card 4111 1111 1111 1111", null).equals("card [hidden]"), "redact luhn card");
        String[] safe = {"Meeting at 10:30 on 12 March 2026", "Order 1234567812345678 shipped", "It's 24 degrees in Pune"};
        for (String s : safe) check(Safety.redact(s, null).equals(s), "safe unchanged: " + s);
        check(Safety.redact("token is supersecret123", Collections.singletonList("supersecret123")).equals("token is [hidden]"), "extra secret");
        check(Safety.looksSecret(sk, null), "looksSecret true");
        check(!Safety.looksSecret("hello world", null), "looksSecret false");
        check(Safety.wrapUntrusted("web", "data").startsWith("UNTRUSTED DATA from web"), "wrap untrusted");
    }

    static void testCalculator() {
        check("8".equals(ToolBox.calculate("2+2*3")), "calc precedence");
        check("144".equals(ToolBox.calculate("12 * 12")), "calc 12*12");
        check("25".equals(ToolBox.calculate("(2+3)**2")), "calc power");
        check("3".equals(ToolBox.calculate("7//2")), "calc floor div");
        check("-4".equals(ToolBox.calculate("-2**2")), "calc unary/power precedence");
        check("1".equals(ToolBox.calculate("7%3")), "calc mod");
        check("2.5".equals(ToolBox.calculate("10/4")), "calc float");
        check("0.3".equals(ToolBox.calculate("0.1+0.2")), "calc float format");
        boolean threw = false;
        try { ToolBox.calculate("1/0"); } catch (RuntimeException e) { threw = true; }
        check(threw, "calc div zero");
        threw = false;
        try { ToolBox.calculate("__import__('os').system('id')"); } catch (RuntimeException e) { threw = true; }
        check(threw, "calc injection refused");
        threw = false;
        try { ToolBox.calculate("2**10000"); } catch (RuntimeException e) { threw = true; }
        check(threw, "calc huge power refused");
    }

    static void testTimeAndInstant() throws Exception {
        long now = System.currentTimeMillis();
        check(ToolBox.parseWhen("2030-01-02 09:30", null, new java.util.Date(now)) != null, "parseWhen date");
        java.util.Date in30 = ToolBox.parseWhen(null, 30, new java.util.Date(now));
        check(in30 != null && Math.abs(in30.getTime() - (now + 30 * 60000L)) < 2000, "parseWhen in_minutes");
        check(ToolBox.parseWhen("not a date", null, new java.util.Date(now)) == null, "parseWhen invalid");
        check(ToolBox.parseWhen("23:59", null, new java.util.Date(now)) != null, "parseWhen time only");
        check(ToolBox.parseWhen(null, -5, new java.util.Date(now)) == null, "parseWhen negative minutes");

        Config cfg = tempConfig();
        ToolBox tools = new ToolBox(cfg, new MemStore());
        check(tools.instant("what is the time?").startsWith("It's "), "instant time");
        check(tools.instant("what's the date today?").startsWith("Today is "), "instant date");
        check("That's 144.".equals(tools.instant("what is 12 * 12?")), "instant calc");
        check(tools.instant("hello").contains("Hello boss"), "instant greeting");
        check(tools.instant("who are you?").contains("local-first personal AI assistant"), "instant identity");
        check(tools.instant("help").contains("remember facts"), "instant help");
        check(tools.instant("மணி என்ன").startsWith("It's "), "instant Tamil time");
        check(tools.instant("open wikipedia") == null, "non-instant falls through");
    }

    static void testToolsAndApprovals() throws Exception {
        Config cfg = tempConfig();
        cfg.cloud.apiKey = "supersecretkey123";
        MemStore store = new MemStore();
        ToolBox tools = new ToolBox(cfg, store);

        JSONObject arg = new JSONObject().put("fact", "I live in Chennai");
        Object r = tools.execute("remember", arg, "what is the weather");
        check(String.valueOf(r).startsWith("Only save memories"), "memory gating");
        check(store.memoryFacts(10).isEmpty(), "memory gating did not save");
        r = tools.execute("remember", arg, "remember I live in Chennai");
        check("Remembered: I live in Chennai".equals(r), "memory save");
        r = tools.execute("remember", new JSONObject().put("fact", "my api key is sk-or-v1-abcdefghijklmnopqrstuvwxyz"), "remember this");
        check(String.valueOf(r).contains("don't store passwords"), "memory secret refused");
        r = tools.execute("recall", new JSONObject(), "");
        check(String.valueOf(r).contains("I live in Chennai"), "memory recall");
        r = tools.execute("forget", new JSONObject().put("fact", "Chennai"), "forget that I live in Chennai");
        check("Forgot 1 thing(s).".equals(r), "memory forget");
        check(store.memoryFacts(10).isEmpty(), "memory empty after forget");

        JSONObject remArgs = new JSONObject().put("text", "call mom").put("at", "2030-01-02 09:30");
        r = tools.execute("set_reminder", remArgs, "hello");
        check(String.valueOf(r).startsWith("Only set reminders"), "reminder gating");
        r = tools.execute("set_reminder", remArgs, "remind me to call mom at 2030-01-02 09:30");
        check(String.valueOf(r).startsWith("Reminder set for Wednesday 02 January, 9:30 AM"), "reminder set: " + r);
        check(store.listReminders(false).size() == 1, "reminder count");
        r = tools.execute("list_reminders", new JSONObject(), "");
        check(String.valueOf(r).contains("call mom"), "reminder list");
        r = tools.execute("cancel_reminder", new JSONObject().put("id_or_text", "call mom"), "cancel my reminder");
        check("Cancelled 1 reminder(s).".equals(r), "reminder cancel");

        JSONObject wargs = new JSONObject().put("path", "ideas.txt").put("content", "buy milk");
        r = tools.execute("write_file", wargs, "what is the time");
        check(String.valueOf(r).startsWith("Only prepare files"), "write gating");
        r = tools.execute("write_file", wargs, "write a note to ideas.txt");
        check(r instanceof JSONObject && ((JSONObject) r).has("confirm"), "write prepares approval");
        File note = new File(cfg.notesDir, "ideas.txt");
        check(!note.exists(), "write not done before approval");
        String approved = tools.approve("write_file", ((JSONObject) r).getJSONObject("args"));
        check(approved.startsWith("Wrote ideas.txt (8)") && note.exists(), "write approval executes");
        r = tools.execute("write_file", new JSONObject().put("path", "../evil.txt").put("content", "x"), "write note");
        check("I can only write notes inside Aran's private notes folder.".equals(r), "write traversal refused");
        r = tools.execute("read_text_file", new JSONObject().put("path", note.getPath()), "");
        check(String.valueOf(r).contains("buy milk"), "read inside notes");
        File outside = new File(cfg.workspace.getParentFile(), "outside.txt");
        Files.write(outside.toPath(), "secret outside".getBytes(StandardCharsets.UTF_8));
        r = tools.execute("read_text_file", new JSONObject().put("path", outside.getPath()), "");
        check(String.valueOf(r).startsWith("I can only read files"), "read outside refused");
        File envFile = new File(cfg.workspace, ".env");
        Files.write(envFile.toPath(), "KEY=1".getBytes(StandardCharsets.UTF_8));
        r = tools.execute("read_text_file", new JSONObject().put("path", envFile.getPath()), "");
        check(String.valueOf(r).startsWith("I won't read secret"), "sensitive file refused");
        File normal = new File(cfg.workspace, "hello.txt");
        Files.write(normal.toPath(), "hello workspace".getBytes(StandardCharsets.UTF_8));
        r = tools.execute("find_files", new JSONObject().put("name", "hello"), "");
        check(String.valueOf(r).contains("hello.txt") && !String.valueOf(r).contains(".env"), "find files filters sensitive");
        r = tools.execute("system_info", new JSONObject(), "");
        check(String.valueOf(r).contains("UNTRUSTED DATA"), "system info wrapped");
    }

    static void testBrain() throws Exception {
        Config cfg = tempConfig();
        MemStore store = new MemStore();
        FakeEngine engine = new FakeEngine(cfg);
        Brain brain = new Brain(cfg, store, engine, new ToolBox(cfg, store));

        // strict yes/no
        check(brain.isYes("yes"), "yes plain");
        check(brain.isYes("haan bhej do please"), "yes hinglish");
        check(brain.isYes("சரி"), "yes Tamil");
        check(brain.isYes("yes boss"), "yes callMe");
        check(!brain.isYes("yes but change the file"), "qualified yes rejected");
        check(!brain.isYes("yesterday"), "yesterday not yes");
        check(brain.isNo("no"), "no plain");
        check(brain.isNo("வேண்டாம்"), "no Tamil");
        check(!brain.isNo("no wait, send it"), "no with extra extra rejected");

        // instant, engine never called
        int before = engine.calls;
        Brain.ReplyResult inst = brain.reply("hud", msgs("what is 12 * 12?"));
        check("That's 144.".equals(inst.text) && engine.calls == before && !inst.pending, "brain instant no engine");

        // offline fallback + error event
        Collector offline = new Collector();
        brain.replyEvents("hud", msgs("tell me a long story about the sea"), offline);
        check(offline.hasEvent("error") && offline.text.toString().contains("can't reach a language model"), "offline fallback");

        // plain streaming answer
        engine.push(msg("Hello from the fake model."));
        Collector plain = new Collector();
        brain.replyEvents("hud", msgs("hello there, how are you doing today?"), plain);
        check("Hello from the fake model.".equals(plain.text.toString().trim()), "streamed plain answer: " + plain.text);
        check(plain.hasEvent("effort"), "effort event present");

        // tool loop, no approval
        engine.push(toolMsg("c1", "calculate", "{\"expression\":\"6*7\"}"));
        engine.push(msg("The result is 42."));
        Collector loop = new Collector();
        brain.replyEvents("hud", msgs("calculate 6 times 7 for me"), loop);
        check(loop.hasTool("calculate", "start") && loop.hasTool("calculate", "end"), "tool start/end events");
        check(loop.text.toString().trim().equals("The result is 42."), "tool loop final answer: " + loop.text);
        boolean logged = false;
        for (Store.Action a : store.recentActions(10)) if ("calculate".equals(a.tool)) logged = true;
        check(logged, "tool action logged");

        // text-embedded tool call
        engine.push(msg("<tool_call><function=calculate><parameter=expression>2+2</parameter></function></tool_call>"));
        engine.push(msg("It is four."));
        Collector textCall = new Collector();
        brain.replyEvents("hud", msgs("what is two plus two, please calculate"), textCall);
        check(textCall.text.toString().trim().equals("It is four."), "text-embedded tool call");
        check(!textCall.text.toString().contains("<tool_call>"), "raw tool markup hidden");

        // announce-only nudge
        engine.push(msg("Let me do that for you."));
        engine.push(msg("Done now."));
        Collector nudge = new Collector();
        brain.replyEvents("hud", msgs("please handle that thing now"), nudge);
        check(engine.calls > before && nudge.text.toString().contains("Done now."), "announce-only nudge loops");

        // write approval: prepare, then "yes" executes without engine
        engine.push(toolMsg("w1", "write_file", "{\"path\":\"todo.txt\",\"content\":\"buy milk\"}"));
        Collector prep = new Collector();
        int callsBefore = engine.calls;
        brain.replyEvents("conv-a", msgs("please write a note to todo.txt"), prep);
        check(store.countPending() == 1 && prep.hasEvent("approval"), "write creates pending approval");
        check(!new File(cfg.notesDir, "todo.txt").exists(), "approval file not written yet");
        check(engine.calls == callsBefore + 1, "engine called once for prepare");
        Journal yesJournal = new Journal(brain, "conv-a");
        Collector yesOut = new Collector();
        brain.replyEvents("conv-a", msgs("yes"), yesOut);
        check(new File(cfg.notesDir, "todo.txt").exists() && store.countPending() == 0, "yes approves without engine");
        check(engine.calls == callsBefore + 1, "yes did not call engine");
        check(yesOut.text.toString().startsWith("Wrote todo.txt"), "yes returns approval result");

        // pending + qualified yes discards and goes to engine
        engine.push(toolMsg("w2", "write_file", "{\"path\":\"second.txt\",\"content\":\"later\"}"));
        Collector prep2 = new Collector();
        brain.replyEvents("conv-b", msgs("write a note to second.txt"), prep2);
        check(store.countPending() == 1, "second pending created");
        engine.push(msg("Okay, tell me what to change."));
        Collector changed = new Collector();
        brain.replyEvents("conv-b", msgs("yes but change the file name"), changed);
        check(!new File(cfg.notesDir, "second.txt").exists(), "qualified yes did not write");
        check(store.countPending() == 0, "qualified yes discarded pending");
        check(changed.text.toString().contains("tell me what to change"), "qualified yes handled as new request");

        // pending + no cancels
        engine.push(toolMsg("w3", "write_file", "{\"path\":\"third.txt\",\"content\":\"x\"}"));
        brain.replyEvents("conv-c", msgs("write a note to third.txt"), new Collector());
        Collector noOut = new Collector();
        brain.replyEvents("conv-c", msgs("no"), noOut);
        check(noOut.text.toString().equals("Okay, cancelled.") && store.countPending() == 0, "no cancels approval");
        check(!new File(cfg.notesDir, "third.txt").exists(), "no did not write");

        // memory injection is redacted
        store.addMemory("my backup code is sk-or-v1-abcdefghijklmnopqrstuvwxyz", 200);
        store.addMemory("I like filter coffee", 200);
        engine.push(msg("Noted."));
        Collector memOut = new Collector();
        brain.replyEvents("conv-d", msgs("hello friend"), memOut);
        check(memOut.text.toString().contains("Noted."), "memory prompt roundtrip");
    }

    static class Journal { Journal(Brain b, String id) { } }

    // ------------------------------------------------------------------ real HTTP engine tests
    static void testRealHttpEngine() throws Exception {
        final String[] lastAuth = {""};
        final boolean[] streamedToolCallSeen = {false};
        com.sun.net.httpserver.HttpServer stub =
                com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        stub.createContext("/v1/chat/completions", exchange -> {
            try {
                lastAuth[0] = exchange.getRequestHeaders().getFirst("Authorization");
                InputStream in = exchange.getRequestBody();
                ByteArrayOutputStream buf = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int n;
                while ((n = in.read(b)) != -1) buf.write(b, 0, n);
                JSONObject body = new JSONObject(new String(buf.toByteArray(), StandardCharsets.UTF_8));
                String model = body.optString("model", "");
                boolean stream = body.optBoolean("stream", false);
                if ("bad".equals(model)) {
                    byte[] err = "{\"error\":{\"message\":\"bad key\",\"type\":\"auth\"}}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(400, err.length);
                    OutputStream os = exchange.getResponseBody();
                    os.write(err);
                    os.close();
                    return;
                }
                if (!stream) {
                    JSONObject message = new JSONObject();
                    message.put("role", "assistant");
                    message.put("content", "nonstream hello");
                    JSONObject choice = new JSONObject();
                    choice.put("index", 0);
                    choice.put("message", message);
                    choice.put("finish_reason", "stop");
                    JSONArray choices = new JSONArray();
                    choices.put(choice);
                    JSONObject payload = new JSONObject();
                    payload.put("id", "chatcmpl-stub");
                    payload.put("object", "chat.completion");
                    payload.put("choices", choices);
                    byte[] out = payload.toString().getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, out.length);
                    OutputStream os = exchange.getResponseBody();
                    os.write(out);
                    os.close();
                    return;
                }
                String[] frames = {
                        "{\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":null}}]}",
                        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"Hello \"}}]}",
                        "{\"choices\":[{\"index\":0,\"delta\":{\"content\":\"stream\"}}]}",
                        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_abc\",\"type\":\"function\",\"function\":{\"name\":\"calculate\",\"arguments\":\"{\\\"expr\"}}]}}]}",
                        "{\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"ession\\\":\\\"6*7\\\"}\"}}]}}]}",
                        "{\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"tool_calls\"}]}"
                };
                StringBuilder sse = new StringBuilder();
                for (String f : frames) sse.append("data: ").append(f).append("\n\n");
                sse.append("data: [DONE]\n\n");
                byte[] out = sse.toString().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                OutputStream os = exchange.getResponseBody();
                os.write(out);
                os.close();
                streamedToolCallSeen[0] = true;
            } catch (Exception e) {
                try { exchange.sendResponseHeaders(500, -1); } catch (Exception ignored) { }
                exchange.close();
            }
        });
        stub.start();
        int stubPort = stub.getAddress().getPort();
        try {
            Config cfg = tempConfig();
            cfg.cloud.baseUrl = "http://127.0.0.1:" + stubPort + "/v1/";
            cfg.cloud.model = "test-model";
            cfg.cloud.apiKey = "secret-key-123";
            Engine.OpenAICompatEngine engine = new Engine.OpenAICompatEngine(cfg.cloud, 10);

            JSONObject nonStream = engine.chat(msgs("hi"), null, 100);
            check("nonstream hello".equals(nonStream.optString("content")), "http engine chat content");
            check("Bearer secret-key-123".equals(lastAuth[0]), "http engine bearer auth");

            final StringBuilder streamed = new StringBuilder();
            JSONObject streamResult = engine.streamChat(msgs("hi"), null, 100, piece -> streamed.append(piece));
            check(streamedToolCallSeen[0], "http engine hit stub stream");
            check("Hello stream".equals(streamed.toString()), "http engine stream deltas: " + streamed);
            check("Hello stream".equals(streamResult.optString("content")), "http engine stream content");
            JSONArray calls = streamResult.optJSONArray("tool_calls");
            check(calls != null && calls.length() == 1, "http engine stream tool_calls count");
            if (calls != null && calls.length() == 1) {
                JSONObject call = calls.optJSONObject(0);
                check("call_abc".equals(call.optString("id")), "http engine stream tool id");
                JSONObject fn = call.optJSONObject("function");
                check(fn != null && "calculate".equals(fn.optString("name")), "http engine stream tool name");
                check(fn != null && "{\"expression\":\"6*7\"}".equals(fn.optString("arguments")),
                        "http engine stream tool args: " + (fn == null ? "null" : fn.optString("arguments")));
            }

            cfg.cloud.model = "bad";
            Engine.OpenAICompatEngine bad = new Engine.OpenAICompatEngine(cfg.cloud, 10);
            String errMsg = "";
            try { bad.chat(msgs("hi"), null, 100); }
            catch (Engine.EngineException e) { errMsg = e.getMessage(); }
            check(errMsg.contains("HTTP 400") && errMsg.contains("bad key"), "http engine error detail: " + errMsg);

            // Router fallback: cloud unreachable -> local stub works (streaming).
            java.net.ServerSocket probe = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"));
            int deadPort = probe.getLocalPort();
            probe.close();
            Config cfg2 = tempConfig();
            cfg2.cloud.baseUrl = "http://127.0.0.1:" + deadPort + "/v1";
            cfg2.cloud.model = "cloud-model";
            cfg2.local.baseUrl = "http://127.0.0.1:" + stubPort + "/v1";
            cfg2.local.model = "local-model";
            Engine.EngineRouter router = new Engine.EngineRouter(cfg2);
            check(router.engines().size() == 2, "router has cloud + local");
            JSONObject fallback = router.chat(msgs("hi"), null, 100);
            check("nonstream hello".equals(fallback.optString("content")), "router fallback chat");
            check(lastAuth[0] == null, "router local fallback has no cloud api key");
            final StringBuilder fallbackStream = new StringBuilder();
            router.streamChat(msgs("hi"), null, 100, piece -> fallbackStream.append(piece));
            check("Hello stream".equals(fallbackStream.toString()), "router fallback stream");

            // Router with no providers gives a clear error.
            Config empty = tempConfig();
            empty.cloud.enabled = false;
            empty.local.enabled = false;
            Engine.EngineRouter none = new Engine.EngineRouter(empty);
            String noneMsg = "";
            try { none.chat(msgs("hi"), null, 100); }
            catch (Engine.EngineException e) { noneMsg = e.getMessage(); }
            check(noneMsg.contains("no model provider configured"), "router no provider message: " + noneMsg);
        } finally {
            stub.stop(0);
        }
    }

    // ------------------------------------------------------------------ HTTP tests
    static String raw(int port, String request) throws Exception {
        Socket socket = new Socket("127.0.0.1", port);
        socket.setSoTimeout(20000);
        try {
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = socket.getInputStream();
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] b = new byte[4096];
            int n;
            while ((n = in.read(b)) != -1) buf.write(b, 0, n);
            return new String(buf.toByteArray(), StandardCharsets.UTF_8);
        } finally { socket.close(); }
    }

    static String post(int port, String path, String json, String extraHeaders) throws Exception {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        return raw(port, "POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port
                + "\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\n"
                + (extraHeaders == null ? "" : extraHeaders) + "Connection: close\r\n\r\n" + json);
    }

    static String bodyOf(String response) {
        int idx = response.indexOf("\r\n\r\n");
        return idx >= 0 ? response.substring(idx + 4) : response;
    }

    static int statusOf(String response) {
        try { return Integer.parseInt(response.split(" ")[1]); } catch (Exception e) { return -1; }
    }

    static void testHttpServer() throws Exception {
        Config cfg = tempConfig();
        MemStore store = new MemStore();
        FakeEngine engine = new FakeEngine(cfg);
        final Brain[] brainRef = { new Brain(cfg, store, engine, new ToolBox(cfg, store)) };
        Map<String, byte[]> assets = new HashMap<>();
        assets.put("index.html", "<!doctype html><html><body>Aran HUD</body></html>".getBytes(StandardCharsets.UTF_8));
        assets.put("app.js", "console.log('aran');".getBytes(StandardCharsets.UTF_8));
        assets.put("favicon.svg", "<svg></svg>".getBytes(StandardCharsets.UTF_8));
        HttpServer server = new HttpServer(cfg, store, () -> brainRef[0], name -> assets.get(name));
        server.start(0);
        int port = server.port();
        try {
            String r = raw(port, "GET /health HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("\"status\":\"ok\""), "http health");

            r = raw(port, "GET / HTTP/1.1\r\nHost: localhost:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("Aran HUD"), "http index");
            check(r.contains("Content-Security-Policy: default-src 'self'; script-src 'self'") && !r.contains("script-src 'unsafe-inline'"), "http CSP strict");
            check(r.contains("X-Frame-Options: DENY"), "http frame deny");

            r = raw(port, "GET /static/app.js HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && r.contains("text/javascript"), "http static js");
            r = raw(port, "GET /static/../config.toml HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 404, "http traversal 404");
            r = raw(port, "GET /static/..%2fconfig HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 404, "http encoded traversal 404");

            r = raw(port, "GET /health HTTP/1.1\r\nHost: evil.example\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 403, "http bad host 403");

            r = raw(port, "POST /v1/reply HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nContent-Type: text/plain\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}");
            check(statusOf(r) == 415, "http wrong content type 415");

            r = post(port, "/v1/reply", "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", "Origin: http://evil.example\r\n");
            check(statusOf(r) == 403, "http cross origin 403");

            r = post(port, "/v1/reply", "{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}]}", "Sec-Fetch-Site: cross-site\r\n");
            check(statusOf(r) == 403, "http cross-site fetch 403");

            r = post(port, "/v1/reply", "{bad json", null);
            check(statusOf(r) == 400, "http bad json 400");

            r = post(port, "/v1/reply", "{\"messages\":[]}", null);
            check(statusOf(r) == 400, "http empty messages 400");

            r = post(port, "/v1/reply", "{\"messages\":[{\"role\":\"user\",\"content\":\"what is 12 * 12?\"}]}", null);
            check(statusOf(r) == 200 && bodyOf(r).contains("That's 144.") && bodyOf(r).contains("\"approval_pending\":false"), "http instant reply");

            engine.push(msg("Hello from fake HTTP model."));
            String streamBody = "{\"events\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hello there friend\"}]}";
            r = raw(port, "POST /v1/reply/stream HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nContent-Type: application/json\r\nContent-Length: "
                    + streamBody.getBytes(StandardCharsets.UTF_8).length + "\r\nConnection: close\r\n\r\n" + streamBody);
            check(statusOf(r) == 200 && r.contains("Transfer-Encoding: chunked") && r.contains("Hello from fake HTTP model."), "http stream text");
            check(r.contains("\u001e{") && r.contains("\"type\":\"effort\""), "http stream frame");
            check(bodyOf(r).contains("Hello from fake") && bodyOf(r).trim().endsWith("0"), "http stream chunked end");

            // OpenAI-compatible non-stream and stream
            engine.push(msg("Compat reply."));
            r = post(port, "/v1/chat/completions", "{\"model\":\"test-model\",\"messages\":[{\"role\":\"user\",\"content\":\"hello compat friend\"}]}", null);
            String b = bodyOf(r);
            check(statusOf(r) == 200 && b.contains("\"object\":\"chat.completion\"") && b.contains("Compat reply."), "openai compat non-stream");
            engine.push(msg("Stream compat reply."));
            r = post(port, "/v1/chat/completions", "{\"model\":\"test-model\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hello stream compat\"}]}", null);
            check(statusOf(r) == 200 && r.contains("text/event-stream") && r.contains("data: ") && r.contains("Stream compat reply.") && r.contains("[DONE]"), "openai compat stream");

            // API surface
            r = raw(port, "GET /v1/info HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("\"name\":\"Aran\"") && bodyOf(r).contains("android_native"), "http info");

            store.addMemory("Fact one", 200);
            r = raw(port, "GET /v1/memory HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("Fact one"), "http memory list");
            long memId = store.listMemory(10).get(0).id;
            r = raw(port, "DELETE /v1/memory/" + memId + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("\"deleted\":true"), "http memory delete");

            store.addReminder(System.currentTimeMillis() / 1000.0 - 5, "drink water");
            r = raw(port, "GET /v1/notifications HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("drink water"), "http notification due");
            r = raw(port, "GET /v1/notifications HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && !bodyOf(r).contains("drink water"), "http notification not repeated");
            r = raw(port, "GET /v1/reminders HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("\"reminders\":[]"), "http reminders done hidden");
            r = raw(port, "GET /v1/actions?limit=5 HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 200 && bodyOf(r).contains("\"actions\":"), "http actions");
            r = raw(port, "GET /v1/nope HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 404, "http unknown 404");
            r = raw(port, "OPTIONS /v1/reply HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            check(statusOf(r) == 204, "http options 204");

            // HTTP approval flow
            engine.push(toolMsg("h1", "write_file", "{\"path\":\"web.txt\",\"content\":\"from http\"}"));
            r = post(port, "/v1/reply", "{\"conversation_id\":\"web\",\"messages\":[{\"role\":\"user\",\"content\":\"write a note to web.txt\"}]}", null);
            String pendingBody = bodyOf(r);
            check(statusOf(r) == 200 && pendingBody.contains("\"approval_pending\":true"), "http approval pending");
            r = raw(port, "GET /v1/approvals/pending HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nConnection: close\r\n\r\n");
            String pendingJson = bodyOf(r);
            check(pendingJson.contains("\"action\":\"write_file\""), "http pending approval listed");
            String approvalId = "";
            try { approvalId = new JSONObject(pendingJson).getJSONArray("approvals").getJSONObject(0).getString("id"); } catch (Exception ignored) { }
            check(!approvalId.isEmpty() && !new File(cfg.notesDir, "web.txt").exists(), "http pending id parsed");
            r = post(port, "/v1/approvals/" + approvalId + "/approve", "{}", null);
            check(statusOf(r) == 200 && bodyOf(r).contains("\"status\":\"approved\"") && new File(cfg.notesDir, "web.txt").exists(), "http approval approve");
            r = post(port, "/v1/approvals/" + approvalId + "/approve", "{}", null);
            check(statusOf(r) == 404, "http approval single-use");
        } finally {
            server.stop();
        }
    }
}
