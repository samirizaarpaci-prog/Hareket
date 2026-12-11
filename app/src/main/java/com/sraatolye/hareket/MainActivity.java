package com.sraatolye.hareket;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.provider.Settings;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import android.window.OnBackInvokedDispatcher;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Hareket uygulamasının Android kabuğu.
 * Uygulamanın kendisi app/src/main/assets/index.html sayfasıdır; bu sınıf onu tam ekran açar,
 * geri tuşunu sayfaya iletir ve sayfanın istediği telefon işlerini yapar:
 * günlük bildirim, titreşim, egzersiz sırasında ekranı açık tutma, Gündüz/Gece görünümü,
 * "Başla" deyince turu başlatmak için ses tanıma ve "Nasıl yapılır?" bağlantısını açma.
 *
 * Sayfa, https://appassets.androidplatform.net/ adresinden (telefonun içindeki dosyalardan) sunulur.
 * Böylece üyelik için Firebase'e giden istekler sıradan bir web sitesinden gidiyormuş gibi çalışır.
 */
public class MainActivity extends Activity {
    /** Bu adres internete çıkmaz: istekler aşağıda telefonun içindeki dosyalardan (assets) karşılanır. */
    private static final String KOK_ALAN = "appassets.androidplatform.net";
    private static final String SAYFA = "https://" + KOK_ALAN + "/index.html";
    private static final String BILDIRIM_IZNI = "android.permission.POST_NOTIFICATIONS";
    private static final int IZIN_KODU = 41;
    private static final String MIKROFON_IZNI = "android.permission.RECORD_AUDIO";
    private static final int MIKROFON_KODU = 42;
    /** Sayfadaki Gündüz ve Gece zemin renkleriyle aynı. */
    private static final int ZEMIN_GUNDUZ = 0xFFF3F5FA;
    private static final int ZEMIN_GECE = 0xFF070C1C;

    private FrameLayout kok;
    private WebView web;
    private boolean sayfaHazir = false;
    private String bekleyenEgzersiz = null;

    // Ses tanıma: sayfa isteyince dinler, "Başla" duyunca sayfaya haber verir.
    private final Handler el = new Handler(Looper.getMainLooper());
    private final Runnable yenidenDinle = this::dinlemeyiBaslat;
    private SpeechRecognizer tanici;
    private boolean dinlemeIstegi = false;
    private boolean oturumAcik = false;
    private int hataSayisi = 0;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        boolean gece = "gece".equals(Hatirlatici.tercihler(this).getString("tema", "gunduz"));
        int zemin = gece ? ZEMIN_GECE : ZEMIN_GUNDUZ;

