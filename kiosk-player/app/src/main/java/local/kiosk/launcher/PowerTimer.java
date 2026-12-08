package local.kiosk.launcher;

import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;

import org.json.JSONObject;

import java.util.regex.Pattern;

/**
 * Ein-/Ausschalt-Timer des TVs. Die TV-Einstellungen speichern sie in Settings.Global;
 * com.mediatek.tv.service beobachtet diese Werte und plant danach das Ausschalten (Alarm
 * mtk.intent.power.off) bzw. programmiert das Einschalten für den Standby.
 * Schreiben braucht WRITE_SECURE_SETTINGS (einmalig per adb: pm grant …).
 */
final class PowerTimer {
    private static final String ON_TIME = "tv_timer_power_on_timer_values";
    private static final String OFF_TIME = "tv_timer_power_off_timer_values";
    private static final String ON_TYPE = "tv_timer_power_on_time_type_entry_values";
    private static final String OFF_TYPE = "tv_timer_power_off_time_type_entry_values";
    private static final Pattern HHMM = Pattern.compile("([01]\\d|2[0-3]):[0-5]\\d");
    /** Werte laut TV-Einstellungen: 0 = aus, 1 = täglich ("an"), 2 = einmal. */
    private static final String[] MODES = {"off", "daily", "once"};

    private PowerTimer() {
    }

    // ------------------------------------------------------------------ manuell ein/aus

    private static android.content.ComponentName admin(Context c) {
        return new android.content.ComponentName(c, AdminReceiver.class);
    }

    private static boolean adminActive(Context c) {
        return c.getSystemService(android.app.admin.DevicePolicyManager.class).isAdminActive(admin(c));
    }

    private static boolean canTurnScreenOn(Context c) {
        android.app.AppOpsManager ops = c.getSystemService(android.app.AppOpsManager.class);
        try {
            return ops.unsafeCheckOpNoThrow("android:turn_screen_on", android.os.Process.myUid(), c.getPackageName())
                    == android.app.AppOpsManager.MODE_ALLOWED;
        } catch (IllegalArgumentException e) {
            return true; // App-Op unbekannt (älteres Android): keine Einschränkung
        }
    }

    private static boolean screenIsOn(Context c) {
        return c.getSystemService(android.os.PowerManager.class).isInteractive();
    }

    /** Bildschirm einschalten (wie Power-Taste). Funktioniert, solange der TV im vernetzten Standby ist. */
    @SuppressWarnings("deprecation")
    static JSONObject screenOn(Context c) throws Exception {
        if (screenIsOn(c)) return get(c).put("message", "TV ist bereits an");
        android.os.PowerManager pm = c.getSystemService(android.os.PowerManager.class);
        android.os.PowerManager.WakeLock wl = pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK
                | android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP | android.os.PowerManager.ON_AFTER_RELEASE, "kiosk:ein");
        wl.acquire(3000);
        for (int i = 0; i < 20 && !screenIsOn(c); i++) Thread.sleep(250);
        boolean on = screenIsOn(c);
        KioskLog.i("Manuell ein: " + (on ? "OK" : "fehlgeschlagen"));
        JSONObject r = get(c).put("message", on ? "TV eingeschaltet" : "Einschalten fehlgeschlagen");
        if (!on && !canTurnScreenOn(c)) {
            r.put("ok", false).put("error", "App-Op TURN_SCREEN_ON fehlt (einmalig: adb shell appops set "
                    + c.getPackageName() + " TURN_SCREEN_ON allow)");
        }
        return r;
    }

    /** Standby (wie Power-Taste) über DevicePolicyManager.lockNow(). */
    static JSONObject screenOff(Context c) throws Exception {
        if (!adminActive(c)) {
            return ControlServer.err("App ist kein Geräteadministrator (einmalig: adb shell dpm set-active-admin --user 0 "
                    + c.getPackageName() + "/.AdminReceiver)").put("_status", 403);
        }
        if (!screenIsOn(c)) return get(c).put("message", "TV ist bereits im Standby");
        KioskLog.i("Manuell aus");
        c.getSystemService(android.app.admin.DevicePolicyManager.class).lockNow();
        return get(c).put("message", "TV in Standby geschaltet");
    }

    /** Gibt die Geräteadministrator-Rolle ab (nötig vor einer Deinstallation). */
    static JSONObject removeAdmin(Context c) throws Exception {
        if (adminActive(c)) c.getSystemService(android.app.admin.DevicePolicyManager.class).removeActiveAdmin(admin(c));
        KioskLog.i("Geräteadministrator abgegeben");
        return new JSONObject().put("ok", true).put("message", "Geräteadministrator-Rolle abgegeben");
    }

    static JSONObject get(Context c) throws Exception {
        return new JSONObject()
                .put("ok", true)
                .put("screen_on", screenIsOn(c))
                .put("can_switch_off", adminActive(c))
                .put("can_switch_on", canTurnScreenOn(c))
                .put("on_time", value(c, ON_TIME))
                .put("on_mode", modeName(value(c, ON_TYPE)))
                .put("off_time", value(c, OFF_TIME))
                .put("off_mode", modeName(value(c, OFF_TYPE)))
                .put("can_write", c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                        == PackageManager.PERMISSION_GRANTED);
    }

    /** Body: on_time/off_time "HH:MM", on_mode/off_mode "off"|"daily"|"once" (alle optional). */
    static JSONObject set(Context c, JSONObject body) throws Exception {
        if (c.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return ControlServer.err("Keine Berechtigung WRITE_SECURE_SETTINGS (einmalig: adb shell pm grant "
                    + c.getPackageName() + " android.permission.WRITE_SECURE_SETTINGS)").put("_status", 403);
        }
        // erst alles prüfen, dann schreiben
        String onTime = time(body, "on_time");
        String offTime = time(body, "off_time");
        String onMode = mode(body, "on_mode");
        String offMode = mode(body, "off_mode");
        if (onTime != null) Settings.Global.putString(c.getContentResolver(), ON_TIME, onTime);
        if (offTime != null) Settings.Global.putString(c.getContentResolver(), OFF_TIME, offTime);
        if (onMode != null) Settings.Global.putString(c.getContentResolver(), ON_TYPE, onMode);
        if (offMode != null) Settings.Global.putString(c.getContentResolver(), OFF_TYPE, offMode);
        KioskLog.i("Timer gesetzt: " + body);
        return get(c);
    }

    private static String value(Context c, String key) {
        String v = Settings.Global.getString(c.getContentResolver(), key);
        return v == null ? "" : v;
    }

    private static String modeName(String v) {
        try {
            return MODES[Integer.parseInt(v)];
        } catch (Exception e) {
            return v.isEmpty() ? "unbekannt" : v;
        }
    }

    private static String time(JSONObject b, String key) {
        if (!b.has(key)) return null;
        String t = b.optString(key);
        if (t.length() == 4) t = "0" + t; // 9:00 -> 09:00
        if (!HHMM.matcher(t).matches()) throw new IllegalArgumentException(key + ": Uhrzeit als HH:MM erwartet, nicht '" + t + "'");
        return t;
    }

    private static String mode(JSONObject b, String key) {
        if (!b.has(key)) return null;
        String m = b.optString(key);
        for (int i = 0; i < MODES.length; i++) if (MODES[i].equals(m)) return String.valueOf(i);
        throw new IllegalArgumentException(key + ": erwartet off|daily|once, nicht '" + m + "'");
    }
}
