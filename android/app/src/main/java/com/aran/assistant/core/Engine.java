package com.aran.assistant.core;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/** OpenAI-compatible HTTP engine layer with cloud -> local fallback. */
public final class Engine {
    private Engine() { }

    public static class EngineException extends Exception {
        public EngineException(String message) { super(message); }
    }

    public interface StreamSink {
        void onDelta(String text) throws IOException;
    }

    public static class OpenAICompatEngine {
        public final Config.Provider provider;
        private final int timeoutMs;

        public OpenAICompatEngine(Config.Provider provider, int timeoutSeconds) {
            this.provider = provider;
            this.timeoutMs = Math.max(2, timeoutSeconds) * 1000;
        }

        private JSONObject body(JSONArray messages, JSONArray tools, boolean stream, Integer maxTokens) {
            JSONObject body = new JSONObject();
            try {
                body.put("model", provider.model);
                body.put("messages", messages);
                body.put("max_tokens", maxTokens == null ? 700 : maxTokens);
                body.put("stream", stream);
                if (tools != null && tools.length() > 0) body.put("tools", tools);
                if (provider.reasoningEffort != null && !provider.reasoningEffort.isEmpty())
                    body.put("reasoning_effort", provider.reasoningEffort);
            } catch (Exception e) { throw new RuntimeException(e); }
            return body;
        }

        private HttpURLConnection connect(String path, JSONObject body, String accept) throws EngineException {
            String base = provider.cleanBaseUrl();
            if (base.isEmpty()) throw new EngineException(provider.name + " has no base URL");
            try {
                URL url = new URL(base + "/" + path);
                HttpURLConnection conn = (HttpURLConnection) url.openConnection();
                conn.setConnectTimeout(Math.min(timeoutMs, 15000));
                conn.setReadTimeout(timeoutMs);
                conn.setRequestMethod("POST");
                conn.setDoOutput(true);
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("Content-Type", "application/json");
                conn.setRequestProperty("Accept", accept);
                conn.setRequestProperty("User-Agent", "Aran/0.1-android");
                if (provider.apiKey != null && !provider.apiKey.isEmpty())
                    conn.setRequestProperty("Authorization", "Bearer " + provider.apiKey);
                byte[] payload = body.toString().getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(payload.length);
                OutputStream out = conn.getOutputStream();
                try { out.write(payload); } finally { out.close(); }
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) {
                    String detail = readError(conn);
                    conn.disconnect();
                    throw new EngineException(provider.name + " HTTP " + code + (detail.isEmpty() ? "" : ": " + detail));
                }
                return conn;
            } catch (EngineException e) {
                throw e;
            } catch (IOException e) {
                throw new EngineException(provider.name + " unreachable: " + e.getMessage());
            }
        }

