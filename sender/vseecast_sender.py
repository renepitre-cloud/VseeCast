"""VseeCast Sender - stream your PC screen, a video file or a URL to the
VseeCast app on an Android TV box (vSeeBox V6 Plus) over your home network.

Needs ffmpeg (winget install Gyan.FFmpeg) on PATH or next to this program.

Copyright (c) 2026 RPautomation
"""
import http.client
import json
import os
import queue
import re
import shutil
import socket
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

APP_NAME = "VseeCast Sender"
VERSION = "1.5"
MANAGE_PORT = 7882     # add-apps / debug page the box serves
LATEST_APK_URL = "https://github.com/renepitre-cloud/VseeCast/releases/latest/download/VseeCast.apk"
CONTROL_PORT = 7878      # VseeCast app on the box
DISCOVERY_PORT = 7879    # UDP discovery on the box
STREAM_PORT = 8090       # this PC serves the video here (falls back to 8091-8099)
SHARE_PORT = 7890        # the box's shared screen, channels and timers
LIBRARY_PORT = 8100      # media library (falls back to 8101-8109)
LIBRARY_DISCOVERY_PORT = 7880   # the TV broadcasts here to find PC libraries

VIDEO_TYPES = {
    ".mp4": "video/mp4", ".m4v": "video/mp4", ".mkv": "video/x-matroska", ".webm": "video/webm",
    ".mov": "video/quicktime", ".avi": "video/x-msvideo", ".ts": "video/mp2t", ".m2ts": "video/mp2t",
    ".mts": "video/mp2t", ".wmv": "video/x-ms-wmv", ".flv": "video/x-flv", ".3gp": "video/3gpp",
    ".mpg": "video/mpeg", ".mpeg": "video/mpeg",
}
AUDIO_TYPES = {
    ".mp3": "audio/mpeg", ".m4a": "audio/mp4", ".aac": "audio/aac", ".flac": "audio/flac",
    ".wav": "audio/wav", ".ogg": "audio/ogg", ".opus": "audio/ogg",
}
MEDIA_TYPES = {**VIDEO_TYPES, **AUDIO_TYPES}
DEFAULT_BOX = "192.168.2.103"
DEFAULT_LIBRARY = r"D:\Torrents"
CONFIG_PATH = os.path.join(os.path.expanduser("~"), ".vseecast_sender.json")
NO_WINDOW = 0x08000000 if os.name == "nt" else 0

RESOLUTIONS = ["1920x1080", "1280x720", "2560x1440", "3840x2160"]
FRAMERATES = ["30", "60"]
BITRATES = ["4", "8", "12", "20"]

# (label, ffmpeg codec, extra args, pixel format fed to the encoder)
ENCODERS = [
    ("NVIDIA GPU (h264_nvenc)", "h264_nvenc", ["-preset", "p3", "-tune", "ll", "-rc", "cbr"], "yuv420p"),
    ("Intel GPU (h264_qsv)", "h264_qsv", ["-preset", "veryfast"], "nv12"),
    ("AMD GPU (h264_amf)", "h264_amf", ["-usage", "lowlatency", "-rc", "cbr"], "yuv420p"),
    ("CPU (libx264)", "libx264", ["-preset", "veryfast", "-tune", "zerolatency", "-profile:v", "high"], "yuv420p"),
]

# urllib must never send LAN requests through a system proxy.
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


# --------------------------------------------------------------------- ffmpeg

def find_ffmpeg():
    base = os.path.dirname(sys.executable if getattr(sys, "frozen", False) else os.path.abspath(__file__))
    for candidate in (os.path.join(base, "ffmpeg.exe"), os.path.join(base, "ffmpeg", "bin", "ffmpeg.exe")):
        if os.path.isfile(candidate):
            return candidate
    return shutil.which("ffmpeg")


def run_quiet(args, timeout=20):
    return subprocess.run(args, capture_output=True, text=True, timeout=timeout,
                          creationflags=NO_WINDOW, encoding="utf-8", errors="replace")


def detect_encoders(ffmpeg):
    """Return the encoders that actually work on this PC, fastest first."""
    working = []
    for enc in ENCODERS:
        _label, codec, extra, pixfmt = enc
        args = [ffmpeg, "-hide_banner", "-loglevel", "error",
                "-f", "lavfi", "-i", "testsrc2=size=1280x720:rate=30", "-frames:v", "10",
                "-vf", f"format={pixfmt}", "-c:v", codec, *extra, "-b:v", "4M", "-f", "null", "-"]
        try:
            if run_quiet(args, 30).returncode == 0:
                working.append(enc)
        except Exception:
            pass
    return working


def list_audio_devices(ffmpeg):
    """DirectShow audio inputs (e.g. 'Stereo Mix', a virtual cable, a mic)."""
    if os.name != "nt":
        return []
    try:
        r = run_quiet([ffmpeg, "-hide_banner", "-list_devices", "true", "-f", "dshow", "-i", "dummy"], 15)
    except Exception:
        return []
    devices, section = [], None
    for line in r.stderr.splitlines():
        if "DirectShow audio devices" in line:
            section = "audio"
            continue
        if "DirectShow video devices" in line:
            section = "video"
            continue
        if "Alternative name" in line or '"' not in line:
            continue
        name = line.split('"')[1]
        is_audio = "(audio)" in line or (section == "audio" and "(video)" not in line)
        if is_audio and name and name not in devices:
            devices.append(name)
    return devices


def list_monitors():
    """[(x, y, w, h)] for each monitor, in physical pixels."""
    if os.name != "nt":
        return [(0, 0, 1920, 1080)]
    import ctypes
    from ctypes import wintypes
    user32 = ctypes.windll.user32
    monitors = []
    proc_type = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HMONITOR, wintypes.HDC,
                                   ctypes.POINTER(wintypes.RECT), wintypes.LPARAM)

    def callback(_hmon, _hdc, rect_ptr, _lparam):
        r = rect_ptr.contents
        monitors.append((r.left, r.top, r.right - r.left, r.bottom - r.top))
        return 1

    user32.EnumDisplayMonitors(None, None, proc_type(callback), 0)
    # Primary monitor (the one at 0,0) first.
    monitors.sort(key=lambda m: (m[0] != 0 or m[1] != 0, m[0], m[1]))
    return monitors or [(0, 0, 1920, 1080)]


