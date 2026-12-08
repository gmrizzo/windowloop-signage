package local.kiosk.launcher;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.media3.common.C;
import androidx.media3.common.MediaItem;
import androidx.media3.common.PlaybackException;
import androidx.media3.common.Player;
import androidx.media3.exoplayer.ExoPlayer;
import androidx.media3.ui.AspectRatioFrameLayout;
import androidx.media3.ui.PlayerView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.net.Inet4Address;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Kiosk Player: Standard-HOME-Activity. Spielt die lokal zwischengespeicherten Videos lückenlos
 * in Endlosschleife (ohne Ton), synchronisiert sie von der Quelle und lässt sich per HTTP steuern.
 */
public class HomeActivity extends Activity implements SyncManager.Listener {
    static final int CONTROL_PORT = 8080;
    private static final long WATCHDOG_MS = 10_000;
    private static final long STALL_MS = 30_000;
    private static final long KEY_GRACE_MS = 1500;
    private static final long MENU_TIMEOUT_MS = 60_000;
    private static final long FIRST_SYNC_DELAY_MS = 15_000;
    private static final long SYNC_RETRY_MS = 60_000;
    private static final ComponentName GOOGLE_HOME = new ComponentName(
            "com.google.android.apps.tv.launcherx",
            "com.google.android.apps.tv.launcherx.home.HomeActivity");

    private final Handler h = new Handler(Looper.getMainLooper());
    private Config cfg;
    private SyncManager sync;
    private ControlServer server;
    private ExoPlayer player;
    private PlayerView view;
    private TextView info;
    private LinearLayout menu;
    private TextView menuStatus;
    private Button firstButton;
    private long resumedAt;
    private long lastPos = -1;
    private int lastIndex = -1;
    private long lastProgressAt;
    private int errorsInRow;
    private final long startedAt = SystemClock.elapsedRealtime();