        kok = new FrameLayout(this);
        kok.setBackgroundColor(zemin);
        web = new WebView(this);
        web.setBackgroundColor(zemin);
        kok.addView(web, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(kok);
        getWindow().getDecorView().setBackgroundColor(zemin);

        cubuklariAyarla(kok);
        cubukRenkleri(gece);
        sayfayiAyarla();
        if (Build.VERSION.SDK_INT >= 33) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::geri);
        }
        Hatirlatici.kanalKur(this);
        Hatirlatici.hepsiniPlanla(this);
        bekleyenEgzersiz = egzersizAl(getIntent());
        web.loadUrl(SAYFA);
    }

    /** Ekran kenardan kenara çizilir; içerik durum çubuğu, gezinme çubuğu ve klavye kadar içeride durur. */
    @SuppressWarnings("deprecation")
    private void cubuklariAyarla(View kokGorunum) {
        Window w = getWindow();
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        if (Build.VERSION.SDK_INT >= 29) {
            w.setStatusBarContrastEnforced(false);
            w.setNavigationBarContrastEnforced(false);
        }
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
        }
        kokGorunum.setOnApplyWindowInsetsListener((v, insets) -> {
            int sol, ust, sag, alt;
            if (Build.VERSION.SDK_INT >= 30) {
                Insets s = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                Insets k = insets.getInsets(WindowInsets.Type.ime());
                sol = s.left;
                ust = s.top;
                sag = s.right;
                alt = Math.max(s.bottom, k.bottom);
            } else {
                sol = insets.getSystemWindowInsetLeft();
                ust = insets.getSystemWindowInsetTop();
                sag = insets.getSystemWindowInsetRight();
                alt = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(sol, ust, sag, alt);
            return insets;
        });
    }

    /** Gündüz görünümünde sistem çubuklarındaki simgeler koyu, Gece görünümünde açık renk olur. */
    @SuppressWarnings("deprecation")
    private void cubukRenkleri(boolean gece) {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                int acik = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                c.setSystemBarsAppearance(gece ? 0 : acik, acik);
            }
        } else {
            int f = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!gece) f |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            w.getDecorView().setSystemUiVisibility(f);
        }
    }

    private void sayfayiAyarla() {
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true); // kayıtlar bu depoda (localStorage) tutulur
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setMediaPlaybackRequiresUserGesture(false); // adım değişince çalan kısa sesler için
        s.setTextZoom(Math.min(s.getTextZoom(), 125));
        s.setUserAgentString(s.getUserAgentString() + " HareketApp");
        s.setAllowFileAccess(false); // sayfa dosya adresinden değil, aşağıdaki https kökünden gelir
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        web.setVerticalScrollBarEnabled(false);
        web.addJavascriptInterface(new Kopru(), "HareketAndroid");
        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest istek) {
                Uri u = istek.getUrl();
                if (KOK_ALAN.equals(u.getHost())) return false;
                disariAc(u); // dış bağlantılar tarayıcıda ya da ilgili uygulamada (YouTube) açılır
                return true;
            }

            /** Sayfanın kendi dosyaları telefonun içinden gelir; Firebase gibi öteki adresler internete gider. */
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest istek) {
                Uri u = istek.getUrl();
                if (!KOK_ALAN.equals(u.getHost())) return null;
                return dosyaVer(u.getPath());
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                sayfaHazir = true;
                bekleyeniAc();
            }
        });
    }

    /** Geri tuşu: açık pencereyi ya da egzersiz ekranını kapatır; ana sayfadaysan uygulamayı arka plana alır. */
    private void geri() {
        if (web == null) {
            moveTaskToBack(true);
            return;
        }
        web.evaluateJavascript("(window.hareketGeri && window.hareketGeri()) ? 1 : 0", sonuc -> {
            if (!"1".equals(sonuc)) moveTaskToBack(true);
        });
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        geri(); // Android 12 ve öncesi
    }

    /** Bildirime dokununca uygulama zaten açıksa buraya gelinir. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        String id = egzersizAl(intent);
        if (id != null) {
            bekleyenEgzersiz = id;
            if (sayfaHazir) bekleyeniAc();
        }
    }

    private static String egzersizAl(Intent i) {
        return i == null ? null : i.getStringExtra("egzersiz");
    }

    /** Bildirimden gelindiyse o egzersizin ekranını açar. */
    private void bekleyeniAc() {
        if (web == null || bekleyenEgzersiz == null) return;
        String id = bekleyenEgzersiz;
        bekleyenEgzersiz = null;
        web.evaluateJavascript("window.hareketAc && window.hareketAc(" + JSONObject.quote(id) + ")", null);
    }

    @Override
    protected void onPause() {
        dinlemeIstegi = false; // arka planda mikrofon hiç dinlemez
        taniyiDurdur();
        if (web != null) {
            web.evaluateJavascript("window.hareketArkaPlan && window.hareketArkaPlan()", null);
            web.onPause();
        }
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (web != null) {
            web.onResume();
            web.evaluateJavascript("window.hareketOnPlan && window.hareketOnPlan()", null);
        }
    }

    @Override
    protected void onDestroy() {
        el.removeCallbacksAndMessages(null);
        taniciyiKapat();
        if (web != null) {
            web.removeJavascriptInterface("HareketAndroid");
            web.destroy();
            web = null;
        }
        super.onDestroy();
    }

    // ───────────── Bildirim izni ─────────────

    private boolean bildirimAcik() {
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(BILDIRIM_IZNI) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    /** İzin penceresini açar; daha önce kesin "hayır" denmişse telefonun bildirim ayarlarını açar. */
    private void izinIste() {
        if (bildirimAcik()) {
            izinSonucu();
            return;
        }
        SharedPreferences t = Hatirlatici.tercihler(this);
        boolean soruldu = t.getBoolean("izinSoruldu", false);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(BILDIRIM_IZNI) != PackageManager.PERMISSION_GRANTED
                && (!soruldu || shouldShowRequestPermissionRationale(BILDIRIM_IZNI))) {
            t.edit().putBoolean("izinSoruldu", true).apply();
            requestPermissions(new String[]{BILDIRIM_IZNI}, IZIN_KODU);
        } else {
            bildirimAyarlariniAc();
        }
    }

    @Override
    public void onRequestPermissionsResult(int kod, String[] izinler, int[] sonuclar) {
        super.onRequestPermissionsResult(kod, izinler, sonuclar);
        if (kod == IZIN_KODU) {
            izinSonucu();
        } else if (kod == MIKROFON_KODU && web != null) {
            web.evaluateJavascript("window.hareketMikrofonIzin && window.hareketMikrofonIzin(" + mikrofonVar() + ")", null);
        }
    }

    private void izinSonucu() {
        boolean verildi = bildirimAcik();
        if (verildi) Hatirlatici.hepsiniPlanla(this);
        if (web != null) web.evaluateJavascript("window.hareketIzin && window.hareketIzin(" + verildi + ")", null);
    }

    private void bildirimAyarlariniAc() {
        try {
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        } catch (Exception e) {
            uygulamaAyarlariniAc();
        }
    }

    /** "Alarmlar ve hatırlatıcılar" izni: bildirimin dakikası dakikasına gelmesi için (Android 12 ve sonrası). */
    private void kesinAlarmAyariniAc() {
        if (Build.VERSION.SDK_INT < 31) return;
        try {
            startActivity(new Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            uygulamaAyarlariniAc();
        }
    }

    private void uygulamaAyarlariniAc() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
        } catch (Exception e) {
            // ayar ekranı açılamadı
        }
    }

    // ───────────── Sesle başlatma ("Başla") ─────────────

    private boolean mikrofonVar() {
        return checkSelfPermission(MIKROFON_IZNI) == PackageManager.PERMISSION_GRANTED;
    }

    /** Mikrofon iznini sorar; daha önce kesin "hayır" denmişse uygulama ayarlarını açar. */
    private void mikrofonIzniniIste() {
        if (mikrofonVar()) {
            if (web != null) web.evaluateJavascript("window.hareketMikrofonIzin && window.hareketMikrofonIzin(true)", null);
            return;
        }
        SharedPreferences t = Hatirlatici.tercihler(this);
        if (!t.getBoolean("mikrofonSoruldu", false) || shouldShowRequestPermissionRationale(MIKROFON_IZNI)) {
            t.edit().putBoolean("mikrofonSoruldu", true).apply();
            requestPermissions(new String[]{MIKROFON_IZNI}, MIKROFON_KODU);
        } else {
            uygulamaAyarlariniAc();
        }
    }

    /** Sayfa ister: egzersiz ekranı açık ve tur sürmüyorken dinle, değilse dur. */
    private void dinlemeAyarla(boolean iste) {
        dinlemeIstegi = iste;
        el.removeCallbacks(yenidenDinle);
        if (!iste) {
            taniyiDurdur();
            jsDinleme("durdu");
            return;
        }
        if (!mikrofonVar()) {
            jsDinleme("izin-yok");
            return;
        }
        if (!oturumAcik) dinlemeyiBaslat();
    }

    private void dinlemeyiBaslat() {
        if (!dinlemeIstegi || isFinishing() || web == null) return;
        if (!mikrofonVar()) {
            jsDinleme("izin-yok");
            return;
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            jsDinleme("yok");
            return;
        }
        try {
            if (tanici == null) {
                tanici = SpeechRecognizer.createSpeechRecognizer(this);
                tanici.setRecognitionListener(new Dinleyici());
            }
            Intent i = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "tr-TR")
                    .putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    .putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                    .putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, getPackageName());
            oturumAcik = true;
            tanici.startListening(i);
        } catch (Exception e) {
            taniciyiKapat();
            yenidenDene(2000);
        }
    }

    private void taniyiDurdur() {
        el.removeCallbacks(yenidenDinle);
        oturumAcik = false;
        if (tanici != null) {
            try {
                tanici.cancel();
            } catch (Exception e) {
                // zaten durmuş
            }
        }
    }

    private void taniciyiKapat() {
        oturumAcik = false;
        if (tanici != null) {
            try {
                tanici.destroy();
            } catch (Exception e) {
                // kapanmış
            }
            tanici = null;
        }
    }

    private void yenidenDene(long gecikme) {
        el.removeCallbacks(yenidenDinle);
        if (dinlemeIstegi) el.postDelayed(yenidenDinle, gecikme);
    }

    private void jsDinleme(String d) {
        if (web != null) web.evaluateJavascript("window.hareketDinleme && window.hareketDinleme(" + JSONObject.quote(d) + ")", null);
    }

    /** Duyulanlarda "başla" (başlat, başlayalım…) ile başlayan bir kelime var mı? */
    static boolean baslaVarMi(Bundle b) {
        if (b == null) return false;
        ArrayList<String> sonuclar = b.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
        if (sonuclar == null) return false;
        Locale tr = Locale.forLanguageTag("tr-TR");
        for (String s : sonuclar) {
            if (s == null) continue;
            String k = s.toLowerCase(tr).replace('ş', 's');
            for (String kelime : k.split("[^\\p{L}]+")) {
                if (kelime.startsWith("basla")) return true;
            }
        }
        return false;
    }

    private void baslaDuyuldu() {
        dinlemeIstegi = false; // tur bitince sayfa yeniden dinlemeyi ister
        taniyiDurdur();
        if (web != null) web.evaluateJavascript("window.hareketSesliBasla && window.hareketSesliBasla()", null);
    }

    private class Dinleyici implements RecognitionListener {
        @Override
        public void onReadyForSpeech(Bundle b) {
            hataSayisi = 0;
            jsDinleme("dinliyor");
        }

        @Override
        public void onBeginningOfSpeech() {
        }

        @Override
        public void onRmsChanged(float db) {
        }

        @Override
        public void onBufferReceived(byte[] veri) {
        }

        @Override
        public void onEndOfSpeech() {
        }

        @Override
        public void onPartialResults(Bundle b) {
            if (oturumAcik && baslaVarMi(b)) baslaDuyuldu();
        }

        @Override
        public void onResults(Bundle b) {
            boolean duydu = oturumAcik && baslaVarMi(b);
            oturumAcik = false;
            if (duydu) baslaDuyuldu();
            else yenidenDene(200);
        }

        @Override
        public void onError(int hata) {
            oturumAcik = false;
            if (!dinlemeIstegi) return;
            switch (hata) {
                case SpeechRecognizer.ERROR_NO_MATCH:
                case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                    yenidenDene(200); // sessizlik: hemen yeniden dinle
                    break;
                case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                    dinlemeIstegi = false;
                    jsDinleme("izin-yok");
                    break;
                case SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED:
                case SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE:
                    hataSayisi++;
                    jsDinleme("dil-yok");
                    yenidenDene(Math.min(30000L, 5000L * hataSayisi));
                    break;
                case SpeechRecognizer.ERROR_NETWORK:
                case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                case SpeechRecognizer.ERROR_SERVER:
                    hataSayisi++;
                    jsDinleme("ag");
                    yenidenDene(Math.min(15000L, 2000L * hataSayisi));
                    break;
                case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                    taniyiDurdur();
                    yenidenDene(700);
                    break;
                default:
                    hataSayisi++;
                    if (hataSayisi >= 3) taniciyiKapat(); // hizmet bozulduysa yeniden kurulur
                    yenidenDene(Math.min(10000L, 700L * hataSayisi));
            }
        }

        @Override
        public void onEvent(int tur, Bundle b) {
        }
    }

    // ───────────── Titreşim, görünüm, sürüm ─────────────

    /** desen: "bekle,titre,bekle,titre…" milisaniye; örnek "0,45". */
    @SuppressWarnings("deprecation")
    private void titresimYap(String desen) {
        try {
            String[] parcalar = desen.split(",");
            long[] sureler = new long[parcalar.length];
            boolean titresimVar = false;
            for (int i = 0; i < parcalar.length; i++) {
                sureler[i] = Math.max(0L, Math.min(2000L, Long.parseLong(parcalar[i].trim())));
                if (i % 2 == 1 && sureler[i] > 0) titresimVar = true;
            }
            if (!titresimVar) return;
            Vibrator v;
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                v = vm == null ? null : vm.getDefaultVibrator();
            } else {
                v = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (v == null || !v.hasVibrator()) return;
            v.vibrate(VibrationEffect.createWaveform(sureler, -1));
        } catch (Exception e) {
            // titreşim yoksa geç
        }
    }

    private void temaUygula(boolean gece) {
        Hatirlatici.tercihler(this).edit().putString("tema", gece ? "gece" : "gunduz").apply();
        int zemin = gece ? ZEMIN_GECE : ZEMIN_GUNDUZ;
        if (kok != null) kok.setBackgroundColor(zemin);
        if (web != null) web.setBackgroundColor(zemin);
        getWindow().getDecorView().setBackgroundColor(zemin);
        cubukRenkleri(gece);
    }

    @SuppressWarnings("deprecation")
    private String surumAdi() {
        try {
            PackageInfo p = getPackageManager().getPackageInfo(getPackageName(), 0);
            return p.versionName == null ? "" : p.versionName;
        } catch (Exception e) {
            return "";
        }
    }

    // ───────────── Sayfanın dosyaları ve dış bağlantılar ─────────────

    /** https://appassets.androidplatform.net/yol isteğini telefonun içindeki assets/yol dosyasıyla karşılar. */
    private WebResourceResponse dosyaVer(String yol) {
        if (yol == null || yol.isEmpty() || "/".equals(yol)) yol = "/index.html";
        if (yol.contains("..")) return bulunamadi();
        try {
            InputStream in = getAssets().open(yol.substring(1));
            Map<String, String> basliklar = new HashMap<>();
            basliklar.put("Cache-Control", "no-cache");
            return new WebResourceResponse(dosyaTuru(yol), "utf-8", 200, "OK", basliklar, in);
        } catch (IOException e) {
            return bulunamadi();
        }
    }

    private static WebResourceResponse bulunamadi() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found", new HashMap<>(),
                new ByteArrayInputStream(new byte[0]));
    }

    private static String dosyaTuru(String yol) {
        String k = yol.toLowerCase(Locale.ROOT);
        if (k.endsWith(".html")) return "text/html";
        if (k.endsWith(".js")) return "text/javascript";
        if (k.endsWith(".css")) return "text/css";
        if (k.endsWith(".svg")) return "image/svg+xml";
        if (k.endsWith(".png")) return "image/png";
        if (k.endsWith(".json")) return "application/json";
        return "application/octet-stream";
    }

    /** Bağlantıyı telefonda açar (YouTube bağlantısı YouTube uygulamasında, öteki bağlantılar tarayıcıda). */
    private boolean disariAc(Uri u) {
        if (u == null) return false;
        String sema = u.getScheme();
        if (!"https".equals(sema) && !"http".equals(sema)) return false;
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u).addCategory(Intent.CATEGORY_BROWSABLE));
            return true;
        } catch (Exception e) {
            return false; // açacak uygulama yoksa
        }
    }

    /** Sayfanın çağırdığı köprü (sayfada window.HareketAndroid). Bu metotlar ayrı bir iş parçacığında çalışır. */
    private class Kopru {
        @JavascriptInterface
        public void hatirlaticilar(String json) {
            Hatirlatici.kaydetVePlanla(getApplicationContext(), json);
        }

        @JavascriptInterface
        public String bildirimIzni() {
            return bildirimAcik() ? "acik" : "kapali";
        }

        @JavascriptInterface
        public void bildirimIzniIste() {
            runOnUiThread(MainActivity.this::izinIste);
        }

        @JavascriptInterface
        public void bildirimAyarlari() {
            runOnUiThread(MainActivity.this::bildirimAyarlariniAc);
        }

        @JavascriptInterface
        public boolean kesinAlarm() {
            return Hatirlatici.kesinAlarmVar(getApplicationContext());
        }

        @JavascriptInterface
        public void kesinAlarmAyari() {
            runOnUiThread(MainActivity.this::kesinAlarmAyariniAc);
        }

        @JavascriptInterface
        public void ekranAcik(boolean acik) {
            runOnUiThread(() -> {
                if (acik) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            });
        }

        @JavascriptInterface
        public void titret(String desen) {
            titresimYap(desen);
        }

        @JavascriptInterface
        public void tema(String tema) {
            boolean gece = "gece".equals(tema);
            runOnUiThread(() -> temaUygula(gece));
        }

        @JavascriptInterface
        public String surum() {
            return surumAdi();
        }

        @JavascriptInterface
        public void dinle(boolean iste) {
            runOnUiThread(() -> dinlemeAyarla(iste));
        }

        /** "Nasıl yapılır?" gibi dış bağlantıları açar; açılamadıysa false döner. */
        @JavascriptInterface
        public boolean ac(String adres) {
            final Uri u = Uri.parse(adres == null ? "" : adres.trim());
            String sema = u.getScheme();
            if (!"https".equals(sema) && !"http".equals(sema)) return false;
            runOnUiThread(() -> disariAc(u));
            return true;
        }

        @JavascriptInterface
        public String mikrofonIzni() {
            return mikrofonVar() ? "acik" : "kapali";
        }

        @JavascriptInterface
        public void mikrofonIzniIste() {
            runOnUiThread(MainActivity.this::mikrofonIzniniIste);
        }
    }
}
