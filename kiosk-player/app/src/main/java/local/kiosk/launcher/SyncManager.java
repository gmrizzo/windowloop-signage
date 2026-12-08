package local.kiosk.launcher;

import android.content.Context;
import android.net.Uri;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.security.bc.BCSecurityProvider;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Spiegelt die Videos der Quelle (SMB oder lokaler Ordner) in den App-Speicher. */
final class SyncManager {
    interface Listener {
        /** Neue/entfernte Videos oder ausdrücklicher Reload: Playlist neu aufbauen. */
        void onPlaylistChanged();
    }

    private static final Set<String> EXT = new HashSet<>(Arrays.asList(
            "mp4", "m4v", "mov", "mkv", "webm", "ts", "3gp"));
    private static final long RESERVE_BYTES = 300L * 1024 * 1024;
    private static final String MANIFEST = "manifest.json";

    private final Context ctx;
    private final Config cfg;
    private final Listener listener;
    private final ExecutorService exec = Executors.newSingleThreadExecutor();

    volatile String state = "idle";
    volatile String lastResult = "noch nicht synchronisiert";
    volatile long lastRun;
    volatile long lastOk;
    volatile String progress = "";

    SyncManager(Context ctx, Config cfg, Listener listener) {
        this.ctx = ctx;
        this.cfg = cfg;
        this.listener = listener;
    }

    // ---------------------------------------------------------------- lokaler Bestand

