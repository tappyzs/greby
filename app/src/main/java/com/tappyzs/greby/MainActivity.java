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
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Base64;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebView;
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

public class MainActivity extends Activity implements TextToSpeech.OnInitListener {
    static { System.loadLibrary("greby"); }
    static native int nLoad(String model, String eyes, int threads, int nCtx); // 0 ok, 1 no images, -1 failed
    static native void nReset();
    static native int nFeed(byte[] utf8);                                       // 0 ok, 1 context full, -1 error
    static native int nFeedImage(byte[] rgb, int w, int h, byte[] utf8);         // text holds "<__media__>"
    static native byte[] nNext();                                               // null = reply finished

    static final String[] MODEL_FILES = {"greby.gguf", "eyes.gguf"};
    static final String SYSTEM = "<|im_start|>system\n"
            + "You are Greby, a fun, witty and friendly AI who lives inside this phone. "
            + "Your name is Greby. Never say you are LFM, Liquid, Qwen, Llama or any other model. "
            + "You run fully offline, no internet. Be playful, curious and kind, use an emoji now and then. "
            + "Keep replies short (1 to 4 sentences) unless asked for more. "
            + "If a message starts with [call], you are on a voice call: answer in 1 or 2 short spoken sentences, no emojis, no lists."
            + "<|im_end|>\n";
    static final int CTX = 2048, MAX_TOKENS = 350, MAX_TOKENS_CALL = 80, IMG_SIDE = 384;
    static final int REQ_IMAGE = 1, REQ_MIC = 2;

    WebView web;
    final ExecutorService worker = Executors.newSingleThreadExecutor(); // engine is single-threaded
    volatile boolean stop;
    boolean ready, eyes;
    String pendingClose = "";  // text that closes the previous assistant turn in engine memory
    boolean fresh = true;      // engine memory empty: next prompt starts with SYSTEM (+ replayed history)
    String replay = "";        // an old chat to load into memory before the next message
    byte[] imgRgb; int imgW, imgH;

