package local.kiosk.launcher;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Minimaler HTTP/JSON-Steuerserver. Jede Anfrage braucht "Authorization: Bearer <api_token>".
 * Eine Anfrage pro Verbindung (Connection: close).
 */
final class ControlServer {
    interface Handler {
        /** @return Antwort-JSON; Feld "_status" (int) setzt optional den HTTP-Status. */
        JSONObject handle(String method, String path, JSONObject body) throws Exception;
    }

    private static final int MAX_BODY = 64 * 1024;

    private final int port;
    private final Config cfg;
    private final Handler handler;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private volatile ServerSocket server;

    ControlServer(int port, Config cfg, Handler handler) {
        this.port = port;
        this.cfg = cfg;
        this.handler = handler;
    }

    void start() {
        Thread t = new Thread(() -> {
            while (true) {
                try (ServerSocket ss = new ServerSocket()) {
                    ss.setReuseAddress(true);
                    ss.bind(new InetSocketAddress(port));
                    server = ss;
                    KioskLog.i("Steuerung lauscht auf Port " + port);
                    while (!ss.isClosed()) {
                        Socket s = ss.accept();
                        pool.submit(() -> serve(s));
                    }
                } catch (IOException e) {
                    if (server != null && server.isClosed() && Thread.currentThread().isInterrupted()) return;
                    KioskLog.e("Steuerserver-Fehler, neuer Versuch in 10 s", e);
                }
                try {
                    Thread.sleep(10_000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }, "control-server");
        t.setDaemon(true);
        t.start();
    }

    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(15_000);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            String requestLine = readLine(in);
            if (requestLine == null) return;
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                write(sock, 400, err("Ungültige Anfrage"));
                return;
            }
            String method = parts[0].toUpperCase(Locale.ROOT);
            String path = parts[1].split("\\?")[0];
            int contentLength = 0;
            String auth = "";
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int c = line.indexOf(':');
                if (c <= 0) continue;
                String name = line.substring(0, c).trim().toLowerCase(Locale.ROOT);
                String value = line.substring(c + 1).trim();
                if (name.equals("content-length")) contentLength = Integer.parseInt(value);
                if (name.equals("authorization")) auth = value;
            }
            if (contentLength < 0 || contentLength > MAX_BODY) {
                write(sock, 413, err("Anfrage zu groß"));
                return;
            }
            byte[] bodyBytes = new byte[contentLength];
            int read = 0;
            while (read < contentLength) {
                int n = in.read(bodyBytes, read, contentLength - read);
                if (n < 0) break;
                read += n;
            }
            String token = cfg.get(Config.API_TOKEN);
            if (token.isEmpty()) {
                write(sock, 503, err("Kein API-Token gesetzt (per adb provisionieren)"));
                return;
            }
            if (!constantTimeEquals(auth, "Bearer " + token)) {
                KioskLog.w("Steuerung: Anfrage ohne gültigen Token von " + sock.getInetAddress());
                write(sock, 401, err("Nicht autorisiert"));
                return;
            }
            JSONObject body = read > 0 ? new JSONObject(new String(bodyBytes, 0, read, StandardCharsets.UTF_8))
                    : new JSONObject();
            JSONObject res;
            int status = 200;
            try {
                res = handler.handle(method, path, body);
                if (res.has("_status")) {
                    status = res.getInt("_status");
                    res.remove("_status");
                }
            } catch (Exception e) {
                KioskLog.e("Steuerung: " + method + " " + path, e);
                res = err(String.valueOf(e));
                status = 500;
            }
            write(sock, status, res);
        } catch (Exception e) {
            KioskLog.w("Steuerung: Verbindung abgebrochen: " + e);
        }
    }

    static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try {
            o.put("ok", false);
            o.put("error", msg);
        } catch (Exception ignored) {
            // put(String) kann nicht scheitern
        }
        return o;
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') break;
            if (c != '\r') buf.write(c);
            if (buf.size() > 8192) throw new IOException("Kopfzeile zu lang");
        }
        if (c == -1 && buf.size() == 0) return null;
        return buf.toString("ISO-8859-1");
    }

    private static void write(Socket sock, int status, JSONObject body) throws IOException {
        byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : status == 401 ? "Unauthorized" : status == 404 ? "Not Found" : "Error";
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\n"
                + "Content-Length: " + data.length + "\r\n"
                + "Connection: close\r\n\r\n";
        OutputStream out = sock.getOutputStream();
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(data);
        out.flush();
    }
}
