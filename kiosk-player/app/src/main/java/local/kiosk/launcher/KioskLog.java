package local.kiosk.launcher;

import android.util.Log;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** Logcat plus Ringpuffer der letzten Meldungen (über /status abrufbar). */
final class KioskLog {
    static final String TAG = "KioskPlayer";
    private static final int MAX = 100;
    private static final ArrayDeque<String> lines = new ArrayDeque<>();

    private KioskLog() {
    }

    static void i(String msg) {
        Log.i(TAG, msg);
        add("I", msg);
    }

    static void w(String msg) {
        Log.w(TAG, msg);
        add("W", msg);
    }

    static void e(String msg, Throwable t) {
        Log.e(TAG, msg, t);
        add("E", t == null ? msg : msg + ": " + t);
    }

    private static synchronized void add(String level, String msg) {
        String ts = new SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(new Date());
        lines.addLast(ts + " " + level + " " + msg);
        while (lines.size() > MAX) lines.removeFirst();
    }

    static synchronized List<String> recent() {
        return new ArrayList<>(lines);
    }
}
