package com.aran.assistant.app;

import android.content.Context;
import android.content.SharedPreferences;

import com.aran.assistant.core.Config;

import java.io.File;

/** Loads/saves Aran settings from SharedPreferences. */
public final class AppConfig {
    private static final String PREFS = "aran_settings";

    private AppConfig() { }

    public static Config load(Context context) {
        SharedPreferences p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        Config cfg = new Config();
        File files = context.getFilesDir();
        File ext = context.getExternalFilesDir(null);
        cfg.home = files;
        cfg.workspace = ext != null ? ext : files;
        cfg.notesDir = new File(files, "notes");
        cfg.ensureDirs();
        cfg.cloud.baseUrl = p.getString("cloud_url", "http://127.0.0.1:20128/v1");
        cfg.cloud.model = p.getString("cloud_model", "aran-free");
        cfg.cloud.apiKey = p.getString("cloud_key", "");
        cfg.local.baseUrl = p.getString("local_url", "http://127.0.0.1:11434/v1");
        cfg.local.model = p.getString("local_model", "qwen3.5:2b");
        cfg.local.apiKey = p.getString("local_key", "");
        cfg.callMe = p.getString("call_me", "boss");
        cfg.assistantName = "Aran";
        cfg.wakeWord = "aran";
        refreshEnabled(cfg);
        return cfg;
    }

    /** Recompute provider enabled flags from the URL/model fields (call after editing them). */
    public static void refreshEnabled(Config cfg) {
        cfg.cloud.enabled = true;
        cfg.local.enabled = true;
        cfg.cloud.enabled = cfg.cloud.usable();
        cfg.local.enabled = cfg.local.usable();
    }

    public static void save(Context context, Config cfg) {
        SharedPreferences.Editor e = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putString("cloud_url", cfg.cloud.baseUrl == null ? "" : cfg.cloud.baseUrl.trim());
        e.putString("cloud_model", cfg.cloud.model == null ? "" : cfg.cloud.model.trim());
        e.putString("cloud_key", cfg.cloud.apiKey == null ? "" : cfg.cloud.apiKey.trim());
        e.putString("local_url", cfg.local.baseUrl == null ? "" : cfg.local.baseUrl.trim());
        e.putString("local_model", cfg.local.model == null ? "" : cfg.local.model.trim());
        e.putString("local_key", cfg.local.apiKey == null ? "" : cfg.local.apiKey.trim());
        e.putString("call_me", cfg.callMe == null ? "" : cfg.callMe.trim());
        e.apply();
    }
}
