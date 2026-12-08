#!/usr/bin/env python3
"""Steuert den Kiosk Player auf dem TV (HTTP/JSON, Port 8080, Token aus kiosk.env).

  ./kiosk.py prepare                 Neue Videos von der Freigabe umwandeln (-> kiosk/), dann TV-Reload
  ./kiosk.py status                  Was läuft? Sync-Stand, Videos, freier Speicher
  ./kiosk.py reload                  Quelle synchronisieren und Playlist von vorn starten
  ./kiosk.py sync                    Nur synchronisieren (Playlist wird bei Änderungen neu geladen)
  ./kiosk.py test-nas                NAS aus nas.env vom TV aus testen (ändert nichts)
  ./kiosk.py set-nas                 NAS aus nas.env testen, übernehmen, synchronisieren
  ./kiosk.py set-local <file:///…>   Lokalen Ordner auf dem TV als Quelle nutzen (NAS wird geleert)
  ./kiosk.py set <schlüssel> <wert>  z. B. set sync_interval_h 6 | set shuffle true
  ./kiosk.py log                     Letzte Meldungen des Players
  ./kiosk.py ein | aus               TV sofort einschalten / in Standby schalten
  ./kiosk.py timer                   Ein-/Ausschaltzeiten anzeigen
  ./kiosk.py timer 10:00 22:00       Täglich um 10:00 ein, um 22:00 aus (--einmal: nur einmal)
  ./kiosk.py timer --aus             Beide Timer abschalten

Zugangsdaten: kiosk.env (KIOSK_HOST, KIOSK_PORT, KIOSK_TOKEN), NAS: nas.env.
--host überschreibt die TV-IP (z. B. am neuen Standort).
"""
import argparse
import json
import os
import sys
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))


def load_env(name, required=()):
    path = os.path.join(HERE, name)
    env = {}
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.rstrip("\n")
                if line.strip() and not line.lstrip().startswith("#") and "=" in line:
                    k, v = line.split("=", 1)
                    env[k.strip()] = v  # Werte nicht strippen (Passwort darf Leerzeichen enthalten)
    for k in required:
        if not env.get(k, "").strip():
            sys.exit("%s fehlt oder ist leer in %s" % (k, path))
    return env