    TextToSpeech tts; boolean ttsOk;
    SpeechRecognizer rec;
    boolean inCall;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        web = new WebView(this);
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setDomStorageEnabled(true);
        web.setBackgroundColor(0xFF07070D);
        web.addJavascriptInterface(this, "Greby");
        web.loadUrl("file:///android_asset/index.html");
        setContentView(web);
        tts = new TextToSpeech(this, this);
        worker.execute(this::loadModel);
    }

    @Override protected void onDestroy() {
        if (rec != null) rec.destroy();
        if (tts != null) tts.shutdown();
        super.onDestroy();
    }

    void js(String fn, String arg) {
        String code = fn + "(" + JSONObject.quote(arg) + ")";
        runOnUiThread(() -> web.evaluateJavascript(code, null));
    }

    // ---------- model ----------

    void loadModel() {
        try {
            long total = 0, done = 0;
            long[] sizes = new long[MODEL_FILES.length];
            for (int i = 0; i < sizes.length; i++) {
                try (AssetFileDescriptor fd = getAssets().openFd(MODEL_FILES[i])) { sizes[i] = fd.getLength(); }
                total += sizes[i];
            }
            for (File old : getFilesDir().listFiles()) // drop files from older versions (e.g. the TinyDolphin brain)
                if (old.getName().endsWith(".gguf") && !java.util.Arrays.asList(MODEL_FILES).contains(old.getName())) old.delete();
            byte[] buf = new byte[1 << 20];
            int lastPct = -1;
            for (int i = 0; i < sizes.length; i++) {
                File f = new File(getFilesDir(), MODEL_FILES[i]);
                if (f.length() == sizes[i]) { done += sizes[i]; continue; }
                try (InputStream in = getAssets().open(MODEL_FILES[i]); FileOutputStream out = new FileOutputStream(f)) {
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
            int r = nLoad(new File(getFilesDir(), MODEL_FILES[0]).getPath(), new File(getFilesDir(), MODEL_FILES[1]).getPath(), threads, CTX);
            if (r < 0) { js("onError", "Could not load Greby's brain."); return; }
            eyes = r == 0;
            ready = true;
            js("onReady", eyes ? "eyes" : "");
        } catch (Exception e) {
            js("onError", "Setup failed: " + e.getMessage() + " (need about 700 MB free storage)");
        }
    }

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
                String t = m.optString("text") + (m.optBoolean("img") ? " [sent a picture]" : "");
                boolean user = "user".equals(m.optString("role"));
                turns.add(0, "<|im_start|>" + (user ? "user" : "assistant") + "\n" + t.trim() + "<|im_end|>\n");
                chars += t.length();
            }
            for (String t : turns) sb.append(t);
        } catch (Exception ignored) { }
        String r = sb.toString();
        worker.execute(() -> { nReset(); pendingClose = ""; fresh = true; replay = r; });
    }

    void reply(String text, boolean call, byte[] rgb, int w, int h) {
        String user = (call ? "[call] " : "") + (text.isEmpty() && rgb != null ? "What's in this picture?" : text);
        String head = pendingClose + (fresh ? SYSTEM + replay : "");
        String turn = "<|im_start|>user\n" + (rgb != null ? "<__media__>" : "") + user + "<|im_end|>\n<|im_start|>assistant\n";
        if (rgb != null) js("onStatus", "Looking at your picture… 👀");
        int r = feed(head + turn, rgb, w, h);
        if (r == 1) { // memory full: start fresh but keep the new message
            nReset();
            js("onStatus", "Memory full, starting fresh");
            r = feed(SYSTEM + turn, rgb, w, h);
        }
        fresh = false; replay = "";
        if (r != 0) { js("onError", rgb != null ? "Couldn't look at that picture." : "Message too long."); pendingClose = "<|im_end|>\n"; js("onDone", ""); return; }

        StringBuilder all = new StringBuilder();
        int shown = 0, spoken = 0, max = call ? MAX_TOKENS_CALL : MAX_TOKENS;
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
            if (call) spoken = speakSentences(all.substring(0, shown), spoken, last);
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
        if (!eyes) { js("onError", "Greby's eyes aren't available on this phone."); return; }
        Intent i = new Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE);
        runOnUiThread(() -> startActivityForResult(Intent.createChooser(i, "Show Greby a picture"), REQ_IMAGE));
    }

    @JavascriptInterface public void clearImage() { imgRgb = null; }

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
                // shortcut: ignores EXIF rotation, so sideways phone photos stay sideways; fine for recognising things
                float s = (float) IMG_SIDE / Math.max(big.getWidth(), big.getHeight());
                Bitmap bmp = s < 1 ? Bitmap.createScaledBitmap(big, Math.round(big.getWidth() * s), Math.round(big.getHeight() * s), true) : big;
                int w = bmp.getWidth(), h = bmp.getHeight();
                int[] px = new int[w * h];
                bmp.getPixels(px, 0, w, 0, 0, w, h);
                byte[] rgb = new byte[w * h * 3];
                for (int i = 0; i < px.length; i++) {
                    rgb[i * 3] = (byte) (px[i] >> 16); rgb[i * 3 + 1] = (byte) (px[i] >> 8); rgb[i * 3 + 2] = (byte) px[i];
                }
                ByteArrayOutputStream thumb = new ByteArrayOutputStream();
                Bitmap small = Bitmap.createScaledBitmap(bmp, Math.max(1, w / 2), Math.max(1, h / 2), true);
                small.compress(Bitmap.CompressFormat.JPEG, 70, thumb);
                imgRgb = rgb; imgW = w; imgH = h;
                js("onImage", "data:image/jpeg;base64," + Base64.encodeToString(thumb.toByteArray(), Base64.NO_WRAP));
            } catch (Exception e) {
                js("onError", "Couldn't open that picture.");
            }
        }).start();
    }

    // ---------- voice call ----------

    @Override public void onInit(int status) {
        ttsOk = status == TextToSpeech.SUCCESS;
        if (!ttsOk) return;
        tts.setPitch(1.15f);
        tts.setSpeechRate(1.05f);
        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
            @Override public void onStart(String id) { js("onSpeaking", "1"); }
            @Override public void onDone(String id) { if (id.equals("last")) js("onSpeakDone", ""); }
            @Override public void onError(String id) { if (id.equals("last")) js("onSpeakDone", ""); }
        });
    }

    @JavascriptInterface public void startCall() {
        runOnUiThread(() -> {
            if (Build.VERSION.SDK_INT >= 23 && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_MIC);
                return;
            }
            if (!SpeechRecognizer.isRecognitionAvailable(this)) { js("onVoiceError", "This phone has no speech recognition app installed."); return; }
            inCall = true;
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            js("onCallStarted", ttsOk ? "" : "no-voice");
        });
    }

    @Override public void onRequestPermissionsResult(int req, String[] p, int[] res) {
        if (req != REQ_MIC) return;
        if (res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) startCall();
        else js("onVoiceError", "Greby needs the microphone to hear you.");
    }

    @JavascriptInterface public void endCall() {
        runOnUiThread(() -> {
            inCall = false;
            stop = true;
            if (rec != null) rec.cancel();
            if (tts != null) tts.stop();
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        });
    }

    @JavascriptInterface public void listen() {
        runOnUiThread(() -> {
            if (!inCall) return;
            if (rec == null) { rec = SpeechRecognizer.createSpeechRecognizer(this); rec.setRecognitionListener(listener); }
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true);
            rec.startListening(i);
        });
    }

    long lastLevel;
    final RecognitionListener listener = new RecognitionListener() {
        @Override public void onReadyForSpeech(Bundle b) { js("onListening", ""); }
        @Override public void onRmsChanged(float db) {
            long now = System.currentTimeMillis();
            if (now - lastLevel > 90) { lastLevel = now; js("onLevel", String.valueOf(db)); }
        }
        @Override public void onPartialResults(Bundle b) {
            ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (r != null && !r.isEmpty()) js("onPartial", r.get(0));
        }
        @Override public void onResults(Bundle b) {
            ArrayList<String> r = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            js("onHeard", r != null && !r.isEmpty() ? r.get(0) : "");
        }
        @Override public void onError(int e) {
            if (e == SpeechRecognizer.ERROR_NO_MATCH || e == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) js("onHeard", "");
            else if (e == SpeechRecognizer.ERROR_NETWORK || e == SpeechRecognizer.ERROR_NETWORK_TIMEOUT || e == SpeechRecognizer.ERROR_SERVER)
                js("onVoiceError", "Speech recognition needs the offline English pack: Google app → Settings → Voice → Offline speech recognition.");
            else if (e != SpeechRecognizer.ERROR_CLIENT) js("onVoiceError", "Mic error (" + e + "). Tap the mic to try again.");
        }
        @Override public void onBeginningOfSpeech() { }
        @Override public void onBufferReceived(byte[] b) { }
        @Override public void onEndOfSpeech() { js("onThinking", ""); }
        @Override public void onEvent(int t, Bundle b) { }
    };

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

    @JavascriptInterface public void say(String text) { // read one message aloud (long-press)
        if (ttsOk) tts.speak(clean(text), TextToSpeech.QUEUE_FLUSH, null, "say");
    }

    @Override public void onBackPressed() { // close drawer / call in the page first
        web.evaluateJavascript("onBack()", v -> { if (!"true".equals(v)) moveTaskToBack(true); });
    }
}
