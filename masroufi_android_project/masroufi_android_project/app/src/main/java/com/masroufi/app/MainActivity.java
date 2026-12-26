package com.masroufi.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognitionService;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.View;
import android.view.Window;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {

    private static final int REQ_VOICE = 1001;
    private static final int REQ_SAVE_FILE = 1002;
    private static final int REQ_PICK_FILE = 1003;
    private static final int REQ_AUDIO_PERM = 1004;

    private static final String DATA_FILE = "masroufi_data.json";
    private static final String DATA_TMP_FILE = "masroufi_data.json.tmp";

    private static final String[] VOICE_LANGS = new String[]{"ar-DZ", "ar-EG", "ar-SA", "ar"};

    private final Object fileLock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<ComponentName> voiceServices = new ArrayList<>();

    private WebView webView;
    private String pendingSaveContent;
    private ValueCallback<Uri[]> fileCallback;

    private SpeechRecognizer speechRecognizer;
    private boolean isListeningVoice = false;
    private boolean voiceReady = false;
    private int voiceServiceIdx = 0;
    private int voiceLangIdx = 0;
    private int voiceSessionId = 0;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        setupSystemBars();

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#F8FAFC"));

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient());
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(
                    WebView view,
                    ValueCallback<Uri[]> filePathCallback,
                    FileChooserParams fileChooserParams
            ) {
                if (fileCallback != null) {
                    fileCallback.onReceiveValue(null);
                }
                fileCallback = filePathCallback;

                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                try {
                    startActivityForResult(
                            Intent.createChooser(intent, "اختر ملف النسخة الاحتياطية"),
                            REQ_PICK_FILE
                    );
                    return true;
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
            }

            @Override
            public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> request.grant(request.getResources()));
            }
        });

        webView.addJavascriptInterface(new AndroidBridge(), "AndroidBridge");
        setContentView(webView);

        webView.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onDestroy() {
        voiceSessionId++;
        mainHandler.removeCallbacksAndMessages(null);
        destroySpeechRecognizer(true);
        super.onDestroy();
    }

    @SuppressWarnings("deprecation")
    private void setupSystemBars() {
        Window window = getWindow();
        if (window == null) return;
        int bgColor = Color.parseColor("#F8FAFC");
        window.setStatusBarColor(bgColor);
        window.setNavigationBarColor(bgColor);
        View decor = window.getDecorView();
        if (decor != null) {
            int flags = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            decor.setSystemUiVisibility(flags);
        }
    }

    private void callJs(String js) {
        runOnUiThread(() -> {
            if (webView != null) {
                webView.evaluateJavascript(js, null);
            }
        });
    }

    private void setVoiceUiListening(boolean listening) {
        if (listening) {
            callJs("(function(){var b=document.getElementById('voiceBtn'),i=document.getElementById('voiceIndicator');"
                    + "if(b){b.classList.add('bg-rose-600','text-white','listening-pulse');b.classList.remove('text-slate-500');}"
                    + "if(i){i.classList.remove('hidden');}})()");
        } else {
            callJs("(function(){var b=document.getElementById('voiceBtn'),i=document.getElementById('voiceIndicator');"
                    + "if(b){b.classList.remove('bg-rose-600','text-white','listening-pulse');b.classList.add('text-slate-500');}"
                    + "if(i){i.classList.add('hidden');}})()");
        }
    }

    private void destroySpeechRecognizer(boolean resetUi) {
        voiceReady = false;
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
                speechRecognizer.destroy();
            } catch (Exception ignored) {
            }
            speechRecognizer = null;
        }
        if (resetUi) {
            isListeningVoice = false;
            setVoiceUiListening(false);
        }
    }

    private void buildVoiceServiceCandidates() {
        voiceServices.clear();
        List<ComponentName> ttsServices = new ArrayList<>();
        List<ComponentName> googleAppServices = new ArrayList<>();
        List<ComponentName> otherServices = new ArrayList<>();
        List<ComponentName> asServices = new ArrayList<>();

        try {
            List<ResolveInfo> list = getPackageManager().queryIntentServices(
                    new Intent(RecognitionService.SERVICE_INTERFACE), 0);
            if (list != null) {
                for (ResolveInfo info : list) {
                    if (info.serviceInfo == null) continue;
                    String pkg = info.serviceInfo.packageName;
                    String cls = info.serviceInfo.name;
                    ComponentName cn = new ComponentName(pkg, cls);
                    if ("com.google.android.tts".equals(pkg)) {
                        ttsServices.add(cn);
                    } else if ("com.google.android.googlequicksearchbox".equals(pkg)) {
                        googleAppServices.add(cn);
                    } else if ("com.google.android.as".equals(pkg)) {
                        asServices.add(cn);
                    } else {
                        otherServices.add(cn);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        voiceServices.addAll(ttsServices);
        voiceServices.addAll(googleAppServices);
        voiceServices.addAll(otherServices);
        voiceServices.add(null);
        voiceServices.addAll(asServices);
    }

    private void launchVoiceInput(String lang) {
        runOnUiThread(() -> {
            if (isListeningVoice) {
                voiceSessionId++;
                mainHandler.removeCallbacksAndMessages(null);
                destroySpeechRecognizer(true);
                return;
            }

            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO_PERM);
                return;
            }

            beginVoiceFlow();
        });
    }

    private void beginVoiceFlow() {
        voiceSessionId++;
        mainHandler.removeCallbacksAndMessages(null);
        destroySpeechRecognizer(false);

        buildVoiceServiceCandidates();
        voiceServiceIdx = 0;
        voiceLangIdx = 0;
        isListeningVoice = true;
        setVoiceUiListening(true);

        tryNextVoiceAttempt(voiceSessionId);
    }

    private void tryNextVoiceAttempt(final int sessionId) {
        if (sessionId != voiceSessionId) return;

        if (voiceServiceIdx >= voiceServices.size()) {
            destroySpeechRecognizer(true);
            launchVoiceIntentFallback("ar-DZ");
            return;
        }

        final ComponentName serviceComponent = voiceServices.get(voiceServiceIdx);
        final String language = VOICE_LANGS[voiceLangIdx];

        destroySpeechRecognizer(false);

        SpeechRecognizer recognizer = null;
        try {
            if (serviceComponent != null) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this, serviceComponent);
            } else if (SpeechRecognizer.isRecognitionAvailable(this)) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            }
        } catch (Exception ignored) {
            recognizer = null;
        }

        if (recognizer == null) {
            voiceLangIdx = 0;
            voiceServiceIdx++;
            mainHandler.postDelayed(() -> tryNextVoiceAttempt(sessionId), 80);
            return;
        }

        speechRecognizer = recognizer;
        voiceReady = false;

        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                if (sessionId == voiceSessionId) {
                    voiceReady = true;
                }
            }

            @Override
            public void onBeginningOfSpeech() {}

            @Override
            public void onRmsChanged(float rmsdB) {}

            @Override
            public void onBufferReceived(byte[] buffer) {}

            @Override
            public void onEndOfSpeech() {}

            @Override
            public void onError(int error) {
                if (sessionId != voiceSessionId) return;
                boolean wasReady = voiceReady;

                // Error 12: ERROR_LANGUAGE_NOT_SUPPORTED, Error 13: ERROR_LANGUAGE_UNAVAILABLE
                if (error == 12 || error == 13) {
                    destroySpeechRecognizer(false);
                    voiceLangIdx++;
                    if (voiceLangIdx >= VOICE_LANGS.length) {
                        voiceLangIdx = 0;
                        voiceServiceIdx++;
                    }
                    if (voiceServiceIdx < voiceServices.size()) {
                        mainHandler.postDelayed(() -> tryNextVoiceAttempt(sessionId), 120);
                        return;
                    }
                    destroySpeechRecognizer(true);
                    String msg = "محرّك الصوت في جهازك لا يحتوي على اللغة العربية (رمز " + error
                            + "). حدّث تطبيق Speech Recognition & Synthesis من Play وحمّل اللغة العربية داخله.";
                    callJs("window.onNativeVoiceError&&window.onNativeVoiceError(" + JSONObject.quote(msg) + ")");
                    return;
                }

                // Service init failure before speech starts -> try next service provider
                if (!wasReady && (error == SpeechRecognizer.ERROR_CLIENT
                        || error == SpeechRecognizer.ERROR_SERVER
                        || error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY
                        || error == 11)) {
                    destroySpeechRecognizer(false);
                    voiceLangIdx = 0;
                    voiceServiceIdx++;
                    if (voiceServiceIdx < voiceServices.size()) {
                        mainHandler.postDelayed(() -> tryNextVoiceAttempt(sessionId), 150);
                        return;
                    }
                }

                destroySpeechRecognizer(true);

                String msg;
                if (error == SpeechRecognizer.ERROR_NO_MATCH
                        || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    msg = "لم يتم التقاط الصوت، حاول التحدث بوضوح مرة أخرى.";
                } else if (error == SpeechRecognizer.ERROR_NETWORK
                        || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) {
                    msg = "تأكد من الاتصال بالإنترنت للتعرف على الصوت.";
                } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    msg = "يرجى تفعيل صلاحية الميكروفون من إعدادات التطبيق.";
                } else if (error == SpeechRecognizer.ERROR_AUDIO) {
                    msg = "تعذر الوصول إلى الميكروفون.";
                } else {
                    msg = "تعذر التعرف على الصوت (رمز " + error + ").";
                }
                callJs("window.onNativeVoiceError&&window.onNativeVoiceError(" + JSONObject.quote(msg) + ")");
            }

            @Override
            public void onResults(Bundle results) {
                if (sessionId != voiceSessionId) return;
                destroySpeechRecognizer(true);
                ArrayList<String> matches = (results != null)
                        ? results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        : null;
                if (matches != null && !matches.isEmpty() && matches.get(0) != null && !matches.get(0).isEmpty()) {
                    callJs("window.onNativeVoiceResult&&window.onNativeVoiceResult("
                            + JSONObject.quote(matches.get(0)) + ")");
                } else {
                    callJs("window.onNativeVoiceError&&window.onNativeVoiceError("
                            + JSONObject.quote("لم يتم التقاط الصوت.") + ")");
                }
            }

            @Override
            public void onPartialResults(Bundle partialResults) {}

            @Override
            public void onEvent(int eventType, Bundle params) {}
        });

        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language);
        intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);

        try {
            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            destroySpeechRecognizer(false);
            voiceLangIdx = 0;
            voiceServiceIdx++;
            mainHandler.postDelayed(() -> tryNextVoiceAttempt(sessionId), 120);
        }
    }

    @SuppressWarnings("deprecation")
    private void launchVoiceIntentFallback(String language) {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        intent.putExtra(RecognizerIntent.EXTRA_PROMPT, "تحدث الآن… مثلاً: خبز 100، قهوة 120");
        try {
            startActivityForResult(intent, REQ_VOICE);
        } catch (ActivityNotFoundException e) {
            callJs("window.onNativeVoiceError&&window.onNativeVoiceError("
                    + JSONObject.quote("ثبّت أو فعّل تطبيق Speech Recognition & Synthesis من متجر Play لتفعيل الصوت.")
                    + ")");
        }
    }

    private String readDataFile() {
        synchronized (fileLock) {
            File file = new File(getFilesDir(), DATA_FILE);
            if (!file.exists()) {
                return "";
            }
            try (FileInputStream fis = new FileInputStream(file);
                 ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[4096];
                int read;
                while ((read = fis.read(buffer)) != -1) {
                    bos.write(buffer, 0, read);
                }
                return new String(bos.toByteArray(), StandardCharsets.UTF_8);
            } catch (Exception e) {
                return "";
            }
        }
    }

    private void writeDataFile(String json) {
        if (json == null) return;
        synchronized (fileLock) {
            File tmp = new File(getFilesDir(), DATA_TMP_FILE);
            File target = new File(getFilesDir(), DATA_FILE);
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(json.getBytes(StandardCharsets.UTF_8));
                fos.flush();
                fos.getFD().sync();
            } catch (Exception e) {
                return;
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(json.getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                    fos.getFD().sync();
                } catch (Exception ignored) {
                }
            }
        }
    }

    private void launchSaveFile(String filename, String text, String mime) {
        runOnUiThread(() -> {
            pendingSaveContent = (text != null) ? text : "";
            Intent intent = new Intent(Intent.ACTION_CREATE_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType((mime != null && !mime.isEmpty()) ? mime : "*/*");
            intent.putExtra(Intent.EXTRA_TITLE, (filename != null && !filename.isEmpty()) ? filename : "masroufi_backup.json");
            try {
                startActivityForResult(intent, REQ_SAVE_FILE);
            } catch (Exception e) {
                pendingSaveContent = null;
                callJs("window.onNativeFileSaved&&window.onNativeFileSaved(false)");
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_AUDIO_PERM) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                beginVoiceFlow();
            } else {
                callJs("window.onNativeVoiceError&&window.onNativeVoiceError("
                        + JSONObject.quote("يرجى السماح بصلاحية الميكروفون لاستعمال الإدخال الصوتي.") + ")");
            }
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);

        if (requestCode == REQ_VOICE) {
            if (resultCode == RESULT_OK && data != null) {
                ArrayList<String> results = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS);
                if (results != null && !results.isEmpty() && results.get(0) != null && !results.get(0).isEmpty()) {
                    callJs("window.onNativeVoiceResult&&window.onNativeVoiceResult("
                            + JSONObject.quote(results.get(0)) + ")");
                    return;
                }
            }
            if (resultCode != RESULT_CANCELED) {
                callJs("window.onNativeVoiceError&&window.onNativeVoiceError("
                        + JSONObject.quote("لم يتم التقاط الصوت.") + ")");
            }
        } else if (requestCode == REQ_SAVE_FILE) {
            String content = pendingSaveContent;
            pendingSaveContent = null;
            boolean ok = false;
            if (resultCode == RESULT_OK && data != null && data.getData() != null && content != null) {
                try (OutputStream os = getContentResolver().openOutputStream(data.getData())) {
                    if (os != null) {
                        os.write(content.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        ok = true;
                    }
                } catch (Exception ignored) {
                }
            }
            callJs("window.onNativeFileSaved&&window.onNativeFileSaved(" + ok + ")");
        } else if (requestCode == REQ_PICK_FILE) {
            ValueCallback<Uri[]> cb = fileCallback;
            fileCallback = null;
            if (cb != null) {
                Uri[] uris = null;
                if (resultCode == RESULT_OK && data != null && data.getData() != null) {
                    uris = new Uri[]{data.getData()};
                }
                cb.onReceiveValue(uris);
            }
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (isListeningVoice) {
            voiceSessionId++;
            mainHandler.removeCallbacksAndMessages(null);
            destroySpeechRecognizer(true);
            return;
        }
        if (webView != null) {
            webView.evaluateJavascript("(window.handleNativeBack&&window.handleNativeBack())===true", value -> {
                if (!"true".equals(value)) {
                    finish();
                }
            });
        } else {
            super.onBackPressed();
        }
    }

    public class AndroidBridge {

        @JavascriptInterface
        public String loadData() {
            return readDataFile();
        }

        @JavascriptInterface
        public void saveData(String json) {
            writeDataFile(json);
        }

        @JavascriptInterface
        public void startVoice(String lang) {
            launchVoiceInput(lang);
        }

        @JavascriptInterface
        public void saveFile(String filename, String text, String mime) {
            launchSaveFile(filename, text, mime);
        }

        @JavascriptInterface
        public int biometricStatus() {
            return BiometricHelper.getStatus(MainActivity.this);
        }

        @JavascriptInterface
        public void authenticate() {
            runOnUiThread(() -> BiometricHelper.authenticate(MainActivity.this, ok ->
                    callJs("window.onNativeAuthResult&&window.onNativeAuthResult(" + ok + ")")
            ));
        }
    }
}
