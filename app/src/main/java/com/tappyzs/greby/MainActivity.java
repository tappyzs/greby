package com.tappyzs.greby;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.AssetFileDescriptor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.json.JSONArray;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;
import org.vosk.android.RecognitionListener;
import org.vosk.android.SpeechService;

public class MainActivity extends Activity implements TextToSpeech.OnInitListener {
    static { System.loadLibrary("greby"); }
    static native int nLoad(String model, String eyes, int threads, int nCtx); // eyes "" = none. 0 ok, 1 no images, -1 failed
    static native void nReset();
    static native int nFeed(byte[] utf8);                                       // 0 ok, 1 context full, -1 error
    static native int nFeedImage(byte[] rgb, int w, int h, byte[] utf8);         // text holds "<__media__>"
    static native byte[] nNext();                                               // null = reply finished

    // id, model file, image encoder file ("" = can't see). All bundled in assets; only one is loaded at a time.
    static final String[][] MODELS = {
            {"greby", "greby.gguf", "eyes.gguf"},  // LFM2.5-VL-450M: fast + sees
            {"smart", "smart.gguf", ""},           // LFM2.5-1.2B-Instruct
            {"think", "think.gguf", ""},           // Qwen3-0.6B: reasons in <think> first
    };
    static final String SYSTEM = "<|im_start|>system\n"
            + "You are Greby, a fun, witty and friendly AI who lives inside this phone. "
            + "Your name is Greby. Never say you are LFM, Liquid, Qwen, Llama or any other model. "
            + "Be playful, curious and kind, use an emoji now and then. "
            + "Keep replies short (1 to 4 sentences) unless asked for more. "
            + "When asked for code, write the complete code in one fenced code block with its language (```html, ```python, ...). "
            + "For web pages put all CSS and JavaScript inside one ```html block so it can run. "
            + "If a message starts with [call], you are on a live voice call: answer in 1 or 2 short spoken sentences, no emojis, no lists. "
            + "If it also includes a picture, that is what the user's camera sees right now."
            + "<|im_end|>\n";
    static final int CTX = 2048, MAX_TOKENS = 1000, MAX_TOKENS_THINK = 1400, MAX_TOKENS_CALL = 80, IMG_SIDE = 512;
    static final int REQ_IMAGE = 1, REQ_MIC = 2, REQ_CAM = 3;
    static final String HOST = "appassets.androidplatform.net"; // https origin so the page may use the camera

    WebView web;
    final ExecutorService worker = Executors.newSingleThreadExecutor(); // engine is single-threaded
    volatile boolean stop;
    volatile boolean ready, eyes;
    String current = "";       // loaded model id
    String pendingClose = "";  // text that closes the previous assistant turn in engine memory
    boolean fresh = true;      // engine memory empty: next prompt starts with SYSTEM (+ replayed history)
    String replay = "";        // an old chat to load into memory before the next message
    volatile byte[] imgRgb; volatile int imgW, imgH;