        private String readError(HttpURLConnection conn) {
            String raw = "";
            try {
                InputStream es = conn.getErrorStream();
                if (es != null) {
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = es.read(buf)) != -1 && out.size() < 4000) out.write(buf, 0, n);
                    es.close();
                    raw = new String(out.toByteArray(), StandardCharsets.UTF_8);
                }
            } catch (IOException ignored) { }
            String detail = raw;
            try {
                JSONObject obj = new JSONObject(raw);
                Object err = obj.opt("error");
                if (err instanceof JSONObject) {
                    JSONObject eo = (JSONObject) err;
                    detail = eo.optString("message", eo.optString("code", raw));
                } else if (err != null && !JSONObject.NULL.equals(err)) {
                    detail = String.valueOf(err);
                } else if (obj.has("detail")) {
                    detail = obj.optString("detail", raw);
                }
            } catch (Exception ignored) { }
            detail = detail.replaceAll("\\s+", " ").trim();
            return detail.length() > 240 ? detail.substring(0, 240) : detail;
        }

        public JSONObject chat(JSONArray messages, JSONArray tools, Integer maxTokens) throws EngineException {
            JSONObject body = body(messages, tools, false, maxTokens);
            HttpURLConnection conn = connect("chat/completions", body, "application/json");
            try {
                String raw = readAll(conn.getInputStream());
                JSONObject data = new JSONObject(raw);
                JSONArray choices = data.optJSONArray("choices");
                JSONObject choice = choices == null || choices.length() == 0 ? new JSONObject() : choices.optJSONObject(0);
                if (choice == null) choice = new JSONObject();
                JSONObject message = choice.optJSONObject("message");
                if (message == null) throw new EngineException(provider.name + " returned an unexpected response");
                JSONObject out = new JSONObject();
                out.put("role", "assistant");
                out.put("content", message.isNull("content") ? "" : message.optString("content", ""));
                JSONArray calls = message.optJSONArray("tool_calls");
                if (calls != null && calls.length() > 0) out.put("tool_calls", calls);
                return out;
            } catch (EngineException e) {
                throw e;
            } catch (Exception e) {
                throw new EngineException(provider.name + " returned an unexpected response");
            } finally { conn.disconnect(); }
        }

        private static String readAll(InputStream in) throws IOException {
            try {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                return new String(out.toByteArray(), StandardCharsets.UTF_8);
            } finally { in.close(); }
        }

        public JSONObject streamChat(JSONArray messages, JSONArray tools, Integer maxTokens, StreamSink sink)
                throws EngineException {
            JSONObject body = body(messages, tools, true, maxTokens);
            HttpURLConnection conn = connect("chat/completions", body, "text/event-stream");
            StringBuilder content = new StringBuilder();
            TreeMap<Integer, JSONObject> calls = new TreeMap<>();
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    String trimmed = line.trim();
                    if (trimmed.isEmpty()) continue;
                    String dataText;
                    if (trimmed.startsWith("data:")) dataText = trimmed.substring(5).trim();
                    else if (trimmed.startsWith("{")) dataText = trimmed;
                    else continue;
                    if (dataText.equals("[DONE]")) break;
                    JSONObject event;
                    try { event = new JSONObject(dataText); }
                    catch (Exception e) { continue; }
                    if (event.has("error") && !event.isNull("error")) {
                        Object err = event.opt("error");
                        String msg = err instanceof JSONObject ? ((JSONObject) err).optString("message", String.valueOf(err)) : String.valueOf(err);
                        if (msg.length() > 200) msg = msg.substring(0, 200);
                        throw new EngineException(provider.name + " stream error: " + msg);
                    }
                    JSONArray choices = event.optJSONArray("choices");
                    JSONObject choice = choices == null || choices.length() == 0 ? new JSONObject() : choices.optJSONObject(0);
                    if (choice == null) continue;
                    JSONObject delta = choice.optJSONObject("delta");
                    JSONObject message = choice.optJSONObject("message");
                    if (delta == null) delta = message;
                    if (delta != null) {
                        Object piece = delta.opt("content");
                        if (piece instanceof String && !((String) piece).isEmpty()) {
                            content.append((String) piece);
                            try { sink.onDelta((String) piece); }
                            catch (IOException e) { throw new EngineException("client disconnected"); }
                        }
                        JSONArray toolCalls = delta.optJSONArray("tool_calls");
                        if (toolCalls != null) {
                            for (int i = 0; i < toolCalls.length(); i++) {
                                JSONObject tc = toolCalls.optJSONObject(i);
                                if (tc == null) continue;
                                int index = tc.optInt("index", calls.size());
                                JSONObject slot = calls.get(index);
                                if (slot == null) {
                                    slot = new JSONObject();
                                    slot.put("id", "");
                                    slot.put("type", "function");
                                    JSONObject fn = new JSONObject();
                                    fn.put("name", "");
                                    fn.put("arguments", "");
                                    slot.put("function", fn);
                                    calls.put(index, slot);
                                }
                                String tcId = tc.isNull("id") ? "" : tc.optString("id", "");
                                if (!tcId.isEmpty()) slot.put("id", tcId);
                                JSONObject fn = tc.optJSONObject("function");
                                if (fn != null) {
                                    JSONObject sfn = slot.getJSONObject("function");
                                    if (sfn.optString("name", "").isEmpty() && !fn.optString("name", "").isEmpty())
                                        sfn.put("name", fn.optString("name"));
                                    Object args = fn.opt("arguments");
                                    if (args instanceof String) {
                                        sfn.put("arguments", sfn.optString("arguments", "") + (String) args);
                                    } else if (args instanceof JSONObject) {
                                        sfn.put("arguments", args.toString());
                                    }
                                }
                            }
                        }
                    }
                    // Some local servers return the complete message in one non-delta chunk.
                    if (message != null && (delta == null || delta == message)
                            && choice.optJSONObject("delta") == null) {
                        // Already handled above because delta fell back to message.
                    }
                    if ("error".equals(choice.optString("finish_reason", "")))
                        throw new EngineException(provider.name + " stream ended with an error");
                }
            } catch (EngineException e) {
                throw e;
            } catch (Exception e) {
                throw new EngineException(provider.name + " stream failed: " + e.getMessage());
            } finally { conn.disconnect(); }

            JSONObject out = new JSONObject();
            try {
                out.put("role", "assistant");
                out.put("content", content.toString());
                if (!calls.isEmpty()) {
                    JSONArray ordered = new JSONArray();
                    int i = 0;
                    for (Map.Entry<Integer, JSONObject> entry : calls.entrySet()) {
                        JSONObject call = entry.getValue();
                        String callId = call.isNull("id") ? "" : call.optString("id", "");
                        if (callId.isEmpty() || "null".equals(callId)) call.put("id", "call_" + i);
                        ordered.put(call);
                        i++;
                    }
                    out.put("tool_calls", ordered);
                }
            } catch (Exception e) { throw new RuntimeException(e); }
            return out;
        }
    }

    public static class EngineRouter {
        private final Config config;
        private final List<OpenAICompatEngine> engines = new ArrayList<>();

        public EngineRouter(Config config) {
            this.config = config;
            for (Config.Provider provider : config.providers()) {
                engines.add(new OpenAICompatEngine(provider, config.timeoutSeconds));
            }
        }

        public EngineRouter(Config config, List<OpenAICompatEngine> engines) {
            this.config = config;
            this.engines.addAll(engines);
        }

        public JSONObject streamChat(JSONArray messages, JSONArray tools, Integer maxTokens, StreamSink sink)
                throws EngineException {
            if (engines.isEmpty()) throw new EngineException("no model provider configured");
            List<String> errors = new ArrayList<>();
            for (OpenAICompatEngine engine : engines) {
                final boolean[] sent = {false};
                try {
                    return engine.streamChat(messages, tools, maxTokens, piece -> {
                        sent[0] = true;
                        sink.onDelta(piece);
                    });
                } catch (EngineException e) {
                    errors.add(e.getMessage());
                    if (sent[0]) throw new EngineException(join(errors));
                } catch (RuntimeException e) {
                    errors.add(engine.provider.name + " failed: " + e.getClass().getSimpleName());
                    if (sent[0]) throw new EngineException(join(errors));
                }
            }
            throw new EngineException(join(errors));
        }

        public JSONObject chat(JSONArray messages, JSONArray tools, Integer maxTokens) throws EngineException {
            if (engines.isEmpty()) throw new EngineException("no model provider configured");
            List<String> errors = new ArrayList<>();
            for (OpenAICompatEngine engine : engines) {
                try { return engine.chat(messages, tools, maxTokens); }
                catch (EngineException e) { errors.add(e.getMessage()); }
                catch (RuntimeException e) { errors.add(engine.provider.name + " failed: " + e.getClass().getSimpleName()); }
            }
            throw new EngineException(join(errors));
        }

        private static String join(List<String> parts) {
            StringBuilder sb = new StringBuilder();
            for (String p : parts) {
                if (sb.length() > 0) sb.append("; ");
                sb.append(p);
            }
            return sb.length() == 0 ? "no model provider configured" : sb.toString();
        }

        public JSONArray providersStatus() {
            JSONArray out = new JSONArray();
            for (OpenAICompatEngine engine : engines) out.put(engine.provider.publicJson());
            return out;
        }

        public List<String> models() {
            List<String> seen = new ArrayList<>();
            for (OpenAICompatEngine engine : engines) {
                String model = engine.provider.model;
                if (model != null && !model.trim().isEmpty() && !seen.contains(model)) seen.add(model);
            }
            return seen;
        }

        public List<OpenAICompatEngine> engines() { return engines; }
    }
}
