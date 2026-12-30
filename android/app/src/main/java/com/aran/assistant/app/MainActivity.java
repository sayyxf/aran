package com.aran.assistant.app;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.aran.assistant.core.Brain;
import com.aran.assistant.core.Config;
import com.aran.assistant.core.Engine;
import com.aran.assistant.core.HttpServer;
import com.aran.assistant.core.ToolBox;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Locale;

/** Single-screen Aran HUD: localhost server + WebView + native voice bridge. */
public class MainActivity extends Activity {
    private static final int REQ_MIC = 7001;
    private static final int BG = 0xFF050A10;

    private Config config;
    private AndroidStore store;
    private volatile Brain brain;
    private Engine.EngineRouter engine;
    private ToolBox toolbox;
    private HttpServer server;
    private WebView webView;
    private String baseUrl = "";
    private AlertDialog settingsDialog;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile boolean destroyed = false;

    // TTS
    private TextToSpeech tts;
    private boolean ttsReady = false;
    private boolean ttsFailed = false;
    private String pendingSpeech;

    // STT
    private static final class ListenSession {
        String id;
        boolean continuous;
        boolean ended;
        SpeechRecognizer recognizer;
    }
    private ListenSession session;
    private boolean micRequestInFlight = false;
    private String pendingMicId;
    private boolean pendingMicContinuous;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Window window = getWindow();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            window.setStatusBarColor(BG);
            window.setNavigationBarColor(BG);
        }
        config = AppConfig.load(this);
        store = new AndroidStore(this);
        rebuildBrain();

        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(BG);
        webView = new WebView(this);
        webView.setBackgroundColor(BG);
        WebSettings ws = webView.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setAllowFileAccess(false);
        ws.setAllowContentAccess(false);
        ws.setJavaScriptCanOpenWindowsAutomatically(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN_MR1) {
            ws.setMediaPlaybackRequiresUserGesture(false);
        }
        ws.setSupportZoom(false);
        ws.setBuiltInZoomControls(false);
        webView.addJavascriptInterface(new Bridge(), "AranNative");
        webView.setWebChromeClient(new WebChromeClient() {
            @Override public boolean onConsoleMessage(ConsoleMessage cm) { return true; }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl() == null ? "" : request.getUrl().toString();
                return !(baseUrl.length() > 0 && url.startsWith(baseUrl));
            }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return !(baseUrl.length() > 0 && url.startsWith(baseUrl));
            }
        });
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        server = new HttpServer(config, store, () -> brain, this::readAsset);
        Thread starter = new Thread(() -> {
            try {
                server.start(HttpServer.DEFAULT_PORT);
                if (destroyed) { server.stop(); return; }
                final String url = "http://127.0.0.1:" + server.port() + "/";
                main.post(() -> {
                    if (destroyed || isFinishing() || webView == null) return;
                    baseUrl = url;
                    webView.loadUrl(url);
                });
            } catch (IOException e) {
                main.post(() -> {
                    if (destroyed || isFinishing()) return;
                    Toast.makeText(MainActivity.this,
                            "Could not start local server: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }, "aran-http-start");
        starter.setDaemon(true);
        starter.start();

        initTts();
        requestMicIfNeeded();

        SharedPreferences prefs = getSharedPreferences("aran_settings", Context.MODE_PRIVATE);
        if (prefs.getBoolean("first_run", true)) {
            prefs.edit().putBoolean("first_run", false).apply();
            Toast.makeText(this, "Aran ready. Tap the gear to connect an AI model.", Toast.LENGTH_LONG).show();
        }
    }

    private byte[] readAsset(String name) {
        if (name == null || name.contains("/") || name.contains("\\") || name.startsWith(".")) return null;
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
            return out.toByteArray();
        } catch (IOException e) {
            return null;
        }
    }

    private void rebuildBrain() {
        engine = new Engine.EngineRouter(config);
        toolbox = new ToolBox(config, store);
        brain = new Brain(config, store, engine, toolbox);
    }

    // ------------------------------------------------------------------ TTS
    private void initTts() {
        tts = new TextToSpeech(this, status -> main.post(() -> {
            if (destroyed) return;
            if (status == TextToSpeech.SUCCESS && tts != null) {
                int res = tts.setLanguage(new Locale("en", "IN"));
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    res = tts.setLanguage(Locale.UK);
                }
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    tts.setLanguage(Locale.US);
                }
                tts.setSpeechRate(1.05f);
                tts.setPitch(0.92f);
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override public void onStart(String utteranceId) { }
                    @Override public void onDone(String utteranceId) { main.post(() -> notifySpeechDone()); }
                    @Override public void onError(String utteranceId) { main.post(() -> notifySpeechDone()); }
                    @Override public void onStop(String utteranceId, boolean interrupted) { }
                });
                ttsReady = true;
                if (pendingSpeech != null) {
                    String text = pendingSpeech;
                    pendingSpeech = null;
                    nativeSpeak(text);
                }
            } else {
                ttsFailed = true;
                notifySpeechDone();
            }
        }));
    }

    private void nativeSpeak(String text) {
        if (text == null || text.trim().isEmpty()) { notifySpeechDone(); return; }
        if (ttsFailed) { notifySpeechDone(); return; }
        if (!ttsReady || tts == null) {
            pendingSpeech = text;
            main.postDelayed(() -> {
                if (pendingSpeech != null && !ttsReady) {
                    pendingSpeech = null;
                    notifySpeechDone();
                }
            }, 5000);
            return;
        }
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "aran-utterance");
    }

    private void notifySpeechDone() {
        if (webView == null) return;
        webView.evaluateJavascript("window.__aranNativeSpeechDone && window.__aranNativeSpeechDone()", null);
    }

    // ------------------------------------------------------------------ STT
    private void requestMicIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            if (!micRequestInFlight) {
                micRequestInFlight = true;
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
            }
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_MIC) return;
        micRequestInFlight = false;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        String id = pendingMicId;
        boolean continuous = pendingMicContinuous;
        pendingMicId = null;
        if (granted) {
            if (id != null) startRecognizer(id, continuous);
        } else if (id != null) {
            dispatchSpeech(id, "error", null, "not-allowed");
            dispatchSpeech(id, "end", null, null);
        }
    }

    private void nativeStartListening(String id, boolean continuous) {
        if (id == null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingMicId = id;
            pendingMicContinuous = continuous;
            requestMicIfNeeded();
            return;
        }
        startRecognizer(id, continuous);
    }

    private void finishSession(ListenSession ls, boolean sendEnd) {
        if (ls == null || ls.ended) return;
        ls.ended = true;
        try { if (ls.recognizer != null) { ls.recognizer.cancel(); ls.recognizer.destroy(); } } catch (Exception ignored) { }
        ls.recognizer = null;
        if (session == ls) session = null;
        if (sendEnd) dispatchSpeech(ls.id, "end", null, null);
    }

    private void startRecognizer(final String id, boolean continuous) {
        if (session != null) finishSession(session, true);
        final ListenSession ls = new ListenSession();
        ls.id = id;
        ls.continuous = continuous;
        session = ls;
        try {
            ls.recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            ls.recognizer.setRecognitionListener(new RecognitionListener() {
                @Override public void onReadyForSpeech(Bundle params) { }
                @Override public void onBeginningOfSpeech() { }
                @Override public void onRmsChanged(float rmsdB) { }
                @Override public void onBufferReceived(byte[] buffer) { }
                @Override public void onEndOfSpeech() { }
                @Override public void onError(int error) {
                    if (session != ls || ls.ended) return;
                    dispatchSpeech(id, "error", null, errorName(error));
                    boolean backoff = error == SpeechRecognizer.ERROR_CLIENT
                            || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                            || error == SpeechRecognizer.ERROR_AUDIO
                            || error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                            || error == SpeechRecognizer.ERROR_NETWORK
                            || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT;
                    if (backoff) {
                        // Slow down the hands-free restart loop when the recognizer is unavailable.
                        main.postDelayed(() -> finishSession(ls, true), 1800);
                    } else {
                        finishSession(ls, true);
                    }
                }
                @Override public void onResults(Bundle results) {
                    if (session != ls || ls.ended) return;
                    ArrayList<String> matches = results == null ? null
                            : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    String text = matches == null || matches.isEmpty() ? "" : matches.get(0);
                    dispatchSpeech(id, "result", text, null);
                    finishSession(ls, true);
                }
                @Override public void onPartialResults(Bundle partialResults) {
                    if (session != ls || ls.ended) return;
                    ArrayList<String> matches = partialResults == null ? null
                            : partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
                    String text = matches == null || matches.isEmpty() ? "" : matches.get(0);
                    dispatchSpeech(id, "partial", text, null);
                }
                @Override public void onEvent(int eventType, Bundle params) { }
            });
            Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
            intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN");
            intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
            intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
            intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            ls.recognizer.startListening(intent);
            main.postDelayed(() -> {
                if (session == ls && !ls.ended) finishSession(ls, true);
            }, 20000);
        } catch (Exception e) {
            dispatchSpeech(id, "error", null, "unknown");
            dispatchSpeech(id, "end", null, null);
            session = null;
        }
    }

    private void nativeStopListening(String id) {
        ListenSession ls = session;
        if (ls == null || id == null || !id.equals(ls.id)) return;
        if (ls.continuous) {
            // Wake-word listeners are cancelled immediately; stopWake() sets wakeEnabled=false.
            finishSession(ls, true);
            return;
        }
        try { if (ls.recognizer != null) ls.recognizer.stopListening(); } catch (Exception ignored) { }
        main.postDelayed(() -> {
            if (session == ls && !ls.ended) finishSession(ls, true);
        }, 2500);
    }

    private void nativeAbortListening(String id) {
        ListenSession ls = session;
        if (ls != null && id != null && id.equals(ls.id)) finishSession(ls, true);
    }

    private static String errorName(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_NO_MATCH:
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "no-speech";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "not-allowed";
            case SpeechRecognizer.ERROR_AUDIO:
                return "audio-capture";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "busy";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "network";
            default:
                return "unknown";
        }
    }

    private void dispatchSpeech(String id, String type, String transcript, String error) {
        if (webView == null) return;
        try {
            JSONObject payload = new JSONObject();
            payload.put("id", id);
            payload.put("type", type);
            if (transcript != null) payload.put("transcript", transcript);
            if (error != null) payload.put("error", error);
            String js = "window.__aranNativeDispatch && window.__aranNativeDispatch(" + payload.toString() + ");";
            webView.evaluateJavascript(js, null);
        } catch (Exception ignored) { }
    }

    // ------------------------------------------------------------------ native bridge
    private class Bridge {
        @JavascriptInterface public boolean isNative() { return true; }
        @JavascriptInterface public void openSettings() { main.post(() -> showSettings()); }
        @JavascriptInterface public void speak(String text) { main.post(() -> nativeSpeak(text)); }
        @JavascriptInterface public void stopSpeaking() {
            main.post(() -> { try { if (tts != null) tts.stop(); } catch (Exception ignored) { } });
        }
        @JavascriptInterface public void startListening(String id, boolean continuous) {
            main.post(() -> nativeStartListening(id, continuous));
        }
        @JavascriptInterface public void stopListening(String id) { main.post(() -> nativeStopListening(id)); }
        @JavascriptInterface public void abortListening(String id) { main.post(() -> nativeAbortListening(id)); }
    }

    // ------------------------------------------------------------------ settings dialog
    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private TextView addLabel(LinearLayout box, String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextColor(0xFF9FD9CF);
        label.setTextSize(13f);
        label.setPadding(0, dp(10), 0, dp(2));
        box.addView(label);
        return label;
    }

    private EditText addField(LinearLayout box, String hint, String value, int inputType) {
        EditText field = new EditText(this);
        field.setHint(hint);
        field.setText(value == null ? "" : value);
        field.setInputType(inputType);
        field.setTextColor(0xFFE0FFF7);
        field.setHintTextColor(0xFF5E8C86);
        field.setTextSize(14f);
        field.setSingleLine(true);
        box.addView(field);
        return field;
    }

    private void showSettings() {
        if (settingsDialog != null && settingsDialog.isShowing()) settingsDialog.dismiss();
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        box.setPadding(pad, dp(6), pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(box);

        int urlType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI;
        int keyType = InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD;
        int textType = InputType.TYPE_CLASS_TEXT;

        addLabel(box, "CLOUD MODEL (OpenAI-compatible)");
        EditText cloudUrl = addField(box, "Base URL, e.g. https://openrouter.ai/api/v1", config.cloud.baseUrl, urlType);
        EditText cloudModel = addField(box, "Model, e.g. aran-free", config.cloud.model, textType);
        EditText cloudKey = addField(box, "API key", config.cloud.apiKey, keyType);

        addLabel(box, "LOCAL MODEL (Ollama / LAN)");
        EditText localUrl = addField(box, "Base URL, e.g. http://192.168.1.10:11434/v1", config.local.baseUrl, urlType);
        EditText localModel = addField(box, "Model, e.g. qwen3.5:2b", config.local.model, textType);
        EditText localKey = addField(box, "API key (optional)", config.local.apiKey, keyType);

        addLabel(box, "ASSISTANT");
        EditText callMe = addField(box, "Call me", config.callMe, textType);

        TextView note = new TextView(this);
        note.setText("Leave a base URL or model empty to turn that provider off. Cloud endpoints should use "
                + "https://. For a model on your Wi-Fi, use your computer's LAN IP and make Ollama listen on "
                + "all interfaces. Settings and keys stay in this app's private storage. Instant commands, "
                + "memory, reminders and files work without any model.");
        note.setTextColor(0xFF8BAFAA);
        note.setTextSize(12f);
        note.setPadding(0, dp(12), 0, 0);
        box.addView(note);

        settingsDialog = new AlertDialog.Builder(this)
                .setTitle("Aran settings")
                .setView(scroll)
                .setPositiveButton("Save", (dialog, which) -> {
                    config.cloud.baseUrl = cloudUrl.getText().toString().trim();
                    config.cloud.model = cloudModel.getText().toString().trim();
                    config.cloud.apiKey = cloudKey.getText().toString().trim();
                    config.local.baseUrl = localUrl.getText().toString().trim();
                    config.local.model = localModel.getText().toString().trim();
                    config.local.apiKey = localKey.getText().toString().trim();
                    config.callMe = callMe.getText().toString().trim();
                    AppConfig.refreshEnabled(config);
                    AppConfig.save(MainActivity.this, config);
                    rebuildBrain();
                    Toast.makeText(MainActivity.this, "Saved. Reloading Aran…", Toast.LENGTH_SHORT).show();
                    if (webView != null) webView.reload();
                })
                .setNegativeButton("Cancel", null)
                .create();
        settingsDialog.show();
    }

    // ------------------------------------------------------------------ lifecycle
    @Override
    public void onBackPressed() {
        if (settingsDialog != null && settingsDialog.isShowing()) {
            settingsDialog.dismiss();
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        destroyed = true;
        if (settingsDialog != null && settingsDialog.isShowing()) {
            try { settingsDialog.dismiss(); } catch (Exception ignored) { }
        }
        main.removeCallbacksAndMessages(null);
        if (session != null) finishSession(session, false);
        try { if (tts != null) { tts.stop(); tts.shutdown(); } } catch (Exception ignored) { }
        if (webView != null) {
            try {
                webView.removeJavascriptInterface("AranNative");
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Exception ignored) { }
            webView = null;
        }
        if (server != null) server.stop();
        try { store.close(); } catch (Exception ignored) { }
    }
}