def build_ffmpeg_cmd(ffmpeg, cfg):
    width, height = cfg["resolution"]
    fps = cfg["fps"]
    bitrate = cfg["bitrate"]
    _label, codec, extra, pixfmt = cfg["encoder"]
    cmd = [ffmpeg, "-hide_banner", "-loglevel", "warning"]
    has_audio = True

    if cfg["mode"] == "screen":
        x, y, w, h = cfg["monitor"]
        cmd += ["-thread_queue_size", "512", "-f", "gdigrab", "-framerate", str(fps), "-draw_mouse", "1",
                "-offset_x", str(x), "-offset_y", str(y), "-video_size", f"{w}x{h}", "-i", "desktop"]
        if cfg.get("audio_device"):
            cmd += ["-thread_queue_size", "512", "-f", "dshow", "-audio_buffer_size", "50",
                    "-i", f"audio={cfg['audio_device']}"]
            maps = ["-map", "0:v:0", "-map", "1:a:0"]
        else:
            has_audio = False
            maps = ["-map", "0:v:0"]
    elif cfg["mode"] == "file":
        cmd += ["-re", "-i", cfg["file"]]
        maps = ["-map", "0:v:0", "-map", "0:a:0?"]
    else:  # url: camera, RTSP, HTTP, SRT...
        src = cfg["url"]
        scheme = src.lower().split(":", 1)[0]
        if scheme == "rtsp":
            cmd += ["-rtsp_transport", "tcp"]
        if scheme in ("rtsp", "rtmp", "udp", "srt", "rtp"):
            cmd += ["-fflags", "nobuffer"]   # live sources: keep latency low
        cmd += ["-i", src]
        maps = ["-map", "0:v:0", "-map", "0:a:0?"]

    vf = (f"scale={width}:{height}:force_original_aspect_ratio=decrease,"
          f"pad={width}:{height}:(ow-iw)/2:(oh-ih)/2,fps={fps},format={pixfmt}")
    cmd += maps + ["-vf", vf, "-c:v", codec, *extra,
                   "-b:v", f"{bitrate}M", "-maxrate", f"{bitrate}M", "-bufsize", f"{max(1, bitrate // 2)}M",
                   "-g", str(fps * 2), "-bf", "0"]
    if has_audio:
        cmd += ["-c:a", "aac", "-b:a", "160k", "-ar", "48000", "-ac", "2"]
    cmd += ["-f", "mpegts", "-mpegts_flags", "+resend_headers", "-muxdelay", "0", "-muxpreload", "0",
            "-flush_packets", "1", "pipe:1"]
    return cmd


def kill_process(proc):
    if proc and proc.poll() is None:
        try:
            proc.terminate()
            proc.wait(timeout=3)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass


# ------------------------------------------------------------- stream server

class StreamState:
    def __init__(self):
        self.lock = threading.Lock()
        self.proc = None
        self.cmd_factory = None   # callable -> ffmpeg command, or None when not casting
        self.log = print


STATE = StreamState()


def _drain_stderr(proc):
    for raw in iter(proc.stderr.readline, b""):
        line = raw.decode("utf-8", "replace").strip()
        if line:
            STATE.log("ffmpeg: " + line)


class StreamHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.0"

    def log_message(self, *_args):
        pass

    def do_HEAD(self):
        self.send_response(200)
        self.send_header("Content-Type", "video/mp2t")
        self.end_headers()

    def do_GET(self):
        if not self.path.startswith("/live.ts"):
            self.send_error(404)
            return
        factory = STATE.cmd_factory
        if factory is None:
            self.send_error(503, "Not casting")
            return
        try:
            cmd = factory()
            with STATE.lock:
                kill_process(STATE.proc)   # only one stream at a time
                proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                                        stdin=subprocess.DEVNULL, creationflags=NO_WINDOW, bufsize=0)
                STATE.proc = proc
        except Exception as e:
            STATE.log(f"Could not start ffmpeg: {e}")
            self.send_error(500, "ffmpeg failed")
            return
        threading.Thread(target=_drain_stderr, args=(proc,), daemon=True).start()

        self.send_response(200)
        self.send_header("Content-Type", "video/mp2t")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        STATE.log(f"TV connected from {self.client_address[0]}, streaming.")
        sent = 0
        try:
            while True:
                chunk = proc.stdout.read(65536)
                if not chunk:
                    break
                self.wfile.write(chunk)
                sent += len(chunk)
        except OSError:
            pass   # TV disconnected
        finally:
            with STATE.lock:
                if STATE.proc is proc:
                    STATE.proc = None
            kill_process(proc)
            STATE.log(f"Stream closed ({sent / 1_000_000:.1f} MB sent).")


class StreamServer:
    def __init__(self):
        self.httpd = None
        self.port = None

    def ensure_running(self):
        if self.httpd:
            return self.port
        last_error = None
        for port in range(STREAM_PORT, STREAM_PORT + 10):
            try:
                httpd = ThreadingHTTPServer(("0.0.0.0", port), StreamHandler)
            except OSError as e:
                last_error = e
                continue
            httpd.daemon_threads = True
            threading.Thread(target=httpd.serve_forever, daemon=True).start()
            self.httpd, self.port = httpd, port
            return port
        raise OSError(f"No free port for the stream server: {last_error}")


# ----------------------------------------------------------- media library

