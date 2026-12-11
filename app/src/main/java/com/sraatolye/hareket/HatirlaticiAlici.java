package com.sraatolye.hareket;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/**
 * Hatırlatma alarmı çalınca bildirimi gösterir.
 * Telefon yeniden açılınca, uygulama güncellenince, saat ya da saat dilimi değişince
 * ve "Alarmlar ve hatırlatıcılar" izni değişince alarmları yeniden kurar.
 */
public class HatirlaticiAlici extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        String eylem = i == null ? null : i.getAction();
        if (Hatirlatici.EYLEM.equals(eylem)) {
            Hatirlatici.caldi(c, i.getStringExtra("id"));
        } else {
            Hatirlatici.hepsiniPlanla(c);
        }
    }
}
