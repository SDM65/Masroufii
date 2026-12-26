package com.masroufi.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.speech.RecognitionListener;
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

public class MainActivity extends Activity {

    private static final int REQ_VOICE = 1001;
    private static final int REQ_SAVE_FILE = 1002;
    private static final int REQ_PICK_FILE = 1003;
    private static final int REQ_AUDIO_PERM = 1004;

    private static final String DATA_FILE = "masroufi_data.json";
    private static final String DATA_TMP_FILE = "masroufi_data.json.tmp";

    private final Object fileLock = new Object();
    private WebView webView;
    private String pendingSaveContent;
    private ValueCallback<Uri[]> fileCallback;

    private SpeechRecognizer speechRecognizer;
    private boolean isListeningVoice = false;
    private boolean voiceReady = false;
    private boolean retriedFallbackLang = false;
    private String pendingVoiceLang = "ar-DZ";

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
        destroySpeechRecognizer();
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

    private void destroySpeechRecognizer() {
        isListeningVoice = false;
        voiceReady = false;
        if (speechRecognizer != null) {
            try {
                speechRecognizer.cancel();
                speechRecognizer.destroy();
            } catch (Exception ignored) {
            }
            speechRecognizer = null;
        }
        setVoiceUiListening(false);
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

    private void launchVoiceInput(String lang) {
        runOnUiThread(() -> {
            if (isListeningVoice) {
                destroySpeechRecognizer();
                return;
            }

            pendingVoiceLang = (lang != null && !lang.isEmpty()) ? lang : "ar-DZ";
            retriedFallbackLang = false;

            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, REQ_AUDIO_PERM);
                return;
            }

            startVoiceRecognition(pendingVoiceLang);
        });
    }

    private void startVoiceRecognition(String language) {
        destroySpeechRecognizer();

        SpeechRecognizer recognizer = null;
        try {
            if (SpeechRecognizer.isRecognitionAvailable(this)) {
                recognizer = SpeechRecognizer.createSpeechRecognizer(this);
            } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    && SpeechRecognizer.isOnDeviceRecognitionAvailable(this)) {
                recognizer = SpeechRecognizer.createOnDeviceSpeechRecognizer(this);
            }
        } catch (Exception ignored) {
            recognizer = null;
        }

        if (recognizer == null) {
            launchVoiceIntentFallback(language);
            return;
        }

        speechRecognizer = recognizer;
        isListeningVoice = true;
        voiceReady = false;
        setVoiceUiListening(true);

        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                voiceReady = true;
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
                boolean wasReady = voiceReady;
                destroySpeechRecognizer();

                if ((error == 12 || error == 13) && !retriedFallbackLang) {
                    retriedFallbackLang = true;
                    startVoiceRecognition("ar-SA");
                    return;
                }

                if (!wasReady && (error == SpeechRecognizer.ERROR_CLIENT
                        || error == SpeechRecognizer.ERROR_SERVER)) {
                    launchVoiceIntentFallback(language);
                    return;
                }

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
                    msg = "تعذر التعرف على الصوت (رمز " + error + "). يمكنك استعمال ميكروفون لوحة المفاتيح.";
                }
                callJs("window.onNativeVoiceError&&window.onNativeVoiceError(" + JSONObject.quote(msg) + ")");
            }

            @Override
            public void onResults(Bundle results) {
                destroySpeechRecognizer();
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
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false);

        try {
            speechRecognizer.startListening(intent);
        } catch (Exception e) {
            destroySpeechRecognizer();
            launchVoiceIntentFallback(language);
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
                    + JSONObject.quote("لا توجد خدمة صوتية مفعّلة. فعّل تطبيق Google أو Speech Services من Play، أو استعمل ميكروفون لوحة المفاتيح.")
                    + ")");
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
                startVoiceRecognition(pendingVoiceLang);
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
            destroySpeechRecognizer();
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