    TextToSpeech tts; boolean ttsOk;
    Model voskModel; SpeechService speech;
    String voiceMode = "";     // "call" = keep listening, "dictate" = one sentence into the text box
    PermissionRequest pendingCam;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);
        web.setBackgroundColor(0xFF212121);
        web.setWebViewClient(new WebViewClient() {
            @Override public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                if (!HOST.equals(r.getUrl().getHost())) return null; // e.g. the online image service
                try { return new WebResourceResponse("text/html", "UTF-8", getAssets().open(r.getUrl().getPath().substring(1))); }
                catch (Exception e) { return new WebResourceResponse("text/plain", "UTF-8", 404, "Not found", null, null); }
            }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest r) {
                if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    pendingCam = r;
                    requestPermissions(new String[]{Manifest.permission.CAMERA}, REQ_CAM);
                } else r.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            }
        });
        web.addJavascriptInterface(this, "Greby");
        web.loadUrl("https://" + HOST + "/index.html");
        setContentView(web);
        tts = new TextToSpeech(this, this);
    }

    @Override protected void onDestroy() {
        stopVoice();
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }

    void js(String fn, String arg) {
        String code = fn + "(" + JSONObject.quote(arg) + ")";
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    // ---------- models ----------

    @JavascriptInterface public void selectModel(String id) {
        stop = true;
        worker.execute(() -> loadModel(id));
    }

    void loadModel(String id) {
        String[] m = MODELS[0];
        for (String[] x : MODELS) if (x[0].equals(id)) m = x;
        if (m[0].equals(current) && ready) { js("onModel", m[0]); return; }
        ready = false;
        try {
            ArrayList<String> need = new ArrayList<>();
            need.add(m[1]);
            if (!m[2].isEmpty()) need.add(m[2]);
            // keep only this model's files unpacked: the others stay inside the app and are copied out when picked
            for (File f : getFilesDir().listFiles()) if (f.getName().endsWith(".gguf") && !need.contains(f.getName())) f.delete();
            long total = 0, done = 0;
            long[] sizes = new long[need.size()];
            for (int i = 0; i < sizes.length; i++) {
                try (AssetFileDescriptor fd = getAssets().openFd(need.get(i))) { sizes[i] = fd.getLength(); }
                total += sizes[i];
            }
            byte[] buf = new byte[1 << 20];
            int lastPct = -1;
            for (int i = 0; i < sizes.length; i++) {
                File f = new File(getFilesDir(), need.get(i));
                if (f.length() == sizes[i]) { done += sizes[i]; continue; }
                try (InputStream in = getAssets().open(need.get(i)); FileOutputStream out = new FileOutputStream(f)) {
                    for (int n; (n = in.read(buf)) > 0; ) {
                        out.write(buf, 0, n);
                        done += n;
                        int pct = (int) (done * 100 / total);
                        if (pct != lastPct) { lastPct = pct; js("onStatus", "Unpacking brain… " + pct + "%"); }
                    }
                }
            }
            js("onStatus", "Waking up…");
            int threads = Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors()));
            String eyesPath = m[2].isEmpty() ? "" : new File(getFilesDir(), m[2]).getPath();
            int r = nLoad(new File(getFilesDir(), m[1]).getPath(), eyesPath, threads, CTX);
            if (r < 0) { current = ""; js("onError", "Could not load this model (not enough memory?)."); return; }
            current = m[0];
            eyes = r == 0;
            fresh = true; pendingClose = ""; replay = "";
            ready = true;
            js("onModel", current + (eyes ? ":eyes" : ""));
        } catch (Exception e) {
            js("onError", "Setup failed: " + e.getMessage() + " (need about 1 GB free storage)");
        }
    }

    // ---------- chat ----------

    @JavascriptInterface public void send(String text, boolean call) {
        if (!ready) return;
        stop = false;
        byte[] rgb = imgRgb; int w = imgW, h = imgH;
        imgRgb = null;
        worker.execute(() -> reply(text, call, rgb, w, h));
    }

    @JavascriptInterface public void stop() { stop = true; }

    // start a new chat, or reopen a saved one: history = JSON [{role:"user"|"bot", text}]
    @JavascriptInterface public void openChat(String history) {
        stop = true;
        StringBuilder sb = new StringBuilder();
        try {
            JSONArray a = new JSONArray(history);
            // keep only the most recent messages so replaying stays quick
            ArrayList<String> turns = new ArrayList<>();
            int chars = 0;
            for (int i = a.length() - 1; i >= 0 && chars < 2500; i--) {
                JSONObject m = a.getJSONObject(i);
                String t = noThink(m.optString("text")) + (m.optBoolean("img") ? " [sent a picture]" : "");
                boolean user = "user".equals(m.optString("role"));
                turns.add(0, "<|im_start|>" + (user ? "user" : "assistant") + "\n" + t.trim() + "<|im_end|>\n");
                chars += t.length();
            }
            for (String t : turns) sb.append(t);
        } catch (Exception ignored) { }
        String r = sb.toString();
        worker.execute(() -> { if (ready) nReset(); pendingClose = ""; fresh = true; replay = r; });
    }

    void reply(String text, boolean call, byte[] rgb, int w, int h) {
        boolean thinker = current.equals("think");
        if (rgb != null && !eyes) rgb = null; // text-only model: ignore the picture
        String user = (call ? "[call] " : "") + (text.isEmpty() && rgb != null ? "Describe this picture in detail. If it has any text, read it." : text)
                + (thinker && call ? " /no_think" : ""); // no long reasoning while talking
        String head = pendingClose + (fresh ? SYSTEM + replay : "");
        String turn = "<|im_start|>user\n" + (rgb != null ? "<__media__>" : "") + user + "<|im_end|>\n<|im_start|>assistant\n";
        if (rgb != null) js("onStatus", "Looking… 👀");
        int r = feed(head + turn, rgb, w, h);
        if (r == 1) { // memory full: start fresh but keep the new message
            nReset();
            js("onStatus", "Memory full, starting fresh");
            r = feed(SYSTEM + turn, rgb, w, h);
        }
        fresh = false; replay = "";
        if (r != 0) { js("onError", rgb != null ? "Couldn't look at that picture." : "Message too long."); pendingClose = "<|im_end|>\n"; js("onDone", ""); return; }

        StringBuilder all = new StringBuilder();
        int shown = 0, spoken = 0, max = call ? (thinker ? 200 : MAX_TOKENS_CALL) : (thinker ? MAX_TOKENS_THINK : MAX_TOKENS);
        pendingClose = "<|im_end|>\n";
        for (int i = 0; ; i++) {
            byte[] chunk = i < max && !stop ? nNext() : null;
            int end = -1;
            if (chunk != null) {
                all.append(new String(chunk, StandardCharsets.UTF_8));
                end = all.indexOf("<|im_end|>");
                if (end < 0) end = all.indexOf("<|im_start|>");
                if (end >= 0) pendingClose = all.indexOf("<|im_end|>") >= 0 ? "\n" : ""; // model closed its own turn
            }
            boolean last = chunk == null || end >= 0;
            int upto = last ? (end >= 0 ? end : all.length()) : holdBack(all);
            if (upto > shown) { js("onToken", all.substring(shown, upto)); shown = upto; }
            if (call) spoken = speakSentences(noThink(all.substring(0, shown)), spoken, last);
            if (last) break;
        }
        js("onDone", "");
    }

    int feed(String text, byte[] rgb, int w, int h) {
        return rgb != null ? nFeedImage(rgb, w, h, utf8(text)) : nFeed(utf8(text));
    }

    // don't show a half-written "<|im_..." marker
    static int holdBack(StringBuilder s) {
        int lt = s.lastIndexOf("<");
        return lt >= 0 && s.length() - lt < 12 ? lt : s.length();
    }

    // the answer without the <think>…</think> reasoning ("" while still thinking)
    static String noThink(String s) {
        int a = s.indexOf("<think>");
        if (a < 0) return s;
        int b = s.indexOf("</think>");
        return b < 0 ? "" : s.substring(b + 8).replaceFirst("^\\s+", "");
    }

    static byte[] utf8(String s) { return s.getBytes(StandardCharsets.UTF_8); }

    // ---------- chat history (saved as a JSON file inside the app) ----------

    File chatsFile() { return new File(getFilesDir(), "chats.json"); }

    @JavascriptInterface public String loadChats() {
        try (InputStream in = new java.io.FileInputStream(chatsFile())) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            return out.toString("UTF-8");
        } catch (Exception e) { return "[]"; }
    }

    @JavascriptInterface public synchronized void saveChats(String json) {
        try {
            File tmp = new File(getFilesDir(), "chats.tmp"); // write then rename so a crash can't wipe history
            try (FileOutputStream out = new FileOutputStream(tmp)) { out.write(utf8(json)); }
            tmp.renameTo(chatsFile());
        } catch (Exception ignored) { }
    }

    // ---------- images ----------

    @JavascriptInterface public void pickImage() {
        Intent i = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
        runOnUiThread(() -> startActivityForResult(Intent.createChooser(i, "Show Greby a picture"), REQ_IMAGE));
    }

    @JavascriptInterface public void clearImage() { imgRgb = null; }

    // a frame from the in-app camera, as base64 JPEG; ready for the next send()
    @JavascriptInterface public boolean attachPhoto(String b64) {
        try {
            byte[] jpg = Base64.decode(b64.substring(b64.indexOf(',') + 1), Base64.DEFAULT);
            Bitmap bmp = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
            if (bmp == null) return false;
            useBitmap(bmp, false);
            return true;
        } catch (Exception e) { return false; }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        if (req != REQ_IMAGE || res != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        new Thread(() -> {
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                try (InputStream in = getContentResolver().openInputStream(uri)) { BitmapFactory.decodeStream(in, null, o); }
                o.inSampleSize = 1;
                while (Math.max(o.outWidth, o.outHeight) / (o.inSampleSize * 2) >= IMG_SIDE) o.inSampleSize *= 2;
                o.inJustDecodeBounds = false;
                Bitmap big;
                try (InputStream in = getContentResolver().openInputStream(uri)) { big = BitmapFactory.decodeStream(in, null, o); }
                if (big == null) throw new Exception("unreadable");
                useBitmap(big, true);
            } catch (Exception e) {
                js("onError", "Couldn't open that picture.");
            }
        }).start();
    }

    // shrink to IMG_SIDE and keep as raw RGB for the engine
    void useBitmap(Bitmap big, boolean sendThumb) {
        // shortcut: ignores EXIF rotation, so sideways gallery photos stay sideways; fine for recognising things
        float s = (float) IMG_SIDE / Math.max(big.getWidth(), big.getHeight());
        Bitmap bmp = s < 1 ? Bitmap.createScaledBitmap(big, Math.round(big.getWidth() * s), Math.round(big.getHeight() * s), true) : big;
        int w = bmp.getWidth(), h = bmp.getHeight();
        int[] px = new int[w * h];
        bmp.getPixels(px, 0, w, 0, 0, w, h);
        byte[] rgb = new byte[w * h * 3];
        for (int i = 0; i < px.length; i++) {
            rgb[i * 3] = (byte) (px[i] >> 16); rgb[i * 3 + 1] = (byte) (px[i] >> 8); rgb[i * 3 + 2] = (byte) px[i];
        }
        imgW = w; imgH = h; imgRgb = rgb;
        if (!sendThumb) return;
        ByteArrayOutputStream thumb = new ByteArrayOutputStream();
        Bitmap.createScaledBitmap(bmp, Math.max(1, w / 2), Math.max(1, h / 2), true).compress(Bitmap.CompressFormat.JPEG, 70, thumb);
        js("onImage", "data:image/jpeg;base64," + Base64.encodeToString(thumb.toByteArray(), Base64.NO_WRAP));
    }

    // ---------- voice: Vosk listens (offline), Android TextToSpeech talks ----------

    boolean triedGoogleTts;

    @Override public void onInit(int status) {
        ttsOk = status == TextToSpeech.SUCCESS;
        if (!ttsOk && !triedGoogleTts) { // the phone's default voice engine failed: try Google's directly
            triedGoogleTts = true;
            tts = new TextToSpeech(this, this, "com.google.android.tts");
            return;
        }
        if (!ttsOk) return;
        int lang = tts.setLanguage(java.util.Locale.US);
        if (lang == TextToSpeech.LANG_MISSING_DATA || lang == TextToSpeech.LANG_NOT_SUPPORTED) lang = tts.setLanguage(java.util.Locale.getDefault());
        ttsOk = lang != TextToSpeech.LANG_MISSING_DATA && lang != TextToSpeech.LANG_NOT_SUPPORTED;
        if (!ttsOk) return;
        tts.setPitch(1.15f);
        tts.setSpeechRate(1.05f);
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { js("onSpeaking", "1"); }
            @Override public void onDone(String id) { if (id.equals("last")) js("onSpeakDone", ""); }
            @Override public void onError(String id) { if (id.equals("last")) js("onSpeakDone", ""); }
        });
    }

    @JavascriptInterface public void startVoice(String mode) {
        runOnUiThread(() -> {
            voiceMode = mode;
            if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                return;
            }
            if (mode.equals("call")) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            new Thread(this::beginListening).start();
        });
    }

    synchronized void beginListening() {
        try {
            if (voskModel == null) {
                js("onVoiceStatus", "Warming up ears…");
                File dir = new File(getFilesDir(), "vosk");
                if (!new File(dir, "ok").exists()) { copyAssetDir("vosk", dir); new File(dir, "ok").createNewFile(); }
                voskModel = new Model(dir.getPath());
            }
            if (speech != null) speech.shutdown();
            speech = new SpeechService(new Recognizer(voskModel, 16000f), 16000f);
            speech.startListening(listener);
            js("onListening", voiceMode);
            js("onVoiceStarted", voiceMode + (ttsOk ? "" : ":no-voice"));
        } catch (Exception e) {
            js("onVoiceError", "Mic couldn't start: " + e.getMessage());
        }
    }

    void copyAssetDir(String asset, File to) throws Exception {
        String[] kids = getAssets().list(asset);
        if (kids == null || kids.length == 0) { // a file
            try (InputStream in = getAssets().open(asset); FileOutputStream out = new FileOutputStream(to)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
            }
            return;
        }
        to.mkdirs();
        for (String k : kids) copyAssetDir(asset + "/" + k, new File(to, k));
    }

    @JavascriptInterface public void pauseVoice(boolean pause) { // don't listen while Greby thinks/talks (it would hear itself)
        SpeechService s = speech;
        if (s != null) s.setPause(pause);
    }

    @JavascriptInterface public void stopVoice() {
        voiceMode = "";
        if (speech != null) { speech.shutdown(); speech = null; }
        if (tts != null) tts.stop();
        runOnUiThread(() -> getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON));
    }

    final RecognitionListener listener = new RecognitionListener() {
        @Override public void onPartialResult(String json) { String t = field(json, "partial"); if (!t.isEmpty()) js("onPartial", t); }
        @Override public void onResult(String json) { heard(field(json, "text")); }
        @Override public void onFinalResult(String json) { heard(field(json, "text")); }
        @Override public void onError(Exception e) { js("onVoiceError", "Mic error: " + e.getMessage()); }
        @Override public void onTimeout() { }
    };

    void heard(String t) {
        if (t.isEmpty()) return;
        if (voiceMode.equals("dictate")) { js("onDictated", t); stopVoice(); }
        else js("onHeard", t);
    }

    static String field(String json, String key) {
        try { return new JSONObject(json).optString(key, "").trim(); } catch (Exception e) { return ""; }
    }

    @Override public void onRequestPermissionsResult(int req, String[] p, int[] res) {
        boolean ok = res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED;
        if (req == REQ_MIC) {
            if (ok) startVoice(voiceMode);
            else js("onVoiceError", "Greby needs the microphone to hear you.");
        } else if (req == REQ_CAM && pendingCam != null) {
            if (ok) pendingCam.grant(new String[]{PermissionRequest.RESOURCE_VIDEO_CAPTURE});
            else pendingCam.deny();
            pendingCam = null;
        }
    }

    // speak each finished sentence as soon as it is written; returns how much of text is spoken
    int speakSentences(String text, int spoken, boolean last) {
        if (!ttsOk) { if (last) js("onSpeakDone", ""); return text.length(); }
        int cut = spoken;
        for (int i = spoken; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '.' || c == '!' || c == '?' || c == '\n') cut = i + 1;
        }
        if (last) cut = text.length();
        if (cut > spoken) {
            String s = clean(text.substring(spoken, cut));
            if (!s.isEmpty()) tts.speak(s, TextToSpeech.QUEUE_ADD, null, "s" + cut);
        }
        if (last) tts.playSilentUtterance(1, TextToSpeech.QUEUE_ADD, "last");
        return cut;
    }

    // strip emojis and markdown so the voice doesn't read symbols out loud
    static String clean(String s) {
        return s.replaceAll("[\\uD800-\\uDFFF\\u2600-\\u27BF\\uFE0F*_`#>~]", "").trim();
    }

    @JavascriptInterface public void say(String text) { // read one message aloud
        if (!ttsOk) {
            js("onVoiceError", "This phone has no working voice. Install \"Speech Services by Google\" (Play Store / AppGallery), then try again.");
            runOnUiThread(() -> { try { startActivity(new Intent("com.android.settings.TTS_SETTINGS")); } catch (Exception ignored) { } });
            return;
        }
        String s = clean(noThink(text).replaceAll("(?s)```.*?(```|$)", " code block ")); // don't spell out code
        // speak() rejects text over the engine limit, so split long answers into queued chunks
        int max = TextToSpeech.getMaxSpeechInputLength() - 1;
        tts.stop();
        for (int i = 0; i < s.length(); i += max)
            tts.speak(s.substring(i, Math.min(s.length(), i + max)), TextToSpeech.QUEUE_ADD, null, "say" + i);
    }

    @JavascriptInterface public void copy(String text) {
        ((android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE))
                .setPrimaryClip(android.content.ClipData.newPlainText("Greby", text));
    }

    @Override public void onBackPressed() { // close menus / live mode in the page first
        web.evaluateJavascript("onBack()", v -> { if (!"true".equals(v)) moveTaskToBack(true); });
    }
}