class Kiosk:
    def __init__(self, host, port, token):
        self.base = "http://%s:%s" % (host, port)
        self.token = token

    def call(self, method, path, body=None, timeout=20):
        data = json.dumps(body).encode() if body is not None else None
        req = urllib.request.Request(self.base + path, data=data, method=method, headers={
            "Authorization": "Bearer " + self.token, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=timeout) as r:
                return json.load(r)
        except urllib.error.HTTPError as e:
            try:
                msg = json.load(e).get("error", "")
            except Exception:  # noqa: BLE001
                msg = ""
            sys.exit("HTTP %s von %s: %s" % (e.code, self.base, msg or e.reason))
        except (urllib.error.URLError, OSError) as e:
            sys.exit("Kiosk Player nicht erreichbar unter %s: %s" % (self.base, e))


def nas_config():
    e = load_env("nas.env", required=("NAS_HOST", "NAS_SHARE", "NAS_USER", "NAS_PASS"))
    return {"nas_host": e["NAS_HOST"].strip(), "nas_share": e["NAS_SHARE"].strip(),
            "nas_path": e.get("NAS_PATH", "").strip().strip("/"), "nas_user": e["NAS_USER"].strip(),
            "nas_pass": e["NAS_PASS"], "nas_domain": e.get("NAS_DOMAIN", "").strip()}


# ---------------------------------------------------------------------------- prepare

VIDEO_EXT = {".mp4", ".m4v", ".mov", ".mkv", ".webm", ".ts", ".3gp", ".avi"}
MANIFEST = ".kiosk-prepare.json"
# Zielformat: einheitlich -> lückenlose Übergänge; das kann der Full-HD-Decoder des TVs sicher
VF_FIT = ("scale=1080:1920:force_original_aspect_ratio=decrease,"
          "pad=1080:1920:(ow-iw)/2:(oh-ih)/2,setsar=1,fps=30,format=yuv420p")
VF_HDR = "colorspace=all=bt709:iall=bt2020:itrc=bt2020-10:fast=1,"  # HLG/BT.2020 -> BT.709 SDR


def run(cmd, **kw):
    import subprocess
    return subprocess.run(cmd, check=True, capture_output=True, text=True, **kw)


def mount_share(e):
    """Hängt die Freigabe ein (oder nutzt eine im Finder eingehängte). Gibt (pfad, aushängen?) zurück."""
    import subprocess
    import tempfile
    from urllib.parse import quote
    share = e["NAS_SHARE"].strip()
    host = e["NAS_HOST"].strip()
    needle = ("@%s/%s on " % (host, quote(share))).lower()
    for line in run(["mount"]).stdout.splitlines():
        # z. B. "//user@192.0.2.10/videos on /Volumes/videos (smbfs, ...)"
        if line.startswith("//") and needle in line.lower():
            mp = line.split(" on ", 1)[1].rsplit(" (", 1)[0]
            print("Nutze eingehängte Freigabe:", mp)
            return mp, False
    mp = tempfile.mkdtemp(prefix="kiosk-nas-")
    url = "//%s:%s@%s/%s" % (quote(e["NAS_USER"].strip(), safe=""), quote(e["NAS_PASS"], safe=""),
                             host, quote(share))
    r = subprocess.run(["mount_smbfs", "-N", url, mp], capture_output=True, text=True)
    if r.returncode != 0:
        os.rmdir(mp)
        err = r.stderr.replace(quote(e["NAS_PASS"], safe=""), "***").strip()
        sys.exit("Einhängen von //%s/%s fehlgeschlagen: %s" % (host, share, err))
    return mp, True


def unmount_share(mp):
    import subprocess
    subprocess.run(["umount", mp], capture_output=True)
    try:
        os.rmdir(mp)
    except OSError:
        pass


def probe(path):
    out = run(["ffprobe", "-v", "error", "-select_streams", "v:0", "-show_entries",
               "stream=codec_name,width,height,pix_fmt,color_transfer,color_primaries",
               "-of", "json", path]).stdout
    streams = json.loads(out).get("streams", [])
    return streams[0] if streams else None


def prepare(k, e, no_reload=False, force=False):
    import shutil
    import tempfile
    src_sub = e.get("NAS_SOURCE_PATH", "").strip().strip("/")
    out_sub = e.get("NAS_PATH", "").strip().strip("/")
    if not out_sub:
        sys.exit("NAS_PATH in nas.env muss ein Unterordner sein (z. B. kiosk), nicht die Wurzel der Freigabe")
    if out_sub == src_sub:
        sys.exit("NAS_PATH und NAS_SOURCE_PATH dürfen nicht gleich sein")
    mp, do_unmount = mount_share(e)
    tmp = tempfile.mkdtemp(prefix="kiosk-prepare-")
    try:
        src_root = os.path.join(mp, src_sub) if src_sub else mp
        out_root = os.path.join(mp, out_sub)
        os.makedirs(out_root, exist_ok=True)
        out_real = os.path.realpath(out_root)
        man_path = os.path.join(out_root, MANIFEST)
        man = {}
        if os.path.exists(man_path) and not force:
            with open(man_path, encoding="utf-8") as f:
                man = json.load(f)

        # Originale sammeln (ohne Ausgabeordner, ohne versteckte Dateien)
        sources = []
        for dirpath, dirnames, filenames in os.walk(src_root):
            dirnames[:] = sorted(d for d in dirnames if not d.startswith(".")
                                 and os.path.realpath(os.path.join(dirpath, d)) != out_real)
            for fn in sorted(filenames):
                if fn.startswith(".") or os.path.splitext(fn)[1].lower() not in VIDEO_EXT:
                    continue
                full = os.path.join(dirpath, fn)
                sources.append((os.path.relpath(full, src_root), full))

        # Eindeutige Ausgabenamen: Unterordner mit "__" verbinden, Endung .mp4
        wanted = {}
        for rel, full in sources:
            stem = os.path.splitext(rel.replace(os.sep, "__"))[0]
            name = stem + ".mp4"
            if name in wanted:
                name = "%s_%s.mp4" % (stem, os.path.splitext(rel)[1][1:].lower())
            wanted[name] = (rel, full)

        done = skipped = failed = 0
        for name, (rel, full) in sorted(wanted.items()):
            st = os.stat(full)
            entry = man.get(name)
            if (entry and entry["src"] == rel and entry["size"] == st.st_size
                    and entry["mtime"] == int(st.st_mtime) and os.path.exists(os.path.join(out_root, name))):
                skipped += 1
                continue
            info = probe(full)
            if not info:
                print("  übersprungen (keine Videospur):", rel)
                failed += 1
                continue
            hdr = info.get("color_transfer") in ("arib-std-b67", "smpte2084") or info.get("color_primaries") == "bt2020"
            note = "HDR->SDR, " if hdr else ""
            if info.get("color_transfer") == "smpte2084":
                note += "PQ-HDR (Farben ggf. blass), "
            print("  %s (%s %sx%s, %swandle um) -> %s" % (rel, info.get("codec_name"), info.get("width"),
                                                         info.get("height"), note, name))
            local = os.path.join(tmp, name)
            try:
                run(["ffmpeg", "-nostdin", "-loglevel", "error", "-y", "-i", full, "-map", "0:v:0", "-an",
                     "-vf", (VF_HDR if hdr else "") + VF_FIT,
                     "-c:v", "libx264", "-profile:v", "high", "-level", "4.1", "-crf", "20", "-preset", "medium",
                     "-color_primaries", "bt709", "-color_trc", "bt709", "-colorspace", "bt709",
                     "-movflags", "+faststart", local])
            except Exception as ex:  # noqa: BLE001
                print("  FEHLER bei %s: %s" % (rel, getattr(ex, "stderr", ex)))
                failed += 1
                continue
            part = os.path.join(out_root, "." + name + ".part")
            shutil.copyfile(local, part)
            os.replace(part, os.path.join(out_root, name))
            os.remove(local)
            man[name] = {"src": rel, "size": st.st_size, "mtime": int(st.st_mtime)}
            with open(man_path, "w", encoding="utf-8") as f:
                json.dump(man, f, indent=1, ensure_ascii=False)
            done += 1

        # Ausgaben zu gelöschten Originalen entfernen (nur von prepare erzeugte Dateien)
        removed = 0
        for name in list(man):
            if name not in wanted:
                try:
                    os.remove(os.path.join(out_root, name))
                except FileNotFoundError:
                    pass
                del man[name]
                removed += 1
        with open(man_path, "w", encoding="utf-8") as f:
            json.dump(man, f, indent=1, ensure_ascii=False)
        print("prepare: %d umgewandelt, %d unverändert, %d entfernt, %d Fehler -> %s/%s/"
              % (done, skipped, removed, failed, e["NAS_SHARE"].strip(), out_sub))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)
        if do_unmount:
            unmount_share(mp)

    # TV auf den Ausgabeordner einstellen und neu laden
    cfg = k.call("GET", "/status")["config"]
    if cfg.get("nas_path", "") != out_sub or not cfg.get("nas_host"):
        k.call("POST", "/config", dict(nas_config(), local_source=""))
        print("TV-Quelle auf %s/%s/ gestellt" % (e["NAS_SHARE"].strip(), out_sub))
    if no_reload:
        print("Kein Reload (--no-reload). Später: ./kiosk.py reload")
        return True
    print("Reload auf dem TV ...")
    k.call("POST", "/reload")
    return wait_sync(k)


