package com.sraatolye.hareket;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Günlük egzersiz hatırlatmaları.
 * Sayfa, eklenen egzersizlerin bildirim saatlerini ve o günkü tur sayısını buraya gönderir;
 * telefon her gün o saatte bir alarm kurar. Alarm çalınca, o günün turları bitmemişse bildirim gösterilir.
 * Aynı saate kurulu egzersizler tek bildirimde toplanır.
 */
final class Hatirlatici {
    static final String EYLEM = "com.sraatolye.hareket.HATIRLAT";
    private static final String KANAL = "gunluk_hatirlatma";
    private static final String LISTE = "hatirlaticilar";
    private static final String PLANLI = "planli";

    private Hatirlatici() {
    }

    static SharedPreferences tercihler(Context c) {
        return c.getSharedPreferences("hareket", Context.MODE_PRIVATE);
    }

    /** Sayfadan gelen listeyi saklar, alarmları buna göre kurar ya da siler. */
    static synchronized void kaydetVePlanla(Context c, String json) {
        JSONArray liste;
        try {
            liste = new JSONArray(json);
        } catch (JSONException e) {
            return;
        }
        tercihler(c).edit().putString(LISTE, liste.toString()).apply();
        planla(c, liste);
    }

    /** Telefon açılınca, uygulama güncellenince ya da saat değişince saklı listeyle alarmları yeniden kurar. */
    static synchronized void hepsiniPlanla(Context c) {
        planla(c, liste(c));
    }

    private static JSONArray liste(Context c) {
        try {
            return new JSONArray(tercihler(c).getString(LISTE, "[]"));
        } catch (JSONException e) {
            return new JSONArray();
        }
    }

    private static void planla(Context c, JSONArray liste) {
        SharedPreferences t = tercihler(c);
        Set<String> eski = new HashSet<>(t.getStringSet(PLANLI, new HashSet<>()));
        Set<String> yeni = new HashSet<>();
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        String bugun = gun(0);
        Map<String, Boolean> saatBitti = new HashMap<>();
        for (int i = 0; i < liste.length(); i++) {
            JSONObject h = liste.optJSONObject(i);
            if (h == null) continue;
            String id = h.optString("id", "");
            if (id.isEmpty()) continue;
            boolean bitti = turu(h, bugun) >= hedefi(h);
            if (h.optBoolean("acik", false)) {
                String saat = h.optString("saat", "09:00");
                alarmKur(c, id, saat);
                yeni.add(id);
                Boolean onceki = saatBitti.get(saat);
                saatBitti.put(saat, (onceki == null || onceki) && bitti);
            } else {
                alarmSil(c, id);
            }
            // O günün turları bittiyse ekranda bekleyen hatırlatmayı da kaldır.
            if (nm != null && bitti) nm.cancel(bildirimNo(id));
        }
        // Aynı saatteki egzersizlerin hepsi bittiyse toplu hatırlatmayı da kaldır.
        if (nm != null) {
            for (Map.Entry<String, Boolean> e : saatBitti.entrySet()) {
                if (e.getValue()) nm.cancel(topluNo(e.getKey()));
            }
        }
        for (String id : eski) {
            if (!yeni.contains(id)) alarmSil(c, id);
        }
        t.edit().putStringSet(PLANLI, yeni).apply();
    }