class LibraryHandler(BaseHTTPRequestHandler):
    """Read-only access to one folder:
        GET /api/info               -> {"app":"VseeCastLibrary", ...}
        GET /api/list?path=<rel>    -> folders and media files in that folder
        GET /media/<rel path>       -> the file, with Range support for seeking
    """
    protocol_version = "HTTP/1.1"

    def log_message(self, *_args):
        pass

    def resolve(self, rel):
        """Map a relative path to a real path inside the shared folder, or None."""
        root = os.path.realpath(self.server.root)
        parts = [p for p in rel.replace("\\", "/").split("/") if p not in ("", ".", "..")]
        full = os.path.realpath(os.path.join(root, *parts))
        if full == root or full.startswith(root.rstrip(os.sep) + os.sep):
            return full
        return None

    def send_json(self, obj, code=200):
        body = json.dumps(obj).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        self.wfile.write(body)

    def do_HEAD(self):
        self.handle_request(head=True)

    def do_GET(self):
        self.handle_request(head=False)

    def handle_request(self, head):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/api/info":
            root = os.path.realpath(self.server.root)
            self.send_json({"app": "VseeCastLibrary", "version": VERSION, "name": socket.gethostname(),
                            "folder": os.path.basename(root) or root})
        elif parsed.path == "/api/list":
            rel = urllib.parse.parse_qs(parsed.query).get("path", [""])[0]
            self.send_listing(rel)
        elif parsed.path.startswith("/media/"):
            self.send_media(urllib.parse.unquote(parsed.path[len("/media/"):]), head)
        else:
            self.send_json({"error": "not found"}, 404)

    def send_listing(self, rel):
        folder = self.resolve(rel)
        if not folder or not os.path.isdir(folder):
            self.send_json({"error": "folder not found"}, 404)
            return
        root = os.path.realpath(self.server.root)
        folders, files = [], []
        try:
            entries = list(os.scandir(folder))
        except OSError as e:
            self.send_json({"error": str(e)}, 500)
            return
        for entry in entries:
            if entry.name.startswith((".", "$")):
                continue
            rel_path = os.path.relpath(entry.path, root).replace("\\", "/")
            try:
                if entry.is_dir():
                    folders.append({"name": entry.name, "path": rel_path})
                elif os.path.splitext(entry.name)[1].lower() in MEDIA_TYPES:
                    files.append({"name": entry.name, "path": rel_path, "size": entry.stat().st_size})
            except OSError:
                continue
        folders.sort(key=lambda f: f["name"].casefold())
        files.sort(key=lambda f: f["name"].casefold())
        clean_rel = os.path.relpath(folder, root).replace("\\", "/")
        self.send_json({"path": "" if clean_rel == "." else clean_rel, "folders": folders, "files": files})

    def send_media(self, rel, head):
        path = self.resolve(rel)
        ext = os.path.splitext(path or "")[1].lower()
        if not path or not os.path.isfile(path) or ext not in MEDIA_TYPES:
            self.send_json({"error": "file not found"}, 404)
            return
        size = os.path.getsize(path)
        start, end, status = 0, size - 1, 200
        rng = self.headers.get("Range", "")
        if rng.startswith("bytes="):
            first, _, last = rng[6:].split(",")[0].strip().partition("-")
            try:
                if first == "":
                    start = max(0, size - int(last))
                else:
                    start = int(first)
                    end = int(last) if last else size - 1
            except ValueError:
                start, end = 0, size - 1
            if start >= size:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            end = min(end, size - 1)
            status = 206
        length = end - start + 1
        self.send_response(status)
        self.send_header("Content-Type", MEDIA_TYPES[ext])
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.end_headers()
        if head:
            return
        try:
            with open(path, "rb") as f:
                f.seek(start)
                remaining = length
                while remaining > 0:
                    chunk = f.read(min(1024 * 1024, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
        except OSError:
            self.close_connection = True   # TV seeked or stopped


class LibraryServer:
    """Shares one folder on the LAN and answers the TV's discovery broadcasts."""

    def __init__(self, log=print):
        self.log = log
        self.httpd = None
        self.port = None
        self.folder = None
        self.udp = None

    @property
    def running(self):
        return self.httpd is not None

    def start(self, folder):
        if not os.path.isdir(folder):
            raise OSError(f"Folder not found: {folder}")
        self.stop()
        last_error = None
        for port in range(LIBRARY_PORT, LIBRARY_PORT + 10):
            try:
                httpd = ThreadingHTTPServer(("0.0.0.0", port), LibraryHandler)
            except OSError as e:
                last_error = e
                continue
            httpd.daemon_threads = True
            httpd.root = folder
            threading.Thread(target=httpd.serve_forever, daemon=True).start()
            self.httpd, self.port, self.folder = httpd, port, folder
            break
        else:
            raise OSError(f"No free port for the library: {last_error}")
        self.start_discovery()
        return self.port

    def start_discovery(self):
        try:
            udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            udp.bind(("", LIBRARY_DISCOVERY_PORT))
        except OSError as e:
            self.log(f"Library discovery is off ({e}). The TV can still use the PC's IP address.")
            return
        self.udp = udp
        reply = json.dumps({"app": "VseeCastLibrary", "name": socket.gethostname(),
                            "port": self.port}).encode("utf-8")

        def loop():
            while self.udp is udp:
                try:
                    data, addr = udp.recvfrom(512)
                except ConnectionResetError:
                    continue   # Windows reports ICMP errors from earlier replies here
                except OSError:
                    break
                if data.startswith(b"VSEECAST_LIBRARY_DISCOVER"):
                    try:
                        udp.sendto(reply, addr)
                    except OSError:
                        pass
        threading.Thread(target=loop, daemon=True).start()

    def stop(self):
        if self.udp:
            udp, self.udp = self.udp, None
            try:
                udp.close()
            except OSError:
                pass
        if self.httpd:
            httpd, self.httpd = self.httpd, None
            threading.Thread(target=lambda: (httpd.shutdown(), httpd.server_close()), daemon=True).start()
        self.port = None


# ------------------------------------------------------------------ the box

def local_ip_for(target_ip):
    """The address of this PC on the network that reaches target_ip."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((target_ip, 9))
        return s.getsockname()[0]
    finally:
        s.close()


def box_call(ip, path, params=None, timeout=4):
    url = f"http://{ip}:{CONTROL_PORT}{path}"
    if params:
        url += "?" + urllib.parse.urlencode(params)
    try:
        with _OPENER.open(url, timeout=timeout) as r:
            return r.status, json.loads(r.read().decode("utf-8") or "{}")
    except urllib.error.HTTPError as e:
        try:
            body = json.loads(e.read().decode("utf-8") or "{}")
        except Exception:
            body = {}
        return e.code, body


def discover(timeout=1.5):
    """Broadcast on the LAN and return {ip: name} for every VseeCast box that answers."""
    found = {}
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
    s.settimeout(0.3)
    targets = {"255.255.255.255"}
    try:
        for ip in socket.gethostbyname_ex(socket.gethostname())[2]:
            if not ip.startswith("127."):
                targets.add(ip.rsplit(".", 1)[0] + ".255")
    except Exception:
        pass
    for target in targets:
        try:
            s.sendto(b"VSEECAST_DISCOVER", (target, DISCOVERY_PORT))
        except OSError:
            pass
    end = time.time() + timeout
    while time.time() < end:
        try:
            data, addr = s.recvfrom(2048)
        except (socket.timeout, ConnectionResetError):
            continue
        except OSError:
            break
        try:
            info = json.loads(data.decode("utf-8"))
        except Exception:
            continue
        if info.get("app") == "VseeCast":
            found[addr[0]] = info.get("name", "VseeCast")
    s.close()
    return found


# ---------------------------------------------------------------- recorder

def safe_name(text):
    """A title that is a valid Windows file name."""
    text = re.sub(r'[<>:"/\\|?*\x00-\x1f]', " ", text)
    return re.sub(r"\s+", " ", text).strip(" .")[:80] or "Recording"


def unique_path(folder, stem, ext):
    path, n = os.path.join(folder, stem + ext), 2
    while os.path.exists(path):
        path = os.path.join(folder, f"{stem} ({n}){ext}")
        n += 1
    return path


def keep_pc_awake(on):
    """Must always be called from the same thread; the screen may still turn off."""
    if os.name == "nt":
        import ctypes
        ctypes.windll.kernel32.SetThreadExecutionState(0x80000000 | (0x1 if on else 0))


class Recorder:
    """Asks the box what to record and saves its stream as an MP4.

    Each connection is written to its own part file, so a Wi-Fi drop or a crash
    never loses what was already saved. The parts are joined at the end.
    """
    POLL = 2
    MIN_FREE = 2 * 1024 ** 3

    def __init__(self, ffmpeg, get_settings, log=print, port=SHARE_PORT):
        self.ffmpeg = ffmpeg
        self.get_settings = get_settings   # -> (box ip, pin, recordings folder)
        self.log = log
        self.port = port
        self.message = ""                  # shown on the box's page and in the window
        self.connected = False
        self.job = None
        self.finished = queue.Queue()
        self.stopping = threading.Event()
        self.thread = None

    def start(self):
        self.thread = threading.Thread(target=self.loop, daemon=True)
        self.thread.start()

    def stop(self):
        """Stop and save. Returns once the file is finished."""
        self.stopping.set()
        if self.thread:
            self.thread.join(5)
        job = self.job
        if job:
            job["stop"].set()
            job["thread"].join(120)

    def request(self, ip, pin, path, body=None, timeout=6):
        data = None if body is None else json.dumps(body).encode("utf-8")
        req = urllib.request.Request(f"http://{ip}:{self.port}{path}", data=data,
                                     headers={"X-VseeCast-Pin": pin, "Content-Type": "application/json"})
        return _OPENER.open(req, timeout=timeout)

    def loop(self):
        recovered = set()
        pending = None                     # a finished-recording note the box hasn't received yet
        while not self.stopping.is_set():
            ip, pin, folder = self.get_settings()
            if folder not in recovered:
                recovered.add(folder)
                self.recover(folder)
            wait = self.POLL
            if ip and pin:
                job = self.job
                report = {"state": "recording" if job else "idle", "message": self.message}
                if job:
                    report["seconds"] = int(time.time() - job["since"])
                if pending is None and not self.finished.empty():
                    pending = self.finished.get()
                if pending:
                    report["finished"] = pending
                try:
                    with self.request(ip, pin, "/api/plan/recorder", report) as r:
                        want = json.loads(r.read().decode("utf-8"))
                    pending = None
                    if not self.connected:
                        self.log(f"Recorder connected to the box at {ip}.")
                    self.connected = True
                    self.message = ""
                    keep_pc_awake(bool(want.get("record") or want.get("timers")))
                    self.follow(want.get("record"), ip, pin, folder)
                except urllib.error.HTTPError as e:
                    self.connected = False
                    if e.code in (401, 429):
                        self.message = "Wrong PIN. Use the one shown on the box."
                        wait = 15          # stay under the box's wrong-PIN limit
                    else:
                        self.message = f"The box answered with an error ({e.code}). Is VseeCast up to date there?"
                except (OSError, ValueError):
                    self.connected = False
                    self.message = "Can't reach the box. Is it sharing its screen?"
                    # A recording in progress keeps going; its own connection retries.
                    if self.job and time.time() - self.job["alive"] > 600:
                        self.follow(None, ip, pin, folder)
            else:
                self.connected = False
                self.message = "Enter the PIN shown on the box to turn on recording."
            self.stopping.wait(wait)
        keep_pc_awake(False)

    def follow(self, want, ip, pin, folder):
        job = self.job
        if job and (not want or want["id"] != job["id"]):
            job["stop"].set()
            self.job = job = None
        if want and not job:
            job = {"id": want["id"], "title": want["title"], "since": time.time(), "alive": time.time(),
                   "stop": threading.Event()}
            job["thread"] = threading.Thread(target=self.record, args=(job, ip, pin, folder), daemon=False)
            self.job = job
            job["thread"].start()

    def record(self, job, ip, pin, folder):
        title = safe_name(job["title"])
        stem = title + time.strftime(" %Y-%m-%d %H.%M", time.localtime(job["since"]))
        work = None
        problem = None
        try:
            work = unique_path(folder, ".recording " + stem, "")
            os.makedirs(work)
            self.log(f"Recording {title}...")
            part = 0
            while not job["stop"].is_set():
                try:
                    with self.request(ip, pin, "/live.mp4", timeout=15) as r:
                        part += 1
                        with open(os.path.join(work, f"{part:04d}.mp4"), "wb") as f:
                            checked = 0
                            while not job["stop"].is_set():
                                chunk = r.read1(262144)
                                if not chunk:
                                    break
                                f.write(chunk)
                                job["alive"] = time.time()
                                if time.time() - checked > 10:
                                    checked = time.time()
                                    if shutil.disk_usage(folder).free < self.MIN_FREE:
                                        problem = "Stopped early: the PC's drive is almost full."
                                        break
                except urllib.error.URLError:
                    pass
                except (ConnectionError, TimeoutError, socket.timeout, http.client.HTTPException):
                    pass
                if problem:
                    break
                if not job["stop"].is_set():
                    self.log("Recording: lost the box, trying again...")
                    job["stop"].wait(2)
        except OSError as e:
            problem = f"Couldn't write to the recordings folder: {e.strerror or e}"
        text = self.finish(work, folder, stem) if work and os.path.isdir(work) else "Nothing was saved."
        if problem:
            text = f"{problem} {text}"
        self.log(f"{title}: {text}")
        self.finished.put({"title": job["title"], "text": text})
        if problem:                        # don't restart the same recording
            job["stop"].wait()

    def finish(self, work, folder, stem):
        """Join the parts into one seekable MP4 and tidy up. Keeps the parts if that fails."""
        parts = [os.path.join(work, n) for n in sorted(os.listdir(work)) if re.fullmatch(r"\d{4}\.mp4", n)]
        good = [p for p in parts if os.path.getsize(p) > 20_000]
        if good:
            target = unique_path(folder, stem, ".mp4")
            temp = os.path.join(work, "joined.mp4")
            ok = False
            if self.ffmpeg:
                listing = os.path.join(work, "parts.txt")
                with open(listing, "w", encoding="utf-8") as f:
                    f.writelines(f"file '{os.path.basename(p)}'\n" for p in good)
                try:
                    r = run_quiet([self.ffmpeg, "-y", "-v", "error", "-f", "concat", "-safe", "0", "-i", listing,
                                   "-map", "0", "-c", "copy", "-movflags", "+faststart", temp], 3600)
                    ok = r.returncode == 0 and os.path.getsize(temp) > 0.8 * sum(map(os.path.getsize, good))
                    if not ok:
                        self.log("ffmpeg: " + r.stderr.strip()[-300:])
                except (OSError, subprocess.SubprocessError) as e:
                    self.log(f"Could not join the recording: {e}")
            if ok:
                os.replace(temp, target)
                text = f"Saved as {os.path.basename(target)} ({os.path.getsize(target) / 1024 ** 3:.2f} GB)."
            else:                          # each part still plays by itself
                for i, p in enumerate(good, 1):
                    os.replace(p, unique_path(folder, stem if len(good) == 1 else f"{stem} part {i}", ".mp4"))
                text = f"Saved in {len(good)} part(s)."
        else:
            text = "Nothing was saved. The box sent no picture."
        for name in os.listdir(work):      # only files this program made
            if re.fullmatch(r"\d{4}\.mp4|joined\.mp4|parts\.txt", name):
                os.remove(os.path.join(work, name))
        try:
            os.rmdir(work)
        except OSError:
            pass
        return text

    def recover(self, folder):
        """Finish recordings cut off by a crash or power loss."""
        try:
            names = [n for n in os.listdir(folder) if n.startswith(".recording ")]
        except OSError:
            return
        for n in names:
            try:
                stem = n[len(".recording "):]
                self.log(f"Recovered a cut-off recording. {stem}: " + self.finish(os.path.join(folder, n), folder, stem))
            except OSError as e:
                self.log(f"Could not recover {n}: {e}")


def parse_resolution(text):
    w, h = text.lower().split("x")
    return int(w), int(h)


# ---------------------------------------------------------------------- GUI

def run_gui():
    import tkinter as tk
    from tkinter import ttk, filedialog, messagebox

    if os.name == "nt":
        try:
            import ctypes
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except Exception:
            try:
                import ctypes
                ctypes.windll.user32.SetProcessDPIAware()
            except Exception:
                pass

    class App(tk.Tk):
        def __init__(self):
            super().__init__()
            self.title(f"{APP_NAME} {VERSION}  -  RPautomation")
            self.minsize(620, 640)
            self.log_queue = queue.Queue()
            self.ui_queue = queue.Queue()   # callables from worker threads, run on the UI thread
            STATE.log = lambda msg: self.log_queue.put(msg)
            self.server = StreamServer()
            self.library = LibraryServer(log=lambda msg: self.log_queue.put(msg))
            self.ffmpeg = find_ffmpeg()
            self.encoders = []
            self.monitors = list_monitors()
            self.cfg = self.load_config()
            self.build_ui()
            self.protocol("WM_DELETE_WINDOW", self.on_close)
            self.after(100, self.pump_log)
            self.rec_settings = ("", "", "")
            self.recorder = Recorder(self.ffmpeg, lambda: self.rec_settings, self.log)
            self.pump_recorder()
            self.recorder.start()
            if self.cfg.get("library_auto", True) and os.path.isdir(self.lib_var.get()):
                self.after(300, self.toggle_library)

            if not self.ffmpeg:
                self.log("ffmpeg was not found. Install it with:  winget install Gyan.FFmpeg  "
                         "then restart this program.")
                messagebox.showerror(APP_NAME, "ffmpeg was not found.\n\nInstall it in PowerShell with:\n"
                                     "    winget install Gyan.FFmpeg\n\nthen restart VseeCast Sender.")
            else:
                self.log("Checking your video encoders and audio devices...")
                threading.Thread(target=self.startup_checks, daemon=True).start()

        # ---- layout
        def build_ui(self):
            pad = {"padx": 8, "pady": 4}
            root = ttk.Frame(self, padding=10)
            root.pack(fill="both", expand=True)

            box = ttk.LabelFrame(root, text="TV box", padding=8)
            box.pack(fill="x")
            self.box_var = tk.StringVar(value=self.cfg.get("box", DEFAULT_BOX))
            self.box_combo = ttk.Combobox(box, textvariable=self.box_var, width=40)
            self.box_combo.grid(row=0, column=0, sticky="ew", **pad)
            ttk.Button(box, text="Find boxes", command=self.scan).grid(row=0, column=1, **pad)
            ttk.Button(box, text="Test", command=self.test_box).grid(row=0, column=2, **pad)
            box.columnconfigure(0, weight=1)

            src = ttk.LabelFrame(root, text="What to send", padding=8)
            src.pack(fill="x", pady=(8, 0))
            self.mode_var = tk.StringVar(value=self.cfg.get("mode", "screen"))
            ttk.Radiobutton(src, text="My screen", value="screen", variable=self.mode_var).grid(row=0, column=0, sticky="w", **pad)
            ttk.Radiobutton(src, text="Video file", value="file", variable=self.mode_var).grid(row=2, column=0, sticky="w", **pad)
            ttk.Radiobutton(src, text="Stream URL", value="url", variable=self.mode_var).grid(row=3, column=0, sticky="w", **pad)

            screen_row = ttk.Frame(src)
            screen_row.grid(row=0, column=1, columnspan=2, sticky="ew")
            self.monitor_labels = [f"Monitor {i + 1}: {w}x{h} at ({x},{y})" for i, (x, y, w, h) in enumerate(self.monitors)]
            self.monitor_var = tk.StringVar(value=self.pick(self.cfg.get("monitor"), self.monitor_labels))
            ttk.Combobox(screen_row, textvariable=self.monitor_var, values=self.monitor_labels,
                         state="readonly", width=34).pack(side="left", **pad)
            ttk.Label(src, text="Sound:").grid(row=1, column=0, sticky="e", **pad)
            self.audio_var = tk.StringVar(value="No sound")
            self.audio_combo = ttk.Combobox(src, textvariable=self.audio_var, values=["No sound"],
                                            state="readonly", width=44)
            self.audio_combo.grid(row=1, column=1, columnspan=2, sticky="w", **pad)

            self.file_var = tk.StringVar(value=self.cfg.get("file", ""))
            ttk.Entry(src, textvariable=self.file_var).grid(row=2, column=1, sticky="ew", **pad)
            ttk.Button(src, text="Browse...", command=self.browse).grid(row=2, column=2, **pad)
            self.url_var = tk.StringVar(value=self.cfg.get("url", ""))
            ttk.Entry(src, textvariable=self.url_var).grid(row=3, column=1, columnspan=2, sticky="ew", **pad)
            src.columnconfigure(1, weight=1)

            q = ttk.LabelFrame(root, text="Quality", padding=8)
            q.pack(fill="x", pady=(8, 0))
            self.res_var = tk.StringVar(value=self.pick(self.cfg.get("resolution"), RESOLUTIONS))
            self.fps_var = tk.StringVar(value=self.pick(self.cfg.get("fps"), FRAMERATES))
            self.br_var = tk.StringVar(value=self.pick(self.cfg.get("bitrate"), BITRATES, default="8"))
            self.enc_var = tk.StringVar(value="Checking...")
            ttk.Label(q, text="Size").grid(row=0, column=0, **pad)
            ttk.Combobox(q, textvariable=self.res_var, values=RESOLUTIONS, state="readonly", width=10).grid(row=0, column=1, **pad)
            ttk.Label(q, text="FPS").grid(row=0, column=2, **pad)
            ttk.Combobox(q, textvariable=self.fps_var, values=FRAMERATES, state="readonly", width=4).grid(row=0, column=3, **pad)
            ttk.Label(q, text="Mbps").grid(row=0, column=4, **pad)
            ttk.Combobox(q, textvariable=self.br_var, values=BITRATES, state="readonly", width=4).grid(row=0, column=5, **pad)
            ttk.Label(q, text="Encoder").grid(row=1, column=0, **pad)
            self.enc_combo = ttk.Combobox(q, textvariable=self.enc_var, state="readonly", width=30)
            self.enc_combo.grid(row=1, column=1, columnspan=5, sticky="w", **pad)

            buttons = ttk.Frame(root)
            buttons.pack(fill="x", pady=10)
            self.start_btn = ttk.Button(buttons, text="Start casting", command=self.start, state="disabled")
            self.start_btn.pack(side="left", padx=4)
            ttk.Button(buttons, text="Stop", command=self.stop).pack(side="left", padx=4)

            lib = ttk.LabelFrame(root, text="Media library (browse and play these files on the TV)", padding=8)
            lib.pack(fill="x", pady=(0, 8))
            self.lib_var = tk.StringVar(value=self.cfg.get("library") or DEFAULT_LIBRARY)
            ttk.Entry(lib, textvariable=self.lib_var).grid(row=0, column=0, sticky="ew", **pad)
            ttk.Button(lib, text="Choose folder...", command=self.choose_library).grid(row=0, column=1, **pad)
            self.lib_btn = ttk.Button(lib, text="Start sharing", command=self.toggle_library)
            self.lib_btn.grid(row=0, column=2, **pad)
            self.lib_auto_var = tk.BooleanVar(value=bool(self.cfg.get("library_auto", True)))
            ttk.Checkbutton(lib, text="Share automatically when this program opens",
                            variable=self.lib_auto_var).grid(row=1, column=0, sticky="w", **pad)
            ttk.Button(lib, text="Open library on TV", command=self.open_library_on_tv).grid(row=1, column=2, **pad)
            self.lib_status = tk.StringVar(value="Not sharing.")
            ttk.Label(lib, textvariable=self.lib_status, foreground="#1E6FB8").grid(row=2, column=0, columnspan=3, sticky="w", **pad)
            lib.columnconfigure(0, weight=1)

            rec = ttk.LabelFrame(root, text="Record live TV from the box", padding=8)
            rec.pack(fill="x", pady=(0, 8))
            ttk.Label(rec, text="PIN shown on the box").grid(row=0, column=0, sticky="w", **pad)
            self.pin_var = tk.StringVar(value=self.cfg.get("pin", ""))
            ttk.Entry(rec, textvariable=self.pin_var, width=10).grid(row=0, column=1, sticky="w", **pad)
            ttk.Button(rec, text="Channels and timers", command=self.open_timers).grid(row=0, column=2, **pad)
            ttk.Button(rec, text="Open recordings", command=self.open_recordings).grid(row=0, column=3, **pad)
            ttk.Button(rec, text="Add apps / Debug box", command=self.open_manage).grid(row=0, column=4, **pad)
            ttk.Button(rec, text="Update box to latest", command=self.update_box_from_github).grid(row=0, column=5, **pad)
            self.rec_status = tk.StringVar(value="")
            ttk.Label(rec, textvariable=self.rec_status, foreground="#1E6FB8").grid(row=1, column=0, columnspan=4, sticky="w", **pad)
            rec.columnconfigure(1, weight=1)

            self.log_text = tk.Text(root, height=10, state="disabled", wrap="word")
            self.log_text.pack(fill="both", expand=True)

        @staticmethod
        def pick(value, options, default=None):
            if value in options:
                return value
            return default if default in options else options[0]

        # ---- helpers
        def log(self, msg):
            self.log_queue.put(msg)

        def pump_log(self):
            while not self.ui_queue.empty():
                try:
                    self.ui_queue.get()()
                except Exception as e:
                    self.log(f"UI error: {e}")
            while not self.log_queue.empty():
                msg = self.log_queue.get()
                self.log_text.configure(state="normal")
                self.log_text.insert("end", time.strftime("%H:%M:%S  ") + msg + "\n")
                self.log_text.see("end")
                self.log_text.configure(state="disabled")
            self.after(150, self.pump_log)

        def box_ip(self):
            return self.box_var.get().strip().split()[0] if self.box_var.get().strip() else ""

        def load_config(self):
            try:
                with open(CONFIG_PATH, "r", encoding="utf-8") as f:
                    return json.load(f)
            except Exception:
                return {}

        def save_config(self):
            data = {"box": self.box_ip(), "mode": self.mode_var.get(), "file": self.file_var.get(),
                    "url": self.url_var.get(), "resolution": self.res_var.get(), "fps": self.fps_var.get(),
                    "bitrate": self.br_var.get(), "audio": self.audio_var.get(), "encoder": self.enc_var.get(),
                    "monitor": self.monitor_var.get(), "library": self.lib_var.get(),
                    "library_auto": self.lib_auto_var.get(), "pin": self.pin_var.get().strip()}
            try:
                with open(CONFIG_PATH, "w", encoding="utf-8") as f:
                    json.dump(data, f, indent=2)
            except Exception:
                pass

        # ---- startup
        def startup_checks(self):
            encoders = detect_encoders(self.ffmpeg)
            audio = list_audio_devices(self.ffmpeg)
            self.ui_queue.put(lambda: self.apply_checks(encoders, audio))
            self.scan_worker()

        def apply_checks(self, encoders, audio):
            self.encoders = encoders
            labels = [e[0] for e in encoders]
            self.enc_combo.configure(values=labels)
            if labels:
                self.enc_var.set(self.pick(self.cfg.get("encoder"), labels))
                self.start_btn.configure(state="normal")
                self.log("Encoders that work here: " + ", ".join(labels))
            else:
                self.enc_var.set("none found")
                self.log("No working H.264 encoder found in this ffmpeg build.")
            audio_values = ["No sound"] + audio
            self.audio_combo.configure(values=audio_values)
            self.audio_var.set(self.pick(self.cfg.get("audio"), audio_values))
            if not audio:
                self.log("No audio capture devices found. To send PC sound with your screen, enable "
                         "'Stereo Mix' in Windows Sound settings or install a virtual audio cable.")

        # ---- box actions
        def scan(self):
            self.log("Looking for VseeCast boxes...")
            threading.Thread(target=self.scan_worker, daemon=True).start()

        def scan_worker(self):
            found = discover()
            def update():
                values = [f"{ip}  {name}" for ip, name in found.items()]
                self.box_combo.configure(values=values)
                if found:
                    self.log("Found: " + ", ".join(values))
                    if self.box_ip() not in found:
                        self.box_var.set(values[0])
                else:
                    self.log("No box answered. Make sure VseeCast is open on the TV. "
                             "You can also type the box's IP address.")
            self.ui_queue.put(update)

        def test_box(self):
            ip = self.box_ip()
            def work():
                try:
                    code, info = box_call(ip, "/info")
                    if code == 200:
                        self.log(f"{ip}: {info.get('name')} (Android {info.get('android')}), "
                                 f"VseeCast {info.get('version')}, app open: {info.get('open')}, state: {info.get('state')}")
                    else:
                        self.log(f"{ip} answered with HTTP {code}")
                except Exception as e:
                    self.log(f"Could not reach VseeCast at {ip}: {e}")
            threading.Thread(target=work, daemon=True).start()

        def browse(self):
            path = filedialog.askopenfilename(title="Choose a video",
                                              filetypes=[("Videos", "*.mp4 *.mkv *.mov *.avi *.ts *.webm *.m4v *.wmv"),
                                                         ("All files", "*.*")])
            if path:
                self.file_var.set(path)
                self.mode_var.set("file")

        def collect_cfg(self):
            mode = self.mode_var.get()
            enc = next((e for e in self.encoders if e[0] == self.enc_var.get()), None)
            if not enc:
                messagebox.showerror(APP_NAME, "Pick an encoder first.")
                return None
            cfg = {"mode": mode, "resolution": parse_resolution(self.res_var.get()), "fps": int(self.fps_var.get()),
                   "bitrate": int(self.br_var.get()), "encoder": enc}
            if mode == "screen":
                idx = self.monitor_labels.index(self.monitor_var.get()) if self.monitor_var.get() in self.monitor_labels else 0
                cfg["monitor"] = self.monitors[idx]
                cfg["audio_device"] = None if self.audio_var.get() == "No sound" else self.audio_var.get()
            elif mode == "file":
                if not os.path.isfile(self.file_var.get()):
                    messagebox.showerror(APP_NAME, "Choose a video file first.")
                    return None
                cfg["file"] = self.file_var.get()
            else:
                if not self.url_var.get().strip():
                    messagebox.showerror(APP_NAME, "Enter a stream URL first.")
                    return None
                cfg["url"] = self.url_var.get().strip()
            return cfg

        def start(self):
            ip = self.box_ip()
            if not ip:
                messagebox.showerror(APP_NAME, "Enter the TV box's IP address.")
                return
            cfg = self.collect_cfg()
            if not cfg:
                return
            self.save_config()
            STATE.cmd_factory = lambda: build_ffmpeg_cmd(self.ffmpeg, cfg)
            with STATE.lock:
                kill_process(STATE.proc)

            def work():
                try:
                    port = self.server.ensure_running()
                    my_ip = local_ip_for(ip)
                    url = f"http://{my_ip}:{port}/live.ts?t={int(time.time())}"
                    self.log(f"Asking {ip} to play {url}")
                    code, body = box_call(ip, "/play", {"url": url})
                    if code == 200:
                        self.log("The TV is connecting. The picture should appear in a second or two.")
                    else:
                        self.log(f"The TV said no: {body.get('error', f'HTTP {code}')}")
                except Exception as e:
                    self.log(f"Could not reach VseeCast at {ip}: {e}. Is the app open on the TV?")
            threading.Thread(target=work, daemon=True).start()

        def stop(self):
            STATE.cmd_factory = None
            with STATE.lock:
                kill_process(STATE.proc)
            ip = self.box_ip()
            def work():
                try:
                    box_call(ip, "/stop", timeout=2)
                except Exception:
                    pass
            threading.Thread(target=work, daemon=True).start()
            self.log("Stopped.")

        # ---- recording
        def recordings_folder(self):
            return os.path.join(self.lib_var.get().strip() or DEFAULT_LIBRARY, "Recordings")

        def pump_recorder(self):
            """Tk variables may only be read on this thread, so copy them for the recorder."""
            pin = self.pin_var.get().strip()
            folder = self.recordings_folder()
            if os.path.isdir(os.path.dirname(folder)):
                try:
                    os.makedirs(folder, exist_ok=True)
                except OSError:
                    pass
            self.rec_settings = (self.box_ip(), pin if len(pin) == 6 else "", folder)
            r = self.recorder
            if r.job:
                text = f"Recording {r.job['title']}  -  {int(time.time() - r.job['since']) // 60} min"
            else:
                text = "Ready. Leave this program open so timers can record." if r.connected else r.message
            self.rec_status.set(text)
            self.after(1000, self.pump_recorder)

        def open_timers(self):
            self.save_config()
            webbrowser.open(f"http://{self.box_ip()}:{SHARE_PORT}/#rec")

        def open_recordings(self):
            folder = self.recordings_folder()
            if os.path.isdir(folder) and os.name == "nt":
                os.startfile(folder)

        def open_manage(self):
            # Opens the box's add-apps / debug page in your browser. Upload an
            # APK there and confirm Install on the box; also lists apps and logs.
            self.save_config()
            ip = self.box_ip()
            if not ip:
                messagebox.showinfo(APP_NAME, "Pick or find your box first.")
                return
            webbrowser.open(f"http://{ip}:{MANAGE_PORT}/")

        def update_box_from_github(self):
            # One click: download the newest VseeCast release and send it to the
            # box. The box still shows its Install prompt to confirm.
            self.save_config()
            ip = self.box_ip()
            pin = self.pin_var.get().strip()
            if not ip:
                messagebox.showinfo(APP_NAME, "Pick or find your box first.")
                return
            if len(pin) != 6:
                messagebox.showinfo(APP_NAME, "Type the 6-digit PIN shown on the box first.")
                return
            if not messagebox.askyesno(APP_NAME, "Download the latest VseeCast release and send it to the box?\n\n"
                                       "You'll confirm Install on the box screen with the remote."):
                return
            self.rec_status.set("Downloading latest VseeCast…")
            threading.Thread(target=self._update_worker, args=(ip, pin), daemon=True).start()

        def _update_worker(self, ip, pin):
            try:
                req = urllib.request.Request(LATEST_APK_URL, headers={"User-Agent": APP_NAME})
                with urllib.request.urlopen(req, timeout=120) as r:   # follows GitHub's redirect to the asset
                    apk = r.read()
                if len(apk) < 100_000:
                    raise ValueError("that download doesn't look like an APK")
                self.after(0, lambda: self.rec_status.set(f"Sending {len(apk) // 1048576} MB to the box…"))
                self.push_apk_to_box(ip, pin, "VseeCast.apk", apk)
                self.after(0, lambda: (self.rec_status.set("Sent — confirm Install on the box."),
                                       messagebox.showinfo(APP_NAME,
                                           "Sent to the box. Confirm Install on the box screen with the remote.")))
            except Exception as e:
                self.after(0, lambda e=e: (self.rec_status.set("Update failed."),
                                           messagebox.showerror(APP_NAME, f"Couldn't update the box:\n{e}")))

        def push_apk_to_box(self, ip, pin, name, data):
            url = f"http://{ip}:{MANAGE_PORT}/api/install?name={urllib.parse.quote(name)}"
            req = urllib.request.Request(url, data=data, method="POST",
                                         headers={"X-VseeCast-Pin": pin,
                                                  "Content-Type": "application/octet-stream"})
            with _OPENER.open(req, timeout=180) as r:   # _OPENER skips any system proxy for the LAN
                body = r.read().decode("utf-8", "replace")
            if '"ok":true' not in body:
                raise RuntimeError(body or "the box refused the upload")

        # ---- media library
        def choose_library(self):
            folder = filedialog.askdirectory(title="Choose the folder the TV can browse",
                                             initialdir=self.lib_var.get() or None)
            if folder:
                self.lib_var.set(os.path.normpath(folder))
                if self.library.running:
                    self.toggle_library()   # stop the old share
                    self.toggle_library()   # share the new folder

        def library_url(self):
            ip = self.box_ip()
            try:
                my_ip = local_ip_for(ip) if ip else socket.gethostbyname(socket.gethostname())
            except OSError:
                my_ip = socket.gethostbyname(socket.gethostname())
            return f"http://{my_ip}:{self.library.port}"

        def toggle_library(self):
            if self.library.running:
                self.library.stop()
                self.lib_btn.configure(text="Start sharing")
                self.lib_status.set("Not sharing.")
                self.log("Stopped sharing the library.")
                return
            folder = self.lib_var.get().strip()
            if not os.path.isdir(folder):
                messagebox.showerror(APP_NAME, "Choose a folder to share first.")
                return
            try:
                self.library.start(folder)
            except OSError as e:
                messagebox.showerror(APP_NAME, f"Could not share the folder:\n{e}")
                return
            self.save_config()
            self.lib_btn.configure(text="Stop sharing")
            url = self.library_url()
            self.lib_status.set(f"Sharing {folder}  at  {url}")
            self.log(f"Sharing {folder} at {url}. On the TV, open VseeCast and choose Browse PC library.")

        def open_library_on_tv(self):
            if not self.library.running:
                self.toggle_library()
                if not self.library.running:
                    return
            ip = self.box_ip()
            url = self.library_url()
            def work():
                try:
                    code, body = box_call(ip, "/library", {"url": url})
                    if code == 200:
                        self.log("The TV is showing your library.")
                    else:
                        self.log(f"The TV said no: {body.get('error', f'HTTP {code}')}")
                except Exception as e:
                    self.log(f"Could not reach VseeCast at {ip}: {e}")
            threading.Thread(target=work, daemon=True).start()

        def on_close(self):
            if self.recorder.job and not messagebox.askyesno(
                    APP_NAME, "A recording is running. Stop it, save it and close?"):
                return
            self.save_config()
            self.recorder.stop()
            self.library.stop()
            self.stop()
            self.after(300, self.destroy)

    App().mainloop()


def run_headless_library(folder):
    server = LibraryServer()
    port = server.start(folder)
    print(f"VseeCast library: sharing {folder} on port {port}. Press Ctrl+C to stop.")
    try:
        while True:
            time.sleep(1)
    except KeyboardInterrupt:
        server.stop()


if __name__ == "__main__":
    if len(sys.argv) >= 2 and sys.argv[1] == "--library":
        run_headless_library(sys.argv[2] if len(sys.argv) >= 3 else DEFAULT_LIBRARY)
    else:
        run_gui()
