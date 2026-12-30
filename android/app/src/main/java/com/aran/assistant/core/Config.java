package com.aran.assistant.core;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/** Runtime configuration shared by the Android app and the JVM test-suite. */
public class Config {
    public static final String VERSION = "0.1.0-android";

    public String assistantName = "Aran";
    public String wakeWord = "aran";
    public String callMe = "boss";
    public String creator = "";
    public File workspace;
    public File home;
    public File notesDir;
    public final Provider cloud = new Provider("cloud", "http://127.0.0.1:20128/v1", "aran-free", "");
    public final Provider local = new Provider("local", "http://127.0.0.1:11434/v1", "qwen3.5:2b", "");
    public int maxToolRounds = 8;
    public int maxTokens = 700;
    public int timeoutSeconds = 60;

    public static class Provider {
        public String name;
        public String baseUrl;
        public String model;
        public String apiKey;
        public boolean enabled = true;
        public String reasoningEffort;

        public Provider(String name, String baseUrl, String model, String apiKey) {
            this.name = name;
            this.baseUrl = baseUrl;
            this.model = model;
            this.apiKey = apiKey == null ? "" : apiKey;
            this.reasoningEffort = "cloud".equals(name) ? "none" : "";
        }

        public String cleanBaseUrl() {
            String url = baseUrl == null ? "" : baseUrl.trim();
            while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
            return url;
        }

        public boolean usable() {
            return enabled && !cleanBaseUrl().isEmpty() && model != null && !model.trim().isEmpty();
        }

        public JSONObject publicJson() {
            JSONObject obj = new JSONObject();
            try {
                obj.put("name", name);
                obj.put("base_url", cleanBaseUrl());
                obj.put("model", model);
                obj.put("enabled", enabled);
                obj.put("has_api_key", apiKey != null && !apiKey.isEmpty());
            } catch (Exception ignored) { }
            return obj;
        }
    }

    public List<Provider> providers() {
        List<Provider> out = new ArrayList<>();
        if (cloud.usable()) out.add(cloud);
        if (local.usable()) out.add(local);
        return out;
    }

    public List<String> secretValues() {
        Set<String> values = new LinkedHashSet<>();
        if (cloud.apiKey != null && cloud.apiKey.trim().length() >= 6) values.add(cloud.apiKey.trim());
        if (local.apiKey != null && local.apiKey.trim().length() >= 6) values.add(local.apiKey.trim());
        List<String> sorted = new ArrayList<>(values);
        sorted.sort((a, b) -> b.length() - a.length());
        return sorted;
    }

    public void ensureDirs() {
        if (home != null) home.mkdirs();
        if (notesDir != null) notesDir.mkdirs();
        if (workspace != null) workspace.mkdirs();
    }
}
