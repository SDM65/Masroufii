package com.masroufi.app;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ShortcutInfo;
import android.content.pm.ShortcutManager;
import android.graphics.Color;
import android.graphics.drawable.Icon;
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
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_VOICE = 1001;
    private static final int REQ_SAVE_FILE = 1002;
    private static final int REQ_PICK_FILE = 1003;
    private static final int REQ_AUDIO_PERM = 1004;
    private static final int REQ_NOTIF_PERM = 1005;

    private static final String DATA_FILE = "masroufi_data.json";
    private static final String DATA_TMP_FILE = "masroufi_data.json.tmp";

    private static final String[] VOICE_LANGS = new String[]{"ar-DZ", "ar-SA", "ar-EG", "ar"};

    private final Object fileLock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<ComponentName> voiceServices = new ArrayList<>();

    private WebView webView;
    private String pendingSaveContent;
    private ValueCallback<Uri[]> fileCallback;

    private SpeechRecognizer speechRecognizer;
    private Runnable readyWatchdog;
    private Runnable stopFallback;

    private boolean isListeningVoice = false;
    private boolean voiceReady = false;
    private boolean voiceStopping = false;
    private boolean speechDetected = false;
    private String lastPartialText = "";

    private int voiceServiceIdx = 0;
    private int voiceLangIdx = 0;
    private int voiceSessionId = 0;

    private boolean autoVoicePending = false;
    private boolean pendingNotifTest = false;
    private int pendingReminderHours = 4;

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        setupSystemBars();

        boolean fromVoiceAction = getIntent() != null
                && getIntent().getBooleanExtra(ReminderReceiver.EXTRA_AUTO_VOICE, false);
        autoVoicePending = fromVoiceAction || ReminderReceiver.isAutoVoice(this);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.parseColor("#F8FAFC"));

        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(true);
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                injectNativeSettingsCard();
                if (autoVoicePending) {
                    autoVoicePending = false;
                    mainHandler.postDelayed(() -> triggerAutoVoiceWhenUnlocked(), 650);
                }
            }
        });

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
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (intent != null && intent.getBooleanExtra(ReminderReceiver.EXTRA_AUTO_VOICE, false)) {
            mainHandler.postDelayed(this::triggerAutoVoiceWhenUnlocked, 350);
        }
    }

    @Override
    protected void onDestroy() {
        voiceSessionId++;
        clearVoiceTimers();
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

    private void triggerAutoVoiceWhenUnlocked() {
        if (webView == null || isListeningVoice) return;
        webView.evaluateJavascript(
                "(function(){var l=document.getElementById('lockScreen');return (!l||l.classList.contains('hidden'))?'ok':'locked';})()",
                value -> {
                    if ("\"ok\"".equals(value)) {
                        launchVoiceInput("ar-DZ");
                    }
                }
        );
    }

    private void injectNativeSettingsCard() {
        String js = "(function(){"
                + "if(document.getElementById('nativeReminderCard')){if(window.refreshNativePrefsUI)window.refreshNativePrefsUI();return;}"
                + "var lockBtn=document.getElementById('lockToggleBtn');if(!lockBtn)return;"
                + "var lockCard=lockBtn.closest('.bg-white');if(!lockCard||!lockCard.parentNode)return;"
                + "var card=document.createElement('div');"
                + "card.id='nativeReminderCard';"
                + "card.className='bg-white rounded-2xl border border-slate-200/80 shadow-sm p-5 space-y-4';"
                + "card.innerHTML="
                + "'<div class=\"flex items-center justify-between gap-3\">'"
                + "+'<div><h2 class=\"text-base font-extrabold text-slate-800\">تذكير تسجيل المصاريف</h2>'"
                + "+'<p class=\"text-xs text-slate-500 mt-0.5\">إشعار دوري يذكّرك بتسجيل مصاريفك مع زر مباشر للصوت (يتوقف ليلاً تلقائياً).</p></div>'"
                + "+'<button id=\"remToggleBtn\" type=\"button\" class=\"px-4 py-2 rounded-xl text-sm font-bold transition shrink-0\"></button></div>'"
                + "+'<div id=\"remOptionsBox\" class=\"space-y-3 pt-2 border-t border-slate-100\">'"
                + "+'<div><label class=\"block text-xs font-bold text-slate-600 mb-1\">تكرار التذكير</label>'"
                + "+'<select id=\"remIntervalSelect\" class=\"w-full bg-slate-50 border border-slate-200 rounded-xl px-3 py-2.5 text-sm outline-none focus:border-brand-500\">'"
                + "+'<option value=\"2\">كل ساعتين (9 ص – 10 م)</option>'"
                + "+'<option value=\"4\">كل 4 ساعات (9 ص – 10 م)</option>'"
                + "+'<option value=\"6\">كل 6 ساعات (9 ص – 10 م)</option>'"
                + "+'<option value=\"24\">مرة يومياً في المساء (9:00 م)</option></select></div>'"
                + "+'<button id=\"remTestBtn\" type=\"button\" class=\"text-xs font-bold text-brand-700 hover:underline\">تجربة التنبيه الآن</button></div>'"
                + "+'<div class=\"pt-3 border-t border-slate-100 space-y-3\">'"
                + "+'<div><h3 class=\"text-sm font-extrabold text-slate-800\">الاستدعاء الصوتي السريع</h3>'"
                + "+'<p class=\"text-xs text-slate-500 mt-0.5\">لتسجيل مصروفك فور فتح التطبيق بصوتك عبر «Hey Google، افتح مصروفي».</p></div>'"
                + "+'<label class=\"flex items-start gap-2.5 cursor-pointer\">'"
                + "+'<input id=\"autoVoiceCheckbox\" type=\"checkbox\" class=\"w-4 h-4 mt-0.5 accent-brand-700\" />'"
                + "+'<span class=\"text-sm font-bold text-slate-700\">تشغيل الميكروفون تلقائياً عند فتح التطبيق</span></label>'"
                + "+'<button id=\"pinVoiceShortcutBtn\" type=\"button\" class=\"w-full bg-slate-100 hover:bg-slate-200 text-slate-800 font-bold py-2.5 px-4 rounded-xl text-xs transition\">إضافة اختصار «مصروفي صوتي» للشاشة الرئيسية</button></div>';"
                + "lockCard.parentNode.insertBefore(card,lockCard.nextSibling);"
                + "window.refreshNativePrefsUI=function(){"
                + "if(!window.AndroidBridge||typeof window.AndroidBridge.getNativePrefs!=='function')return;"
                + "try{var p=JSON.parse(window.AndroidBridge.getNativePrefs());"
                + "var btn=document.getElementById('remToggleBtn'),box=document.getElementById('remOptionsBox'),sel=document.getElementById('remIntervalSelect'),av=document.getElementById('autoVoiceCheckbox');"
                + "if(btn){btn.textContent=p.reminderEnabled?'مفعّل':'معطّل';btn.className=p.reminderEnabled?'px-4 py-2 rounded-xl text-sm font-bold transition shrink-0 bg-brand-700 text-white':'px-4 py-2 rounded-xl text-sm font-bold transition shrink-0 bg-slate-100 text-slate-700';}"
                + "if(box)box.classList.toggle('hidden',!p.reminderEnabled);"
                + "if(sel)sel.value=String(p.reminderHours||4);"
                + "if(av)av.checked=!!p.autoVoice;}catch(e){}};"
                + "document.getElementById('remToggleBtn').onclick=function(){var p=JSON.parse(window.AndroidBridge.getNativePrefs());var sel=document.getElementById('remIntervalSelect');var hrs=sel?parseInt(sel.value,10)||4:(p.reminderHours||4);window.AndroidBridge.setReminder(!p.reminderEnabled,hrs);};"
                + "document.getElementById('remIntervalSelect').onchange=function(){var hrs=parseInt(this.value,10)||4;window.AndroidBridge.setReminder(true,hrs);};"
                + "document.getElementById('remTestBtn').onclick=function(){window.AndroidBridge.testReminder();};"
                + "document.getElementById('autoVoiceCheckbox').onchange=function(){window.AndroidBridge.setAutoVoice(this.checked);if(typeof showToast==='function')showToast(this.checked?'سيفتح الميكروفون تلقائياً عند تشغيل التطبيق':'تم إيقاف التشغيل التلقائي للميكروفون');};"
                + "document.getElementById('pinVoiceShortcutBtn').onclick=function(){window.AndroidBridge.pinVoiceShortcut();};"
                + "window.refreshNativePrefsUI();"
                + "})();";
        callJs(js);
    }

    private boolean hasNotifPermission() {
        if (Build.VERSION.SDK_INT < 33) return true;
        return checkSelfPermission("android.permission.POST_NOTIFICATIONS") == PackageManager.PERMISSION_GRANTED;
    }

    private void applyReminderChange(boolean enabled, int hours) {
        ReminderReceiver.saveSettings(this, enabled, hours);
        callJs("window.refreshNativePrefsUI&&window.refreshNativePrefsUI()");
        String msg = enabled ? "تم تفعيل تذكير المصاريف بنجاح" : "تم إيقاف تذكير المصاريف";
        callJs("typeof showToast==='function'&&showToast(" + JSONObject.quote(msg) + ")");
    }

    private void pinQuickVoiceShortcut() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ShortcutManager sm = getSystemService(ShortcutManager.class);
            if (sm != null && sm.isRequestPinShortcutSupported()) {
                Intent shortcutIntent = new Intent(this, MainActivity.class);
                shortcutIntent.setAction(Intent.ACTION_VIEW);
                shortcutIntent.putExtra(ReminderReceiver.EXTRA_AUTO_VOICE, true);
                ShortcutInfo info = new ShortcutInfo.Builder(this, "masroufi_quick_voice")
                        .setShortLabel("مصروفي صوتي")
                        .setLongLabel("تسجيل مصروف بالصوت")
                        .setIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
                        .setIntent(shortcutIntent)
                        .build();
                sm.requestPinShortcut(info, null);
                callJs("typeof showToast==='function'&&showToast('وافق على إضافة الاختصار إلى الشاشة الرئيسية')");
                return;
            }
        }
        callJs("typeof showToast==='function'&&showToast('جهازك لا يدعم إضافة الاختصار تلقائياً')");
    }

    private void setVoiceUiListening(boolean listening) {
        if (listening) {
            callJs("(function(){var b=document.getElementById('voiceBtn'),i=document.getElementById('voiceIndicator');"
                    + "if(b){b.classList.add('bg-rose-600','text-white','listening-pulse');b.classList.remove('text-slate-500');}"
                    + "if(i){i.classList.remove('hidden');}})()");
        } else {
            callJs("(function(){var b=document.getElementById('voiceBtn'),i=document.getElementById('voiceIndicator');"
                    + "if(b){b.classList.remove('bg-rose-600','text-white','listening-pulse');b.classList.add('text-slate-500');}"
                    + "if(i){i.classList.add('hidden');var s=i.querySelectorAll('span');if(s.length>1)s[1].textContent='جاري الاستماع... تحدث الآن (مثلاً: خبز 100، قهوة 120)';}})()");
        }
    }

    private void setVoiceStatusText(String text) {
        callJs("(function(){var i=document.getElementById('voiceIndicator');"
                + "if(i){var s=i.querySelectorAll('span');if(s.length>1)s[1].textContent="
                + JSONObject.quote(text) + ";}})()");
    }

    private void deliverVoiceText(String text) {
        if (text == null) return;
        String clean = text.trim();
        if (!clean.isEmpty()) {
            callJs("window.onNativeVoiceResult&&window.onNativeVoiceResult(" + JSONObject.quote(clean) + ")");
        }
    }

    private String extractFirstMatch(Bundle bundle) {
        if (bundle == null) return "";
        ArrayList<String> matches = bundle.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (matches == null) return "";
        for (String s : matches) {
            if (s != null && !s.trim().isEmpty()) {
                return s.trim();
            }
        }
        return "";
    }

    private void clearVoiceTimers() {
        if (readyWatchdog != null) {
            mainHandler.removeCallbacks(readyWatchdog);
            readyWatchdog = null;
        }
        if (stopFallback != null) {
            mainHandler.removeCallbacks(stopFallback);
            stopFallback = null;
        }
    }

    private void destroySpeechRecognizer(boolean resetUi) {
        clearVoiceTimers();
        voiceReady = false;
        voiceStopping = false;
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
            speechDetected = false;
            lastPartialText = "";
            setVoiceUiListening(false);
        }
    }

    private void buildVoiceServiceCandidates() {
        voiceServices.clear();
        List<ComponentName> googleAppServices = new ArrayList<>();
        List<ComponentName> ttsServices = new ArrayList<>();
        List<ComponentName> otherServices = new ArrayList<>();
        List<ComponentName> onDeviceOrAs = new ArrayList<>();

        try {
            List<ResolveInfo> list = getPackageManager().queryIntentServices(
                    new Intent(RecognitionService.SERVICE_INTERFACE), 0);
            if (list != null) {
                for (ResolveInfo info : list) {
                    if (info.serviceInfo == null) continue;
                    String pkg = info.serviceInfo.packageName;
                    String cls = info.serviceInfo.name;
                    ComponentName cn = new ComponentName(pkg, cls);
                    boolean isOnDevice = cls.toLowerCase(Locale.US).contains("ondevice");
                    if ("com.google.android.as".equals(pkg) || isOnDevice) {
                        onDeviceOrAs.add(cn);
                    } else if ("com.google.android.googlequicksearchbox".equals(pkg)) {
                        googleAppServices.add(cn);
                    } else if ("com.google.android.tts".equals(pkg)) {
                        ttsServices.add(cn);
                    } else {
                        otherServices.add(cn);
                    }
                }
            }
        } catch (Exception ignored) {
        }

        voiceServices.addAll(googleAppServices);
        voiceServices.addAll(ttsServices);
        voiceServices.add(null);
        voiceServices.addAll(otherServices);
        voiceServices.addAll(onDeviceOrAs);
    }

    private void launchVoiceInput(String lang) {
        runOnUiThread(() -> {
            if (isListeningVoice) {
                if (!voiceStopping && speechRecognizer != null && voiceReady) {
                    voiceStopping = true;
                    setVoiceStatusText("جاري تحويل الصوت إلى نص...");
                    try {
                        speechRecognizer.stopListening();
                    } catch (Exception ignored) {
                    }
                    final int sid = voiceSessionId;
                    stopFallback = () -> {
                        if (sid != voiceSessionId) return;
                        String captured = lastPartialText;
                        destroySpeechRecognizer(true);
                        if (!captured.isEmpty()) {
                            deliverVoiceText(captured);
                        } else {
                            callJs("window.onNativeVoiceError&&window.onNativeVoiceError("
                                    + JSONObject.quote("لم يصل صوت للميكروفون. تأكد من إذن الميكروفون لتطبيق Speech Recognition & Synthesis.") + ")");
                        }
                    };
                    mainHandler.postDelayed(stopFallback, 2000);
                    return;
                }

                String captured = lastPartialText;
                voiceSessionId++;
                destroySpeechRecognizer(true);
                if (!captured.isEmpty()) {
                    deliverVoiceText(captured);
                }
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
        lastPartialText = "";
        speechDetected = false;
        voiceStopping = false;
        isListeningVoice = true;

        setVoiceUiListening(true);
        setVoiceStatusText("جاري فتح الميكروفون...");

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
        speechDetected = false;
        lastPartialText = "";

        speechRecognizer.setRecognitionListener(new RecognitionListener() {
            @Override
            public void onReadyForSpeech(Bundle params) {
                if (sessionId != voiceSessionId) return;
                voiceReady = true;
                clearVoiceTimers();
                setVoiceStatusText("تحدث الآن بالعربية... (اضغط الميكروفون عند الانتهاء)");
            }

            @Override
            public void onBeginningOfSpeech() {
                if (sessionId != voiceSessionId) return;
                voiceReady = true;
                speechDetected = true;
                clearVoiceTimers();
                setVoiceStatusText("جاري الاستماع لصوتك...");
            }

            @Override
            public void onRmsChanged(float rmsdB) {
                if (sessionId == voiceSessionId && rmsdB > 2.5f) {
                    speechDetected = true;
                }
            }

            @Override
            public void onBufferReceived(byte[] buffer) {}

            @Override
            public void onEndOfSpeech() {
                if (sessionId == voiceSessionId) {
                    setVoiceStatusText("جاري تحويل الصوت إلى نص...");
                }
            }

            @Override
            public void onPartialResults(Bundle partialResults) {
                if (sessionId != voiceSessionId) return;
                voiceReady = true;
                clearVoiceTimers();
                String partial = extractFirstMatch(partialResults);
                if (!partial.isEmpty()) {
                    speechDetected = true;
                    lastPartialText = partial;
                    setVoiceStatusText("يسمع الآن: " + partial);
                }
            }

            @Override
            public void onError(int error) {
                if (sessionId != voiceSessionId) return;
                clearVoiceTimers();

                if (!lastPartialText.isEmpty()) {
                    String captured = lastPartialText;
                    destroySpeechRecognizer(true);
                    deliverVoiceText(captured);
                    return;
                }

                boolean wasReady = voiceReady;
                boolean heardAudio = speechDetected;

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
                    launchVoiceIntentFallback("ar-SA");
                    return;
                }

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
                    destroySpeechRecognizer(true);
                    launchVoiceIntentFallback("ar-DZ");
                    return;
                }

                destroySpeechRecognizer(true);

                String msg;
                if (error == SpeechRecognizer.ERROR_NO_MATCH
                        || error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    if (!heardAudio) {
                        msg = "الميكروفون مفتوح لكن لم يصل صوت. فعّل إذن الميكروفون لتطبيق Speech Recognition & Synthesis في إعدادات الهاتف.";
                    } else {
                        msg = "لم يتم تمييز الكلام، تحدّث بوضوح وببطء قليلاً ثم انتظر ثانية.";
                    }
                } else if (error == SpeechRecognizer.ERROR_NETWORK
                        || error == SpeechRecognizer.ERROR_NETWORK_TIMEOUT) {
                    msg = "تأكد من الاتصال بالإنترنت للتعرف على الصوت.";
                } else if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    msg = "يرجى تفعيل صلاحية الميكروفون من إعدادات التطبيق.";
                } else if (error == SpeechRecognizer.ERROR_AUDIO) {
                    msg = "تعذر الوصول إلى الميكروفون، تأكد من عدم استخدامه في تطبيق آخر.";
                } else {
                    msg = "تعذر التعرف على الصوت (رمز " + error + ").";
                }
                callJs("window.onNativeVoiceError&&window.onNativeVoiceError(" + JSONObject.quote(msg) + ")");
            }

            @Override
            public void onResults(Bundle results) {
                if (sessionId != voiceSessionId) return;
                clearVoiceTimers();
                String text = extractFirstMatch(results);
                if (text.isEmpty()) {
                    text = lastPartialText;
                }
                destroySpeechRecognizer(true);
                if (!text.isEmpty()) {
                    deliverVoiceText(text);
                } else {
                    callJs("window.onNativeVoiceError&&window.onNativeVoiceError("
                            + JSONObject.quote("لم يتم التقاط كلام مفهوم، حاول التحدث بوضوح مرة أخرى.") + ")");
                }
            }

            @Override
            public void onEvent(int eventType, Bundle params) {}
        });

        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, language);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, language);
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, false);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);

        try {
            speechRecognizer.startListening(intent);
            readyWatchdog = () -> {
                if (sessionId == voiceSessionId && !voiceReady) {
                    destroySpeechRecognizer(false);
                    voiceLangIdx = 0;
                    voiceServiceIdx++;
                    tryNextVoiceAttempt(sessionId);
                }
            };
            mainHandler.postDelayed(readyWatchdog, 3000);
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
                    + JSONObject.quote("فعّل تطبيق Google أو Speech Recognition & Synthesis من متجر Play.")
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
        } else if (requestCode == REQ_NOTIF_PERM) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            if (granted) {
                if (pendingNotifTest) {
                    pendingNotifTest = false;
                    ReminderReceiver.showNotification(this);
                } else {
                    applyReminderChange(true, pendingReminderHours);
                }
            } else {
                pendingNotifTest = false;
                callJs("window.refreshNativePrefsUI&&window.refreshNativePrefsUI()");
                callJs("typeof showToast==='function'&&showToast('يرجى السماح بصلاحية الإشعارات لتشغيل التذكير')");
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
                    deliverVoiceText(results.get(0));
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

        @JavascriptInterface
        public String getNativePrefs() {
            try {
                JSONObject o = new JSONObject();
                o.put("reminderEnabled", ReminderReceiver.isEnabled(MainActivity.this));
                o.put("reminderHours", ReminderReceiver.getIntervalHours(MainActivity.this));
                o.put("autoVoice", ReminderReceiver.isAutoVoice(MainActivity.this));
                return o.toString();
            } catch (Exception e) {
                return "{\"reminderEnabled\":false,\"reminderHours\":4,\"autoVoice\":false}";
            }
        }

        @JavascriptInterface
        public void setReminder(boolean enabled, int hours) {
            runOnUiThread(() -> {
                if (enabled && !hasNotifPermission()) {
                    pendingNotifTest = false;
                    pendingReminderHours = hours;
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF_PERM);
                    return;
                }
                applyReminderChange(enabled, hours);
            });
        }

        @JavascriptInterface
        public void testReminder() {
            runOnUiThread(() -> {
                if (!hasNotifPermission()) {
                    pendingNotifTest = true;
                    requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, REQ_NOTIF_PERM);
                    return;
                }
                ReminderReceiver.showNotification(MainActivity.this);
            });
        }

        @JavascriptInterface
        public void setAutoVoice(boolean enabled) {
            ReminderReceiver.saveAutoVoice(MainActivity.this, enabled);
        }

        @JavascriptInterface
        public void pinVoiceShortcut() {
            runOnUiThread(MainActivity.this::pinQuickVoiceShortcut);
        }
    }
}