    private static void alarmKur(Context c, String id, String saat) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = alarmNiyeti(c, id, PendingIntent.FLAG_UPDATE_CURRENT);
        if (pi == null) return;
        long zaman = sonrakiZaman(saat);
        try {
            if (kesinAlarmVar(c)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, zaman, pi);
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, zaman, pi);
            }
        } catch (SecurityException e) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, zaman, pi);
        }
    }

    private static void alarmSil(Context c, String id) {
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        PendingIntent pi = alarmNiyeti(c, id, PendingIntent.FLAG_NO_CREATE);
        if (pi != null) {
            if (am != null) am.cancel(pi);
            pi.cancel();
        }
    }

    /** Android 12 ve sonrasında "Alarmlar ve hatırlatıcılar" izni açıksa bildirim tam vaktinde gelir. */
    static boolean kesinAlarmVar(Context c) {
        if (Build.VERSION.SDK_INT < 31) return true;
        AlarmManager am = (AlarmManager) c.getSystemService(Context.ALARM_SERVICE);
        return am != null && am.canScheduleExactAlarms();
    }

    private static PendingIntent alarmNiyeti(Context c, String id, int bayrak) {
        Intent i = new Intent(c, HatirlaticiAlici.class)
                .setAction(EYLEM)
                .setData(Uri.parse("hareket://hatirlatici/" + Uri.encode(id)))
                .putExtra("id", id);
        return PendingIntent.getBroadcast(c, istekKodu(id), i, bayrak | PendingIntent.FLAG_IMMUTABLE);
    }

    private static int istekKodu(String id) {
        return id.hashCode() & 0x3fffffff;
    }

    private static int bildirimNo(String id) {
        return 1000 + (id.hashCode() & 0x0fffffff);
    }

    private static int topluNo(String saat) {
        return 0x30000000 | (saat.hashCode() & 0x00ffffff);
    }

    private static int hedefi(JSONObject h) {
        return Math.max(1, h.optInt("hedef", 10));
    }

    /** O günkü tur sayısı (kayıt başka bir güne aitse 0). */
    private static int turu(JSONObject h, String bugun) {
        return bugun.equals(h.optString("tarih", "")) ? h.optInt("tur", 0) : 0;
    }

    /** "SS:DD" saatinin bir sonraki geleceği an (bugün geçtiyse yarın). */
    static long sonrakiZaman(String saat) {
        int s = 9;
        int d = 0;
        try {
            String[] p = saat.split(":");
            s = Math.max(0, Math.min(23, Integer.parseInt(p[0].trim())));
            d = Math.max(0, Math.min(59, Integer.parseInt(p[1].trim())));
        } catch (Exception e) {
            // bozuksa 09:00
        }
        Calendar k = Calendar.getInstance();
        k.set(Calendar.HOUR_OF_DAY, s);
        k.set(Calendar.MINUTE, d);
        k.set(Calendar.SECOND, 0);
        k.set(Calendar.MILLISECOND, 0);
        if (k.getTimeInMillis() <= System.currentTimeMillis() + 5000L) {
            k.add(Calendar.DAY_OF_YEAR, 1);
        }
        return k.getTimeInMillis();
    }

    /** Bugünden kaydir gün sonrasının tarihi, sayfadakiyle aynı biçimde: 2026-12-07. */
    static String gun(int kaydir) {
        Calendar k = Calendar.getInstance();
        k.add(Calendar.DAY_OF_YEAR, kaydir);
        return new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(k.getTime());
    }

    /**
     * Alarm çaldı: aynı saate kurulu ve o günkü turları bitmemiş egzersizler için bildirim göster
     * (birden fazlaysa tek bildirimde), sonra yarın için yeniden kur.
     */
    static synchronized void caldi(Context c, String id) {
        if (id == null) return;
        JSONArray liste = liste(c);
        JSONObject h = null;
        for (int i = 0; i < liste.length(); i++) {
            JSONObject x = liste.optJSONObject(i);
            if (x != null && id.equals(x.optString("id", ""))) {
                h = x;
                break;
            }
        }
        if (h == null || !h.optBoolean("acik", false)) {
            alarmSil(c, id);
            return;
        }
        String saat = h.optString("saat", "09:00");
        String bugun = gun(0);
        ArrayList<JSONObject> bekleyen = new ArrayList<>();
        for (int i = 0; i < liste.length(); i++) {
            JSONObject x = liste.optJSONObject(i);
            if (x == null || !x.optBoolean("acik", false) || !saat.equals(x.optString("saat", ""))) continue;
            if (turu(x, bugun) < hedefi(x)) bekleyen.add(x);
        }
        if (bekleyen.size() == 1) {
            gosterTek(c, bekleyen.get(0), bugun);
        } else if (bekleyen.size() > 1) {
            gosterToplu(c, saat, bekleyen, bugun);
        }
        alarmKur(c, id, saat);
    }

    private static void gosterTek(Context c, JSONObject h, String bugun) {
        String id = h.optString("id", "");
        int hedef = hedefi(h);
        int tur = turu(h, bugun);
        String sonGun = h.optString("seriSonGun", "");
        boolean seriSuruyor = sonGun.equals(bugun) || sonGun.equals(gun(-1));
        int seri = seriSuruyor ? h.optInt("seri", 0) : 0;
        String metin;
        if (tur <= 0) {
            metin = hedef == 1 ? "Bugünkü egzersizini yapma vakti." : "Bugünkü " + hedef + " turu yapma vakti.";
        } else {
            metin = "Bugün " + tur + "/" + hedef + " tur yaptın, " + (hedef - tur) + " tur kaldı.";
        }
        if (seri > 0) metin += " " + seri + " günlük alevin sönmesin.";
        bildir(c, bildirimNo(id), id, h.optString("baslik", "Hareket"), metin, metin);
    }

    private static void gosterToplu(Context c, String saat, ArrayList<JSONObject> bekleyen, String bugun) {
        StringBuilder adlar = new StringBuilder();
        StringBuilder satirlar = new StringBuilder();
        for (JSONObject x : bekleyen) {
            String ad = x.optString("baslik", "");
            if (adlar.length() > 0) adlar.append(", ");
            adlar.append(ad);
            if (satirlar.length() > 0) satirlar.append('\n');
            satirlar.append("• ").append(ad).append(": ").append(turu(x, bugun)).append('/').append(hedefi(x)).append(" tur");
        }
        String metin = bekleyen.size() + " egzersiz seni bekliyor: " + adlar;
        bildir(c, topluNo(saat), "*", "Egzersiz vakti", metin, satirlar.toString());
    }

    static void kanalKur(Context c) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        NotificationChannel k = new NotificationChannel(KANAL, "Günlük hatırlatma", NotificationManager.IMPORTANCE_HIGH);
        k.setDescription("Egzersizlerin için her gün seçtiğin saatte gelen hatırlatma.");
        nm.createNotificationChannel(k);
    }

    /** Bildirimi gösterir. Aynı numarayla yeniden gösterilirse ikinci kez ses çıkarmaz. */
    private static void bildir(Context c, int no, String egzersiz, String baslik, String metin, String uzunMetin) {
        NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;
        if (Build.VERSION.SDK_INT >= 33
                && c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        kanalKur(c);
        Intent ac = new Intent(c, MainActivity.class)
                .putExtra("egzersiz", egzersiz)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        PendingIntent dokun = PendingIntent.getActivity(c, no, ac,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification n = new Notification.Builder(c, KANAL)
                .setSmallIcon(R.drawable.ic_bildirim)
                .setColor(0xFF1E3A8A)
                .setContentTitle(baslik)
                .setContentText(metin)
                .setStyle(new Notification.BigTextStyle().bigText(uzunMetin))
                .setContentIntent(dokun)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setShowWhen(true)
                .setOnlyAlertOnce(true)
                .build();
        nm.notify(no, n);
    }
}
