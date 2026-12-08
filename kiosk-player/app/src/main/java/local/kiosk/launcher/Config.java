package local.kiosk.launcher;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

/** Einstellungen in SharedPreferences (app-privat). */
final class Config {
    static final String API_TOKEN = "api_token";
    static final String NAS_HOST = "nas_host";
    static final String NAS_SHARE = "nas_share";
    static final String NAS_PATH = "nas_path";
    static final String NAS_USER = "nas_user";
    static final String NAS_PASS = "nas_pass";
    static final String NAS_DOMAIN = "nas_domain";
    /** Alternative Quelle: lokaler Ordner, z. B. file:///storage/emulated/0/Movies/kiosktest/ */
    static final String LOCAL_SOURCE = "local_source";
    static final String SYNC_INTERVAL_H = "sync_interval_h";
    static final String SHUFFLE = "shuffle";
    /** Pfeiltasten-Drehung durch Android zurückrechnen (Standard an). */
    static final String DPAD_FIX = "dpad_fix";

    private final SharedPreferences p;

    Config(Context c) {
        p = c.getSharedPreferences("kiosk", Context.MODE_PRIVATE);
    }

    String get(String key) {
        return p.getString(key, "");
    }

    int syncIntervalHours() {
        try {
            return Math.max(0, Integer.parseInt(p.getString(SYNC_INTERVAL_H, "0")));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    boolean shuffle() {
        return "true".equals(p.getString(SHUFFLE, "false"));
    }

    boolean dpadFix() {
        return !"false".equals(p.getString(DPAD_FIX, "true"));
    }

    boolean nasConfigured() {
        return !get(NAS_HOST).isEmpty() && !get(NAS_SHARE).isEmpty();
    }

    boolean sourceConfigured() {
        return nasConfigured() || !get(LOCAL_SOURCE).isEmpty();
    }

    /** Übernimmt bekannte Schlüssel aus einem JSON-Objekt. */
    void apply(JSONObject o) {
        SharedPreferences.Editor e = p.edit();
        for (String k : new String[]{NAS_HOST, NAS_SHARE, NAS_PATH, NAS_USER, NAS_PASS, NAS_DOMAIN,
                LOCAL_SOURCE, SYNC_INTERVAL_H, SHUFFLE, DPAD_FIX}) {
            if (o.has(k)) e.putString(k, o.optString(k, ""));
        }
        e.commit(); // synchron: soll einen Stromausfall direkt danach überstehen
    }

    void setToken(String token) {
        p.edit().putString(API_TOKEN, token).commit();
    }

    /** Konfiguration ohne Passwort/Token (für /status). */
    JSONObject publicJson() throws Exception {
        JSONObject o = new JSONObject();
        for (String k : new String[]{NAS_HOST, NAS_SHARE, NAS_PATH, NAS_USER, NAS_DOMAIN, LOCAL_SOURCE}) {
            o.put(k, get(k));
        }
        o.put("nas_pass_set", !get(NAS_PASS).isEmpty());
        o.put(SYNC_INTERVAL_H, syncIntervalHours());
        o.put(SHUFFLE, shuffle());
        o.put(DPAD_FIX, dpadFix());
        return o;
    }
}