MODE_DE = {"off": "aus", "daily": "täglich", "once": "einmal"}


def print_timer(r):
    print("Einschalten: %s (%s)" % (r["on_time"], MODE_DE.get(r["on_mode"], r["on_mode"])))
    print("Ausschalten: %s (%s)" % (r["off_time"], MODE_DE.get(r["off_mode"], r["off_mode"])))
    if not r.get("can_write"):
        print("Hinweis: Ändern nicht erlaubt, einmalig per adb freigeben (siehe README)")


def print_test(r):
    if r.get("ok"):
        print("OK: %d Videos, %d MB (frei auf dem TV: %d MB)" % (r["count"], r["mb"], r["free_mb"]))
        for s in r.get("sample", []):
            print("   ", s)
        if r["mb"] > r["free_mb"]:
            print("WARNUNG: Die Videos passen nicht in den freien Speicher des TVs.")
    else:
        print("FEHLER:", r.get("error"))
    return r.get("ok", False)


def print_status(s):
    p = s["player"]
    print("Version %s, läuft seit %d min" % (s["version"], s["uptime_s"] // 60))
    pt = s.get("power_timer", {})
    if pt:
        print("TV:      %s   Timer: ein %s (%s), aus %s (%s)" % (
            "an" if pt.get("screen_on") else "STANDBY", pt["on_time"], MODE_DE.get(pt["on_mode"], pt["on_mode"]),
            pt["off_time"], MODE_DE.get(pt["off_mode"], pt["off_mode"])))
    if "count" in p:
        print("Player:  %s, %s  %d/%d  %s  (%d/%d s)%s" % (
            p["state"], "spielt" if p["playing"] else "steht", p["index"] + 1, p["count"],
            p["current"], p["position_s"], p["duration_s"], "  [Wartungsmenü offen]" if p["menu_visible"] else ""))
    else:
        print("Player: ", p["state"])
    y = s["sync"]
    last = time.strftime("%d.%m. %H:%M", time.localtime(y["last_run"] / 1000)) if y["last_run"] else "nie"
    print("Sync:    %s, zuletzt %s: %s%s" % (y["state"], last, y["last_result"],
                                            ("  [" + y["progress"] + "]") if y["progress"] else ""))
    c = s["config"]
    src = ("smb://%s/%s/%s (User %s, Passwort %s)" % (c["nas_host"], c["nas_share"], c["nas_path"], c["nas_user"],
                                                      "gesetzt" if c["nas_pass_set"] else "FEHLT")
           if c["nas_host"] else c["local_source"] or "keine")
    print("Quelle:  %s, Sync alle %s h" % (src, c["sync_interval_h"]))
    print("Videos:  %d lokal, %d MB frei, TV stumm: %s" % (len(s["videos"]), s["free_mb"],
                                                         "ja" if s["tv_muted"] else "NEIN"))
    for v in s["videos"]:
        print("   ", v)


def wait_sync(k, timeout=3600):
    """Wartet, bis der Sync fertig ist, und zeigt den Fortschritt."""
    time.sleep(2)
    t0 = time.time()
    last = ""
    while time.time() - t0 < timeout:
        y = k.call("GET", "/status")["sync"]
        if y["state"] != "running":
            print("Sync:", y["last_result"])
            return not y["last_result"].startswith("FEHLER")
        if y["progress"] and y["progress"] != last:
            print("  ", y["progress"])
            last = y["progress"]
        time.sleep(3)
    print("Sync läuft noch (Abbruch des Wartens nach %d s)" % timeout)
    return False


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--host", help="TV-IP (überschreibt KIOSK_HOST)")
    sub = ap.add_subparsers(dest="cmd", required=True)
    for c in ("status", "reload", "sync", "test-nas", "set-nas", "log"):
        sub.add_parser(c)
    sub.add_parser("ein", help="TV aus dem Standby einschalten")
    sub.add_parser("aus", help="TV in den Standby schalten")
    tm = sub.add_parser("timer", help="Ein-/Ausschaltzeiten anzeigen oder setzen")
    tm.add_argument("on", nargs="?", help="Einschaltzeit HH:MM")
    tm.add_argument("off", nargs="?", help="Ausschaltzeit HH:MM")
    tm.add_argument("--aus", action="store_true", help="beide Timer abschalten")
    tm.add_argument("--einmal", action="store_true", help="Zeiten nur einmal statt täglich")
    pp = sub.add_parser("prepare", help="Originale umwandeln -> kiosk/, dann TV-Reload")
    pp.add_argument("--no-reload", action="store_true", help="nur umwandeln, TV nicht neu laden")
    pp.add_argument("--force", action="store_true", help="alle Videos neu umwandeln")
    sl = sub.add_parser("set-local")
    sl.add_argument("uri")
    st = sub.add_parser("set")
    st.add_argument("key", choices=["sync_interval_h", "shuffle", "dpad_fix"])
    st.add_argument("value")
    a = ap.parse_args()

    env = load_env("kiosk.env", required=("KIOSK_TOKEN",))
    host = a.host or env.get("KIOSK_HOST", "").strip()
    if not host:
        sys.exit("Keine TV-IP: KIOSK_HOST in kiosk.env setzen oder --host angeben")
    k = Kiosk(host, env.get("KIOSK_PORT", "8080").strip(), env["KIOSK_TOKEN"].strip())

    if a.cmd == "status":
        print_status(k.call("GET", "/status"))
    elif a.cmd == "log":
        for line in k.call("GET", "/status")["log"]:
            print(line)
    elif a.cmd == "reload":
        print(k.call("POST", "/reload")["message"])
        sys.exit(0 if wait_sync(k) else 1)
    elif a.cmd == "sync":
        print(k.call("POST", "/sync")["message"])
        sys.exit(0 if wait_sync(k) else 1)
    elif a.cmd == "test-nas":
        c = nas_config()
        print("Teste vom TV aus: smb://%s/%s/%s" % (c["nas_host"], c["nas_share"], c["nas_path"]))
        sys.exit(0 if print_test(k.call("POST", "/test", c, timeout=120)) else 1)
    elif a.cmd == "set-nas":
        c = nas_config()
        print("Teste vom TV aus: smb://%s/%s/%s" % (c["nas_host"], c["nas_share"], c["nas_path"]))
        r = k.call("POST", "/test", c, timeout=120)
        if not print_test(r) or r["count"] == 0:
            sys.exit("Quelle NICHT übernommen.")
        k.call("POST", "/config", dict(c, local_source=""))
        print("Quelle übernommen, synchronisiere ...")
        k.call("POST", "/reload")
        sys.exit(0 if wait_sync(k) else 1)
    elif a.cmd in ("ein", "aus"):
        r = k.call("POST", "/power/on" if a.cmd == "ein" else "/power/off", timeout=30)
        print(r.get("message", ""))
        if not r.get("ok", True) and r.get("error"):
            sys.exit("FEHLER: " + r["error"])
    elif a.cmd == "timer":
        if a.aus:
            r = k.call("POST", "/power", {"on_mode": "off", "off_mode": "off"})
        elif a.on or a.off:
            if not (a.on and a.off):
                sys.exit("Bitte beide Zeiten angeben: ./kiosk.py timer 10:00 22:00")
            mode = "once" if a.einmal else "daily"
            r = k.call("POST", "/power", {"on_time": a.on, "off_time": a.off, "on_mode": mode, "off_mode": mode})
        else:
            r = k.call("GET", "/power")
        print_timer(r)
    elif a.cmd == "prepare":
        e = load_env("nas.env", required=("NAS_HOST", "NAS_SHARE", "NAS_USER", "NAS_PASS"))
        sys.exit(0 if prepare(k, e, no_reload=a.no_reload, force=a.force) else 1)
    elif a.cmd == "set-local":
        k.call("POST", "/config", {"local_source": a.uri, "nas_host": "", "nas_share": "", "nas_path": "",
                                   "nas_user": "", "nas_pass": ""})
        print("Lokale Quelle gesetzt:", a.uri)
        k.call("POST", "/reload")
        sys.exit(0 if wait_sync(k) else 1)
    elif a.cmd == "set":
        print(json.dumps(k.call("POST", "/config", {a.key: a.value})["config"], indent=2, ensure_ascii=False))


if __name__ == "__main__":
    main()