    File cacheDir() {
        File d = ctx.getExternalFilesDir("videos");
        if (d == null) d = new File(ctx.getFilesDir(), "videos");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    /** Lokale Videos in natürlicher Sortierung (01, 02, 10 …). */
    List<File> localVideos() {
        File[] files = cacheDir().listFiles();
        List<File> out = new ArrayList<>();
        if (files != null) {
            for (File f : files) {
                if (f.isFile() && isVideo(f.getName())) out.add(f);
            }
        }
        out.sort((a, b) -> NATURAL.compare(a.getName(), b.getName()));
        return out;
    }

    /** Ergebnis der Abspielbarkeits-Prüfung je Datei (Name+Größe), damit nicht ständig neu geprüft wird. */
    private final Map<String, String> probeCache = new HashMap<>();
    /** Dateiname -> Grund, warum die Datei übersprungen wird (für /status). */
    final Map<String, String> unsupported = new java.util.concurrent.ConcurrentHashMap<>();

    /** Nur die Videos, die der TV dekodieren kann (z. B. kein 4K, kein Dolby Vision auf diesem Chip). */
    List<File> playableVideos() {
        List<File> out = new ArrayList<>();
        unsupported.clear();
        for (File f : localVideos()) {
            String reason = probe(f);
            if (reason == null) out.add(f);
            else unsupported.put(f.getName(), reason);
        }
        return out;
    }

    /** @return null, wenn abspielbar, sonst der Grund. */
    private synchronized String probe(File f) {
        String key = f.getName() + ":" + f.length();
        if (probeCache.containsKey(key)) {
            String r = probeCache.get(key);
            return r.isEmpty() ? null : r;
        }
        String reason = probeUncached(f);
        probeCache.put(key, reason == null ? "" : reason);
        if (reason != null) KioskLog.w("Nicht abspielbar, übersprungen: " + f.getName() + " (" + reason + ")");
        return reason;
    }

    private static String probeUncached(File f) {
        android.media.MediaExtractor ex = new android.media.MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                android.media.MediaFormat fmt = ex.getTrackFormat(i);
                String mime = fmt.getString(android.media.MediaFormat.KEY_MIME);
                if (mime == null || !mime.startsWith("video/")) continue;
                int w = fmt.getInteger(android.media.MediaFormat.KEY_WIDTH);
                int h = fmt.getInteger(android.media.MediaFormat.KEY_HEIGHT);
                String desc = String.format(Locale.ROOT, "%s %dx%d", mime.substring(6), w, h);
                // Frame-Rate entfernen: findDecoderForFormat ist damit auf manchen Geräten zu streng
                if (fmt.containsKey(android.media.MediaFormat.KEY_FRAME_RATE)) {
                    fmt.setString(android.media.MediaFormat.KEY_FRAME_RATE, null);
                }
                android.media.MediaCodecList list = new android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS);
                String codec = list.findDecoderForFormat(fmt);
                if (codec == null) {
                    // Größe beidseitig prüfen (hochkant gespeicherte Videos), Profil ignorieren
                    for (android.media.MediaCodecInfo info : list.getCodecInfos()) {
                        if (info.isEncoder()) continue;
                        for (String t : info.getSupportedTypes()) {
                            if (!t.equalsIgnoreCase(mime)) continue;
                            android.media.MediaCodecInfo.VideoCapabilities vc =
                                    info.getCapabilitiesForType(t).getVideoCapabilities();
                            if (vc != null && (vc.isSizeSupported(w, h) || vc.isSizeSupported(h, w))) {
                                codec = info.getName();
                            }
                        }
                    }
                }
                return codec == null ? "kein Decoder für " + desc : null;
            }
            return "keine Videospur";
        } catch (Exception e) {
            return "nicht lesbar: " + e.getMessage();
        } finally {
            ex.release();
        }
    }

    static boolean isVideo(String name) {
        if (name.startsWith(".")) return false;
        int dot = name.lastIndexOf('.');
        return dot > 0 && EXT.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    // ---------------------------------------------------------------- Synchronisation

    void syncAsync(boolean forceReload) {
        exec.submit(() -> {
            boolean changed = syncNow();
            if (changed || forceReload) listener.onPlaylistChanged();
        });
    }

    boolean busy() {
        return "running".equals(state);
    }

    /** @return true, wenn sich der lokale Bestand geändert hat. */
    private boolean syncNow() {
        if (!cfg.sourceConfigured()) {
            lastResult = "Keine Quelle konfiguriert";
            return false;
        }
        state = "running";
        long start = System.currentTimeMillis();
        try (Source src = openSource(null)) {
            List<RemoteFile> remote = src.list();
            if (remote.isEmpty()) {
                // Schutz: ein leeres/abgehängtes Share darf den Zwischenspeicher nicht leeren
                throw new IOException("Quelle enthält keine Videos, lokaler Bestand bleibt unverändert");
            }
            File dir = cacheDir();
            Map<String, long[]> man = loadManifest();
            List<RemoteFile> todo = new ArrayList<>();
            long need = 0;
            for (RemoteFile r : remote) {
                File local = new File(dir, r.localName());
                long[] m = man.get(r.localName());
                if (!local.exists() || m == null || m[0] != r.size || m[1] != r.mtime || local.length() != r.size) {
                    todo.add(r);
                    need += r.size;
                }
            }
            long free = dir.getUsableSpace();
            if (need > free - RESERVE_BYTES) {
                throw new IOException(String.format(Locale.ROOT,
                        "Zu wenig Speicher: benötigt %d MB, frei %d MB (Reserve %d MB)",
                        need >> 20, free >> 20, RESERVE_BYTES >> 20));
            }
            long done = 0;
            int n = 0;
            for (RemoteFile r : todo) {
                n++;
                progress = String.format(Locale.ROOT, "%d/%d %s (%d/%d MB)", n, todo.size(), r.rel,
                        done >> 20, need >> 20);
                KioskLog.i("Lade " + r.rel + " (" + (r.size >> 20) + " MB)");
                File part = new File(dir, r.localName() + ".part");
                try (InputStream in = src.open(r); FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[1 << 20];
                    int len;
                    while ((len = in.read(buf)) > 0) {
                        out.write(buf, 0, len);
                        done += len;
                    }
                    out.flush();
                    out.getFD().sync(); // auf den Flash schreiben, sonst geht es bei Stromausfall verloren
                }
                if (part.length() != r.size) {
                    //noinspection ResultOfMethodCallIgnored
                    part.delete();
                    throw new IOException("Unvollständig: " + r.rel);
                }
                File target = new File(dir, r.localName());
                //noinspection ResultOfMethodCallIgnored
                target.delete();
                if (!part.renameTo(target)) throw new IOException("Umbenennen fehlgeschlagen: " + target);
                fsyncDir(dir);
                man.put(r.localName(), new long[]{r.size, r.mtime});
                saveManifest(man);
            }
            // Entfernen, was es in der Quelle nicht mehr gibt (erst nach erfolgreichem Download)
            Set<String> keep = new HashSet<>();
            for (RemoteFile r : remote) keep.add(r.localName());
            int deleted = 0;
            File[] files = dir.listFiles();
            if (files != null) {
                for (File f : files) {
                    String name = f.getName();
                    if (name.equals(MANIFEST) || keep.contains(name)) continue;
                    if (f.delete()) {
                        deleted++;
                        man.remove(name);
                    }
                }
            }
            saveManifest(man);
            fsyncDir(dir); // auch die Löschungen dauerhaft machen
            lastResult = String.format(Locale.ROOT, "OK: %d Videos, %d neu/geändert, %d entfernt (%d s)",
                    remote.size(), todo.size(), deleted, (System.currentTimeMillis() - start) / 1000);
            lastOk = System.currentTimeMillis();
            state = "idle";
            KioskLog.i("Sync " + lastResult);
            return !todo.isEmpty() || deleted > 0;
        } catch (Exception e) {
            state = "error";
            lastResult = "FEHLER: " + e.getMessage();
            KioskLog.e("Sync fehlgeschlagen", e);
            return false;
        } finally {
            lastRun = System.currentTimeMillis();
            progress = "";
        }
    }

    /** Prüft eine Quelle (aktuelle oder mit override überlagerte Einstellungen), ohne etwas zu speichern. */
    JSONObject test(JSONObject override) {
        JSONObject res = new JSONObject();
        try (Source src = openSource(override)) {
            List<RemoteFile> remote = src.list();
            long bytes = 0;
            JSONArray sample = new JSONArray();
            for (RemoteFile r : remote) {
                bytes += r.size;
                if (sample.length() < 10) sample.put(r.rel);
            }
            res.put("ok", true);
            res.put("count", remote.size());
            res.put("mb", bytes >> 20);
            res.put("free_mb", (cacheDir().getUsableSpace() - RESERVE_BYTES) >> 20);
            res.put("sample", sample);
        } catch (Exception e) {
            try {
                res.put("ok", false);
                res.put("error", String.valueOf(e.getMessage() != null ? e.getMessage() : e));
            } catch (Exception ignored) {
                // JSONException kann bei put mit String nicht auftreten
            }
        }
        return res;
    }

    // ---------------------------------------------------------------- Manifest

    private Map<String, long[]> loadManifest() {
        Map<String, long[]> m = new HashMap<>();
        File f = new File(cacheDir(), MANIFEST);
        if (!f.exists()) return m;
        try (InputStream in = new FileInputStream(f)) {
            java.io.ByteArrayOutputStream bos = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int len;
            while ((len = in.read(buf)) > 0) bos.write(buf, 0, len);
            JSONObject o = new JSONObject(bos.toString("UTF-8"));
            for (Iterator<String> it = o.keys(); it.hasNext(); ) {
                String k = it.next();
                JSONArray a = o.getJSONArray(k);
                m.put(k, new long[]{a.getLong(0), a.getLong(1)});
            }
        } catch (Exception e) {
            KioskLog.w("Manifest unlesbar, lade alles neu: " + e);
        }
        return m;
    }

    private void saveManifest(Map<String, long[]> m) throws Exception {
        JSONObject o = new JSONObject();
        for (Map.Entry<String, long[]> e : m.entrySet()) {
            o.put(e.getKey(), new JSONArray().put(e.getValue()[0]).put(e.getValue()[1]));
        }
        File tmp = new File(cacheDir(), MANIFEST + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(o.toString().getBytes(StandardCharsets.UTF_8));
            out.flush();
            out.getFD().sync();
        }
        if (!tmp.renameTo(new File(cacheDir(), MANIFEST))) throw new IOException("Manifest nicht gespeichert");
        fsyncDir(cacheDir());
    }

    /**
     * Macht Umbenennungen/Löschungen in einem Verzeichnis dauerhaft. Ohne das fiel der Zwischenspeicher
     * nach einem Stromausfall kurz nach einem Sync auf den alten Stand zurück.
     */
    private static void fsyncDir(File dir) {
        try {
            java.io.FileDescriptor fd = android.system.Os.open(dir.getAbsolutePath(), android.system.OsConstants.O_RDONLY, 0);
            try {
                android.system.Os.fsync(fd);
            } finally {
                android.system.Os.close(fd);
            }
        } catch (Exception e) {
            KioskLog.w("fsync Verzeichnis " + dir + ": " + e);
        }
    }

    // ---------------------------------------------------------------- Quellen

    static final class RemoteFile {
        final String rel;
        final long size;
        final long mtime;

        RemoteFile(String rel, long size, long mtime) {
            this.rel = rel;
            this.size = size;
            this.mtime = mtime;
        }

        /** Flacher Dateiname im Zwischenspeicher: Unterordner werden mit "__" verbunden. */
        String localName() {
            return rel.replace("/", "__");
        }
    }

    private interface Source extends Closeable {
        List<RemoteFile> list() throws IOException;

        InputStream open(RemoteFile f) throws IOException;
    }

    private String val(JSONObject override, String key) {
        if (override != null && override.has(key)) return override.optString(key, "");
        return cfg.get(key);
    }

    private Source openSource(JSONObject override) throws IOException {
        String local = val(override, Config.LOCAL_SOURCE);
        String host = val(override, Config.NAS_HOST);
        if (!host.isEmpty()) {
            return new SmbSource(host, val(override, Config.NAS_SHARE), val(override, Config.NAS_PATH),
                    val(override, Config.NAS_USER), val(override, Config.NAS_PASS), val(override, Config.NAS_DOMAIN));
        }
        if (!local.isEmpty()) return new DirSource(local);
        throw new IOException("Keine Quelle konfiguriert");
    }

    private static List<RemoteFile> sorted(List<RemoteFile> l) {
        l.sort((a, b) -> NATURAL.compare(a.rel, b.rel));
        return l;
    }

    /** Lokaler Ordner (file:///…), braucht READ_MEDIA_VIDEO. */
    private static final class DirSource implements Source {
        private final File base;

        DirSource(String uri) {
            String path = uri.startsWith("file:") ? Uri.parse(uri).getPath() : uri;
            base = new File(path);
        }

        @Override
        public List<RemoteFile> list() throws IOException {
            if (!base.isDirectory()) throw new IOException("Ordner nicht lesbar: " + base);
            List<RemoteFile> out = new ArrayList<>();
            walk(base, "", out);
            return sorted(out);
        }

        private void walk(File dir, String prefix, List<RemoteFile> out) {
            File[] files = dir.listFiles();
            if (files == null) return;
            for (File f : files) {
                if (f.getName().startsWith(".")) continue;
                if (f.isDirectory()) walk(f, prefix + f.getName() + "/", out);
                else if (isVideo(f.getName())) out.add(new RemoteFile(prefix + f.getName(), f.length(), f.lastModified()));
            }
        }

        @Override
        public InputStream open(RemoteFile f) throws IOException {
            return new FileInputStream(new File(base, f.rel));
        }

        @Override
        public void close() {
        }
    }

    /** SMB2/3-Freigabe über smbj. */
    private static final class SmbSource implements Source {
        private final SMBClient client;
        private final Connection conn;
        private final DiskShare share;
        private final String basePath;

        SmbSource(String host, String shareName, String path, String user, String pass, String domain) throws IOException {
            if (shareName.isEmpty()) throw new IOException("Keine Freigabe (nas_share) angegeben");
            SmbConfig config = SmbConfig.builder()
                    .withTimeout(30, TimeUnit.SECONDS)
                    .withSoTimeout(60, TimeUnit.SECONDS)
                    .withSecurityProvider(new BCSecurityProvider())
                    .build();
            client = new SMBClient(config);
            try {
                conn = client.connect(host);
                AuthenticationContext auth = user.isEmpty()
                        ? AuthenticationContext.guest()
                        : new AuthenticationContext(user, pass.toCharArray(), domain.isEmpty() ? null : domain);
                Session session = conn.authenticate(auth);
                share = (DiskShare) session.connectShare(shareName);
            } catch (Exception e) {
                client.close();
                throw new IOException("SMB " + host + "/" + shareName + ": " + describe(e), e);
            }
            basePath = path.replace('/', '\\').replaceAll("^\\\\+|\\\\+$", "");
        }

        private static String describe(Exception e) {
            String m = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            if (m.contains("STATUS_LOGON_FAILURE")) return "Anmeldung fehlgeschlagen (Benutzer/Passwort)";
            if (m.contains("STATUS_BAD_NETWORK_NAME")) return "Freigabe nicht gefunden";
            if (m.contains("STATUS_ACCESS_DENIED")) return "Zugriff verweigert";
            return m;
        }

        private String full(String rel) {
            String r = rel.replace('/', '\\');
            return basePath.isEmpty() ? r : basePath + "\\" + r;
        }

        @Override
        public List<RemoteFile> list() throws IOException {
            List<RemoteFile> out = new ArrayList<>();
            try {
                walk("", out);
            } catch (IOException e) {
                throw e;
            } catch (Exception e) {
                throw new IOException(describe(e), e);
            }
            return sorted(out);
        }

        private void walk(String rel, List<RemoteFile> out) throws IOException {
            String dir = rel.isEmpty() ? basePath : full(rel.substring(0, rel.length() - 1));
            for (FileIdBothDirectoryInformation f : share.list(dir)) {
                String name = f.getFileName();
                if (name.equals(".") || name.equals("..") || name.startsWith(".")) continue;
                boolean isDir = (f.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0;
                if (isDir) {
                    walk(rel + name + "/", out);
                } else if (isVideo(name)) {
                    out.add(new RemoteFile(rel + name, f.getEndOfFile(), f.getLastWriteTime().toEpochMillis()));
                }
            }
        }

        @Override
        public InputStream open(RemoteFile f) throws IOException {
            try {
                com.hierynomus.smbj.share.File file = share.openFile(full(f.rel),
                        EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                        SMB2CreateDisposition.FILE_OPEN, null);
                return new FilterInputStream(file.getInputStream()) {
                    @Override
                    public void close() throws IOException {
                        try {
                            super.close();
                        } finally {
                            file.close();
                        }
                    }
                };
            } catch (Exception e) {
                throw new IOException(f.rel + ": " + describe(e), e);
            }
        }

        @Override
        public void close() {
            try {
                share.close();
            } catch (Exception ignored) {
                // beim Schließen egal
            }
            try {
                conn.close();
            } catch (Exception ignored) {
                // beim Schließen egal
            }
            client.close();
        }
    }

    // ---------------------------------------------------------------- natürliche Sortierung

    private static final Pattern CHUNK = Pattern.compile("(\\d+|\\D+)");

    static final Comparator<String> NATURAL = (a, b) -> {
        Matcher ma = CHUNK.matcher(a.toLowerCase(Locale.ROOT));
        Matcher mb = CHUNK.matcher(b.toLowerCase(Locale.ROOT));
        while (ma.find() && mb.find()) {
            String ca = ma.group(), cb = mb.group();
            int c;
            if (Character.isDigit(ca.charAt(0)) && Character.isDigit(cb.charAt(0))) {
                c = Long.compare(Long.parseLong(ca.length() > 18 ? ca.substring(0, 18) : ca),
                        Long.parseLong(cb.length() > 18 ? cb.substring(0, 18) : cb));
            } else {
                c = ca.compareTo(cb);
            }
            if (c != 0) return c;
        }
        return Integer.compare(a.length(), b.length());
    };
}
