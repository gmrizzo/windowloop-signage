package local.kiosk.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import org.json.JSONObject;

/**
 * Erstkonfiguration per adb (Token, optional lokale Quelle). Im Manifest mit
 * android.permission.DUMP geschützt: Das hat die adb-Shell, aber keine normale App.
 *
 * adb shell am broadcast -n local.kiosk.launcher/.ProvisionReceiver --es api_token XYZ
 */
public class ProvisionReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Config cfg = new Config(context);
        String token = intent.getStringExtra(Config.API_TOKEN);
        if (token != null && token.length() >= 16) {
            cfg.setToken(token);
            KioskLog.i("API-Token gesetzt (per adb)");
        } else if (token != null) {
            KioskLog.w("API-Token abgelehnt: mindestens 16 Zeichen");
        }
        String local = intent.getStringExtra(Config.LOCAL_SOURCE);
        if (local != null) {
            try {
                cfg.apply(new JSONObject().put(Config.LOCAL_SOURCE, local));
                KioskLog.i("Lokale Quelle gesetzt: " + local);
            } catch (Exception e) {
                KioskLog.e("Lokale Quelle nicht gesetzt", e);
            }
        }
        setResultCode(token != null && token.length() < 16 ? 1 : 0);
    }
}