    // ------------------------------------------------------------------ Lebenszyklus

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        cfg = new Config(this);
        sync = new SyncManager(getApplicationContext(), cfg, this);
        buildUi();
        server = new ControlServer(CONTROL_PORT, cfg, this::handleRequest);
        server.start();
        // Automatischer Sync nur, wenn ein Intervall gesetzt ist (Standard 0 = nur manuell per reload/sync)
        if (cfg.syncIntervalHours() > 0) h.postDelayed(syncTick, FIRST_SYNC_DELAY_MS);
        KioskLog.i("WindowLoop gestartet, Version " + versionName());
    }

    @Override
    protected void onStart() {
        super.onStart();
        createPlayer();
        loadPlaylist(true);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumedAt = SystemClock.uptimeMillis();
        muteTv(true);
        h.removeCallbacks(watchdog);
        h.postDelayed(watchdog, WATCHDOG_MS);
    }

    @Override
    protected void onStop() {
        super.onStop();
        // Beim Standby/Verlassen freigeben, beim Zurückkommen frisch aufbauen
        h.removeCallbacks(watchdog);
        releasePlayer();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        h.removeCallbacksAndMessages(null);
        releasePlayer();
    }

    // ------------------------------------------------------------------ Oberfläche

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        // TextureView (siehe res/layout/player_view.xml): wird bei Hochkant-Betrieb korrekt mitgedreht
        view = (PlayerView) getLayoutInflater().inflate(R.layout.player_view, root, false);
        view.setResizeMode(AspectRatioFrameLayout.RESIZE_MODE_FIT);
        root.addView(view, new FrameLayout.LayoutParams(-1, -1));

        info = text(26, Color.WHITE);
        info.setVisibility(View.GONE);
        root.addView(info, new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER));

        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setGravity(Gravity.CENTER_HORIZONTAL);
        menu.setBackgroundColor(0xE0101010);
        menu.setPadding(dp(24), dp(24), dp(24), dp(24));
        TextView title = text(24, Color.WHITE);
        title.setText("Wartungsmenü");
        menu.addView(title);
        menuStatus = text(14, Color.LTGRAY);
        menuStatus.setPadding(0, dp(8), 0, dp(8));
        menu.addView(menuStatus);
        firstButton = button("Wiedergabe fortsetzen", v -> hideMenu());
        button("Jetzt synchronisieren", v -> {
            sync.syncAsync(true);
            hideMenu();
        });
        button("Android-Einstellungen", v -> start(new Intent(Settings.ACTION_SETTINGS)));
        button("Google TV Home", v -> start(new Intent(Intent.ACTION_MAIN)
                .addCategory(Intent.CATEGORY_HOME).setComponent(GOOGLE_HOME)));
        menu.setVisibility(View.GONE);
        root.addView(menu, new FrameLayout.LayoutParams(dp(420), -2, Gravity.CENTER));

        setContentView(root);
    }

    private TextView text(int sp, int color) {
        TextView t = new TextView(this);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setGravity(Gravity.CENTER);
        return t;
    }

    private Button button(String label, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setOnClickListener(l);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(6);
        menu.addView(b, lp);
        return b;
    }

    private int dp(int v) {
        return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics());
    }

    private final Runnable menuTimeout = this::hideMenu;

    private void showMenu() {
        menuStatus.setText(String.format("Steuerung: http://%s:%d\n%d Videos · Sync: %s\nVersion %s",
                ipAddress(), CONTROL_PORT, sync.localVideos().size(), sync.lastResult, versionName()));
        menu.setVisibility(View.VISIBLE);
        firstButton.requestFocus();
        h.removeCallbacks(menuTimeout);
        h.postDelayed(menuTimeout, MENU_TIMEOUT_MS);
    }

    private void hideMenu() {
        h.removeCallbacks(menuTimeout);
        menu.setVisibility(View.GONE);
    }

    /**
     * Android dreht Pfeiltasten bei gedrehtem Bildschirm mit (Tabelle keyCodeRotationMap im InputReader:
     * bei 90° wird LINKS zu RUNTER usw.), weil das Fernbedienungsprofil als "orientationAware" gilt.
     * Die Fernbedienung dreht sich aber nicht mit dem TV, also wird das hier zurückgerechnet.
     */
    private static final int[][] DPAD_ROTATION = {
            // Original,               90°,                       180°,                      270°
            {KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT},
            {KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN},
            {KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT},
            {KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP},
    };

    private KeyEvent unrotateDpad(KeyEvent e) {
        if (!cfg.dpadFix() || getDisplay() == null) return e;
        int rot = getDisplay().getRotation();
        if (rot == 0) return e;
        for (int[] row : DPAD_ROTATION) {
            if (row[rot] == e.getKeyCode()) {
                return new KeyEvent(e.getDownTime(), e.getEventTime(), e.getAction(), row[0], e.getRepeatCount(),
                        e.getMetaState(), e.getDeviceId(), e.getScanCode(), e.getFlags(), e.getSource());
            }
        }
        return e;
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent original) {
        KeyEvent e = unrotateDpad(original);
        int code = e.getKeyCode();
        boolean system = code == KeyEvent.KEYCODE_POWER || code == KeyEvent.KEYCODE_TV_POWER
                || code == KeyEvent.KEYCODE_WAKEUP || code == KeyEvent.KEYCODE_SLEEP
                || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN
                || code == KeyEvent.KEYCODE_VOLUME_MUTE || code == KeyEvent.KEYCODE_HOME;
        if (system) return super.dispatchKeyEvent(e);
        if (menu.getVisibility() == View.VISIBLE) {
            h.removeCallbacks(menuTimeout);
            h.postDelayed(menuTimeout, MENU_TIMEOUT_MS);
            if (code == KeyEvent.KEYCODE_BACK) {
                if (e.getAction() == KeyEvent.ACTION_UP) hideMenu();
                return true;
            }
            int dir = focusDirection(code);
            if (dir != 0) {
                // Fokus selbst bewegen: Androids eigene Fokus-Navigation würde sonst das
                // ursprüngliche (vom System gedrehte) Tastenereignis auswerten.
                if (e.getAction() == KeyEvent.ACTION_DOWN) {
                    View focused = getCurrentFocus();
                    if (focused == null) {
                        firstButton.requestFocus();
                    } else {
                        View next = focused.focusSearch(dir);
                        if (next != null) next.requestFocus(dir);
                    }
                }
                return true;
            }
            return super.dispatchKeyEvent(e);
        }
        if (e.getAction() == KeyEvent.ACTION_UP && SystemClock.uptimeMillis() - resumedAt > KEY_GRACE_MS) {
            showMenu();
        }
        return true; // ohne Menü keine Taste an den Player weitergeben
    }

    private static int focusDirection(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_UP:
                return View.FOCUS_UP;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                return View.FOCUS_DOWN;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                return View.FOCUS_LEFT;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return View.FOCUS_RIGHT;
            default:
                return 0;
        }
    }

    @Override
    public void onBackPressed() {
        hideMenu(); // HOME-Activity: niemals schließen
    }

    private void start(Intent i) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            hideMenu();
        } catch (Exception ex) {
            KioskLog.e("Start fehlgeschlagen: " + i, ex);
            menuStatus.setText("Start fehlgeschlagen: " + ex.getClass().getSimpleName());
        }
    }

    // ------------------------------------------------------------------ Player

    private final Player.Listener playerListener = new Player.Listener() {
        @Override
        public void onPlayerError(PlaybackException error) {
            errorsInRow++;
            KioskLog.e("Wiedergabefehler (" + errorsInRow + "x) bei "
                    + (player != null && player.getCurrentMediaItem() != null ? player.getCurrentMediaItem().mediaId : "?"), error);
            h.postDelayed(HomeActivity.this::recover, Math.min(30_000, 2_000L * errorsInRow));
        }

        @Override
        public void onRenderedFirstFrame() {
            errorsInRow = 0;
        }
    };

    private void createPlayer() {
        if (player != null) return;
        player = new ExoPlayer.Builder(this).build();
        // Kein Ton: Audiospur gar nicht erst auswählen/dekodieren
        player.setTrackSelectionParameters(player.getTrackSelectionParameters().buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, true).build());
        player.setVolume(0f);
        player.setRepeatMode(Player.REPEAT_MODE_ALL);
        player.addListener(playerListener);
        view.setPlayer(player);
    }

    private void releasePlayer() {
        if (player == null) return;
        view.setPlayer(null);
        player.release();
        player = null;
    }

    /** Baut die Playlist aus dem Zwischenspeicher. fromStart=false: nur bei Änderung neu laden. */
    private void loadPlaylist(boolean fromStart) {
        if (player == null) return;
        List<File> vids = sync.playableVideos();
        if (vids.isEmpty()) {
            player.clearMediaItems();
            info.setText(cfg.sourceConfigured()
                    ? "Keine abspielbaren Videos\n" + sync.lastResult
                    + (sync.unsupported.isEmpty() ? "" : "\nNicht abspielbar: " + sync.unsupported.keySet())
                    : "Keine Quelle konfiguriert\nSteuerung: http://" + ipAddress() + ":" + CONTROL_PORT);
            info.setVisibility(View.VISIBLE);
            return;
        }
        info.setVisibility(View.GONE);
        List<MediaItem> items = new ArrayList<>();
        for (File f : vids) {
            items.add(new MediaItem.Builder().setUri(Uri.fromFile(f)).setMediaId(f.getName()).build());
        }
        if (!fromStart && sameItems(items)) return;
        player.setMediaItems(items, true);
        player.setShuffleModeEnabled(cfg.shuffle());
        player.prepare();
        player.play();
        lastIndex = -1;
        KioskLog.i("Playlist: " + items.size() + " Videos");
    }

    private boolean sameItems(List<MediaItem> items) {
        if (player.getMediaItemCount() != items.size()) return false;
        for (int i = 0; i < items.size(); i++) {
            if (!player.getMediaItemAt(i).mediaId.equals(items.get(i).mediaId)) return false;
        }
        return true;
    }

    private void recover() {
        if (player == null || player.getMediaItemCount() == 0) return;
        int count = player.getMediaItemCount();
        if (errorsInRow > 0 && count > 1) {
            // Defekte Datei überspringen
            player.seekTo((player.getCurrentMediaItemIndex() + 1) % count, 0);
        }
        player.prepare();
        player.play();
    }

    @Override
    public void onPlaylistChanged() {
        h.post(() -> loadPlaylist(true));
    }

    /** Hält die Wiedergabe am Laufen: Fehlerzustand, Pause oder Stillstand -> neu anstoßen. */
    private final Runnable watchdog = new Runnable() {
        @Override
        public void run() {
            h.postDelayed(this, WATCHDOG_MS);
            muteTv(false);
            if (player == null) return;
            if (player.getMediaItemCount() == 0) {
                if (!sync.playableVideos().isEmpty()) loadPlaylist(true);
                return;
            }
            // Position läuft über das Videoende hinaus: Übergang hängt (z. B. Decoder-Problem)
            long dur = player.getDuration();
            if (dur > 0 && player.getCurrentPosition() > dur + 5_000) {
                MediaItem cur = player.getCurrentMediaItem();
                KioskLog.w("Watchdog: Übergang hängt nach " + (cur != null ? cur.mediaId : "?") + ", springe weiter");
                errorsInRow++;
                recover();
                return;
            }
            int state = player.getPlaybackState();
            if (state == Player.STATE_IDLE || state == Player.STATE_ENDED || !player.getPlayWhenReady()) {
                KioskLog.w("Watchdog: Zustand " + state + ", starte Wiedergabe neu");
                recover();
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long pos = player.getCurrentPosition();
            int idx = player.getCurrentMediaItemIndex();
            if (idx == lastIndex && pos == lastPos) {
                if (now - lastProgressAt > STALL_MS) {
                    MediaItem cur = player.getCurrentMediaItem();
                    KioskLog.w("Watchdog: Stillstand bei " + (cur != null ? cur.mediaId : "?"));
                    errorsInRow++;
                    recover();
                    lastProgressAt = now;
                }
            } else {
                lastIndex = idx;
                lastPos = pos;
                lastProgressAt = now;
            }
        }
    };

    // ------------------------------------------------------------------ Ton

    /**
     * TV stumm und auf Lautstärke 0 (die Einschaltmusik des Bootloaders nutzt evtl. die gespeicherte
     * Lautstärke). force: Lautstärke auch dann auf 0 setzen, wenn schon stumm (getStreamVolume meldet
     * bei stummem Stream immer 0, der echte Wert ist nicht prüfbar).
     */
    private void muteTv(boolean force) {
        AudioManager am = getSystemService(AudioManager.class);
        boolean muted = am.isStreamMute(AudioManager.STREAM_MUSIC);
        if (force || !muted) am.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0);
        if (!muted) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_MUTE, 0);
            KioskLog.i("TV stummgeschaltet");
        }
    }

    // ------------------------------------------------------------------ Synchronisation

    private final Runnable syncTick = new Runnable() {
        @Override
        public void run() {
            if (!cfg.sourceConfigured()) {
                h.postDelayed(this, SYNC_RETRY_MS * 10);
                return;
            }
            if (!networkReady() && cfg.nasConfigured()) {
                h.postDelayed(this, SYNC_RETRY_MS);
                return;
            }
            int hours = cfg.syncIntervalHours();
            if (hours <= 0) return; // inzwischen auf manuell umgestellt
            sync.syncAsync(false);
            h.postDelayed(this, TimeUnit.HOURS.toMillis(hours));
        }
    };

    private ConnectivityManager cm() {
        return getSystemService(ConnectivityManager.class);
    }

    private boolean networkReady() {
        Network n = cm().getActiveNetwork();
        if (n == null) return false;
        NetworkCapabilities caps = cm().getNetworkCapabilities(n);
        LinkProperties lp = cm().getLinkProperties(n);
        return caps != null && lp != null && !lp.getLinkAddresses().isEmpty();
    }

    private String ipAddress() {
        Network n = cm().getActiveNetwork();
        LinkProperties lp = n == null ? null : cm().getLinkProperties(n);
        if (lp != null) {
            for (LinkAddress a : lp.getLinkAddresses()) {
                if (a.getAddress() instanceof Inet4Address) return a.getAddress().getHostAddress();
            }
        }
        return "?";
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (PackageManager.NameNotFoundException e) {
            return "?";
        }
    }

    // ------------------------------------------------------------------ HTTP-Steuerung

    /** Läuft auf einem Server-Thread; Player-Zugriffe gehen über onMain(). */
    private JSONObject handleRequest(String method, String path, JSONObject body) throws Exception {
        switch (method + " " + path) {
            case "GET /status":
                return status();
            case "POST /reload":
                if (cfg.sourceConfigured()) sync.syncAsync(true);
                else onPlaylistChanged();
                return new JSONObject().put("ok", true).put("message", "Sync und Neustart der Playlist ausgelöst");
            case "POST /sync":
                sync.syncAsync(false);
                return new JSONObject().put("ok", true).put("message", "Sync ausgelöst");
            case "POST /config":
                cfg.apply(body);
                KioskLog.i("Konfiguration geändert: " + body.names());
                return new JSONObject().put("ok", true).put("config", cfg.publicJson());
            case "POST /test":
                return sync.test(body);
            case "GET /power":
                return PowerTimer.get(this);
            case "POST /power/on":
                return PowerTimer.screenOn(this);
            case "POST /power/off":
                return PowerTimer.screenOff(this);
            case "POST /power/admin-remove":
                return PowerTimer.removeAdmin(this);
            case "POST /power":
                try {
                    return PowerTimer.set(this, body);
                } catch (IllegalArgumentException ex) {
                    return ControlServer.err(ex.getMessage()).put("_status", 400);
                }
            default:
                return ControlServer.err("Unbekannt: " + method + " " + path).put("_status", 404);
        }
    }

    private JSONObject status() throws Exception {
        JSONObject o = onMain(() -> {
            JSONObject p = new JSONObject();
            if (player == null) {
                p.put("state", "kein Player (App nicht im Vordergrund)");
                return p;
            }
            String[] states = {"?", "idle", "buffering", "ready", "ended"};
            p.put("state", states[player.getPlaybackState()]);
            p.put("playing", player.isPlaying());
            p.put("count", player.getMediaItemCount());
            p.put("index", player.getCurrentMediaItemIndex());
            p.put("current", player.getCurrentMediaItem() != null ? player.getCurrentMediaItem().mediaId : "");
            p.put("position_s", player.getCurrentPosition() / 1000);
            p.put("duration_s", Math.max(0, player.getDuration()) / 1000);
            p.put("repeat_all", player.getRepeatMode() == Player.REPEAT_MODE_ALL);
            p.put("menu_visible", menu.getVisibility() == View.VISIBLE);
            return p;
        });
        JSONObject s = new JSONObject();
        s.put("state", sync.state);
        s.put("last_result", sync.lastResult);
        s.put("last_run", sync.lastRun);
        s.put("last_ok", sync.lastOk);
        s.put("progress", sync.progress);
        JSONArray vids = new JSONArray();
        for (File f : sync.localVideos()) {
            String why = sync.unsupported.get(f.getName());
            vids.put(f.getName() + " (" + (f.length() >> 20) + " MB)" + (why != null ? " – NICHT ABSPIELBAR: " + why : ""));
        }
        AudioManager am = getSystemService(AudioManager.class);
        return new JSONObject()
                .put("ok", true)
                .put("version", versionName())
                .put("uptime_s", (SystemClock.elapsedRealtime() - startedAt) / 1000)
                .put("player", o)
                .put("sync", s)
                .put("videos", vids)
                .put("free_mb", sync.cacheDir().getUsableSpace() >> 20)
                .put("tv_muted", am.isStreamMute(AudioManager.STREAM_MUSIC))
                .put("power_timer", PowerTimer.get(this))
                .put("config", cfg.publicJson())
                .put("log", new JSONArray(KioskLog.recent()));
    }

    private <T> T onMain(Callable<T> c) throws Exception {
        FutureTask<T> task = new FutureTask<>(c);
        h.post(task);
        return task.get(5, TimeUnit.SECONDS);
    }
}
