"""Installs VseeCast.apk on a running emulator, shares its screen and checks the stream.

Used by GitHub Actions. Copyright (c) 2026 RPautomation
"""
import functools, http.server, json, os, re, subprocess, sys, threading, time, urllib.error, urllib.request

PKG = "com.rpautomation.vseecast"
OUT = "test-output"
os.makedirs(OUT, exist_ok=True)
failures = []


def sh(*a, **k):
    r = subprocess.run(a, capture_output=True, text=True, timeout=k.pop("timeout", 90))
    return r.stdout + ("" if a[0] == "ffprobe" else r.stderr)


def adb(*a):
    return sh("adb", *a)


def check(name, ok, detail=""):
    print(("PASS " if ok else "FAIL ") + name + (f"  [{detail}]" if detail != "" else ""), flush=True)
    if not ok:
        failures.append(name)


def shot(name):
    with open(f"{OUT}/{name}.png", "wb") as f:
        f.write(subprocess.run(["adb", "exec-out", "screencap", "-p"], capture_output=True, timeout=60).stdout)


def ui():
    adb("shell", "rm", "-f", "/sdcard/u.xml")
    msg = adb("shell", "uiautomator", "dump", "/sdcard/u.xml")
    x = adb("shell", "cat", "/sdcard/u.xml")
    if "<node" not in x:
        print("  uiautomator:", msg.strip()[:200], flush=True)
    return x


def tap(text, wait=20, exact=False):
    end = time.time() + wait
    while time.time() < end:
        x = ui()
        m = re.search(r'text="' + re.escape(text) + (r'"' if exact else r'[^"]*"') + r'[^>]*?bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"', x)
        if m:
            a, b, c, d = map(int, m.groups())
            adb("shell", "input", "tap", str((a + c) // 2), str((b + d) // 2))
            return True
        time.sleep(1)
    print("  not on screen:", text, "| saw:", [t for t in re.findall(r'text="([^"]+)"', x)][:12], flush=True)
    return False


def http_req(path, pin=None, method="GET", port=7890, body=b""):
    r = urllib.request.Request(f"http://127.0.0.1:{port}{path}", method=method, data=body if method == "POST" else None)
    if pin:
        r.add_header("X-VseeCast-Pin", pin)
    try:
        with urllib.request.urlopen(r, timeout=15) as f:
            return f.status, f.read().decode()
    except urllib.error.HTTPError as e:
        return e.code, e.read().decode()
    except Exception as e:
        return 0, repr(e)


def colour(p):
    """Average saturation of the last second: high for the test video, low for our home screen."""
    o = sh("ffmpeg", "-v", "error", "-i", p, "-vf", "signalstats,metadata=print:key=lavfi.signalstats.SATAVG:file=-", "-an", "-f", "null", "-")
    v = [float(x) for x in re.findall(r"SATAVG=([\d.]+)", o)]
    return sum(v[-8:]) / max(1, len(v[-8:]))


def record(name, pin, secs):
    p = f"{OUT}/{name}.mp4"
    sh("curl", "-s", "-m", str(secs), "-H", f"X-VseeCast-Pin: {pin}", "-o", p, "http://127.0.0.1:7890/live.mp4", timeout=secs + 20)
    info = json.loads(sh("ffprobe", "-v", "error", "-count_frames", "-show_streams", "-of", "json", p) or "{}")
    sh("ffmpeg", "-y", "-v", "error", "-sseof", "-1", "-i", p, "-frames:v", "1", f"{OUT}/{name}.png")
    return p, {s["codec_type"]: s for s in info.get("streams", [])}


adb("root"); time.sleep(3); adb("wait-for-device")
sdk = int(adb("shell", "getprop", "ro.build.version.sdk").strip().splitlines()[-1])
print("SDK", sdk)
print(adb("install", "-r", "-g", "VseeCast.apk"))
adb("shell", "appops", "set", PKG, "PROJECT_MEDIA", "allow")
adb("shell", "settings", "put", "secure", "enabled_accessibility_services", f"{PKG}/{PKG}.RemoteControlService")
adb("shell", "settings", "put", "secure", "accessibility_enabled", "1")
for p in (7878, 7890, 7882):
    adb("forward", f"tcp:{p}", f"tcp:{p}")

# A test video with a loud tone, served from the host.
sh("ffmpeg", "-y", "-v", "error", "-f", "lavfi", "-i", "testsrc2=s=1280x720:r=30", "-f", "lavfi", "-i", "sine=440:r=48000",
   "-t", "240", "-c:v", "libx264", "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac", "tone.mp4", timeout=300)
srv = http.server.ThreadingHTTPServer(("0.0.0.0", 8000), functools.partial(http.server.SimpleHTTPRequestHandler, directory="."))
threading.Thread(target=srv.serve_forever, daemon=True).start()

# A slow emulator can show "System UI isn't responding" right after booting; that isn't our app.
adb("shell", "settings", "put", "global", "hide_error_dialogs", "1")
time.sleep(15)
if sdk >= 29:  # on Android 9 an early screen dump breaks the later ones
    tap("Wait", 3)
adb("logcat", "-c")
adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(8)
shot("1-home")
check("share button", tap("Share this screen"))
time.sleep(1); shot("2-share-menu")
if sdk >= 29:
    check("start sharing", tap("Start sharing (720p"))
else:  # uiautomator can't see dialogs on this image, so use the arrow keys like a TV remote
    adb("shell", "input", "keyevent", "20"); adb("shell", "input", "keyevent", "66")
time.sleep(5)
if http_req("/api/info")[0] != 200:   # consent dialog, if it wasn't skipped
    shot("2b-consent")
    tap("Start now", 6) or tap("Start", 6) or tap("START NOW", 3)
    time.sleep(5)
shot("3-sharing")
code, info = http_req("/api/info")
check("share server answers", code == 200, info)
pin = (re.search(r"PIN (\d+)", ui()) or [None, ""])[1]
check("PIN is 6 digits", len(pin) == 6)
check("stream refused without PIN", http_req("/live.mp4")[0] == 401)
check("stream refused with wrong PIN", http_req("/live.mp4", "x")[0] == 401)

# ---- manage / add-apps server (port 7882)
check("manage info answers", http_req("/api/info", port=7882)[0] == 200)
check("manage apps refused without PIN", http_req("/api/apps", port=7882)[0] == 401)
mcode, mbody = http_req("/api/apps", pin, port=7882)
check("manage apps with PIN lists apps", mcode == 200 and '"apps"' in mbody, mbody[:120])

# A tiny app with no code, to see the real install and uninstall prompts.
def dummy_apk():
    import glob
    root = os.environ["ANDROID_HOME"]
    tools = sorted(glob.glob(f"{root}/build-tools/*"))[-1]
    jar = sorted(glob.glob(f"{root}/platforms/android-*/android.jar"))[-1]
    open("dummy.xml", "w").write('<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.dummy" '
        'android:versionCode="1" android:versionName="1"><uses-sdk android:minSdkVersion="24" android:targetSdkVersion="34"/>'
        '<application android:label="Dummy" android:hasCode="false"/></manifest>')
    print(sh(f"{tools}/aapt2", "link", "-o", "dummy.apk", "--manifest", "dummy.xml", "-I", jar))
    print(sh("keytool", "-genkeypair", "-keystore", "d.jks", "-storepass", "dummy1", "-alias", "d", "-keyalg", "RSA", "-dname", "CN=d"))
    print(sh(f"{tools}/apksigner", "sign", "--ks", "d.jks", "--ks-pass", "pass:dummy1", "dummy.apk"))
    return open("dummy.apk", "rb").read()


def focus():
    return " ".join(re.findall(r"mCurrentFocus=.*|mFocusedApp=.*|m?[Rr]esumedActivity.*", adb("shell", "dumpsys", "window") + adb("shell", "dumpsys", "activity", "activities")))


def installed():
    return "com.example.dummy" in adb("shell", "pm", "list", "packages", "com.example.dummy")


apk = dummy_apk()
adb("shell", "appops", "set", PKG, "REQUEST_INSTALL_PACKAGES", "deny")
c, b = http_req("/api/install?name=dummy.apk", pin, "POST", port=7882, body=apk)
check("explains when installs aren't allowed yet", c == 409 and "allow VseeCast" in b, b)
time.sleep(4); shot("0-allow-installs")
adb("shell", "appops", "set", PKG, "REQUEST_INSTALL_PACKAGES", "allow")
adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(5)
c, b = http_req("/api/install?name=dummy.apk", pin, "POST", port=7882, body=apk)
check("install accepted", c == 200, b)
time.sleep(6); shot("0-install-prompt")
check("install prompt is on screen", "packageinstaller" in focus().lower(), focus()[:200])
if sdk >= 29:
    tap("Install", 10) or tap("INSTALL", 5)
    time.sleep(8); check("app installed after confirming", installed())
else:
    adb("install", "dummy.apk")
adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(5)
c, b = http_req("/api/uninstall?pkg=com.example.dummy", pin, "POST", port=7882)
check("uninstall accepted", c == 200, b)
time.sleep(5); shot("0-uninstall-prompt")
check("uninstall prompt is on screen", "uninstall" in focus().lower(), focus()[:200])
if sdk >= 29:
    tap("OK", 10) or tap("Uninstall", 5)
    time.sleep(6); check("app removed after confirming", not installed())
adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(5)
print("  VseeCast log:", http_req("/api/log", pin, port=7882)[1][-900:])
check("manage install needs POST", http_req("/api/install", pin, port=7882)[0] == 405)

_, st = record("still-screen", pin, 8)
check("still screen has video", int(st.get("video", {}).get("nb_read_frames", 0)) > 30, st.get("video", {}).get("nb_read_frames"))

print(http_req("/play?url=http%3A%2F%2F10.0.2.2%3A8000%2Ftone.mp4", port=7878))
for _ in range(20):
    time.sleep(2)
    if '"playing"' in http_req("/info", port=7878)[1]:
        break
print(http_req("/info", port=7878))
p, st = record("moving-video", pin, 12)
check("moving video", int(st.get("video", {}).get("nb_read_frames", 0)) > 8, st.get("video", {}).get("nb_read_frames"))
home_colour = colour(f"{OUT}/still-screen.mp4")
check("picture follows the screen", colour(p) > home_colour + 20, f"{home_colour:.0f} -> {colour(p):.0f}")
if sdk >= 29:
    m = re.search(r"max_volume: (-?[\d.]+)", sh("ffmpeg", "-i", p, "-af", "volumedetect", "-vn", "-f", "null", "-"))
    check("sound is captured", bool(m) and float(m[1]) > -50, m and m[1])
else:
    check("no sound track before Android 10", "audio" not in st)
print("  streams:", {k: v.get("nb_read_frames") for k, v in st.items()})
print("  app log:", *adb("logcat", "-d", "-s", "VseeCast:I", "AudioRecord:W", "AudioFlinger:W").splitlines()[-25:], sep="\n    ", flush=True)
err = sh("ffmpeg", "-v", "error", "-i", p, "-f", "null", "-")
err = "\n".join(l for l in err.splitlines() if "to muxer" not in l and "Last message repeated" not in l)  # ffmpeg's own output rounding
check("stream decodes without errors", not err.strip(), err[:200])

for k in ("back", "home", "volup", "playpause") + (("down", "right", "ok") if sdk >= 33 else ()):
    code, body = http_req(f"/api/key?k={k}", pin, "POST")
    check(f"remote button {k}", code == 200, body)
    time.sleep(2 if k != "home" else 4)
    if k == "home":
        top = adb("shell", "dumpsys", "activity", "activities")
        m = re.search(r"m?[Rr]esumed\w*:? ?.*", top)
        check("Home left the app", bool(m) and PKG not in m[0], m and m[0][:120])
        _, st = record("after-home", pin, 6)
        check("still sharing behind other apps", int(st.get("video", {}).get("nb_read_frames", 0)) > 20)
# ---- taught channel, timer and recording
def post(path, obj):
    c, b = http_req(path, pin, "POST", body=json.dumps(obj).encode())
    return c, json.loads(b or "{}")


def resumed():
    m = re.search(r"m?[Rr]esumedActivity\w*:? ?.*", adb("shell", "dumpsys", "activity", "activities"))
    return m[0] if m else ""


apps = json.loads(http_req("/api/plan/apps", pin)[1])
check("lists the TV apps", len(apps) > 0, [a["name"] for a in apps][:8])
app = next((a for a in apps if "setting" in a["name"].lower()), apps[0])
code, st = post("/api/plan/channel", {"name": "Test 1", "app": app["id"], "appName": app["name"], "steps": [{"k": "volup", "wait": 500}]})
check("save channel", code == 200, st.get("error", ""))
now = time.localtime(st["now"] / 1000 + st["zoneOffset"] * 60 - time.localtime().tm_gmtoff)
hm = lambda m: "%02d:%02d" % divmod((now.tm_hour * 60 + now.tm_min + m) % 1440, 60)
check("timer in the past is refused", post("/api/plan/timer", {"start": "10:00", "stop": "10:05", "date": "2020-01-01"})[0] == 409)
code, st = post("/api/plan/timer", {"channel": st["channels"][0]["id"], "title": "CI show", "start": hm(0), "stop": hm(5),
                                    "date": time.strftime("%Y-%m-%d", now)})
check("save timer", code == 200, st.get("error", ""))
import shutil
sys.path.insert(0, "sender")
import vseecast_sender as sender
rec = sender.Recorder(shutil.which("ffmpeg"), lambda: ("127.0.0.1", pin, os.path.abspath(OUT)), lambda m: print("  sender:", m, flush=True))
rec.start()
for _ in range(45):
    time.sleep(1)
    if rec.job:
        break
check("timer starts the recording by itself", rec.job is not None)
top = resumed()
check("timer opened the channel's app", app["id"].split(".")[1] in top and PKG not in top, f"{app['id']} / {top[:120]}")
time.sleep(12)
post("/api/plan/record", {"on": False}); time.sleep(5); rec.stop()
saved = [n for n in os.listdir(OUT) if n.startswith("CI show") and n.endswith(".mp4")]
check("recording saved on the PC", len(saved) == 1, saved)

http_req("/api/key?k=home", pin, "POST"); time.sleep(5)  # leave the settings app before tapping
check("tap", http_req("/api/tap?x=0.5&y=0.5", pin, "POST")[0] == 200)

adb("logcat", "-c")
if sdk >= 29:
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(6)
    check("open viewer", tap("Watch my vSeeBox"))
    time.sleep(5); x = ui()
    if "PIN shown" not in x:
        check("not-found message", tap("Enter address") or tap("ENTER ADDRESS", 5))
        time.sleep(2); adb("shell", "input", "text", "127.0.0.1"); adb("shell", "input", "keyevent", "66"); time.sleep(5)
    shot("4-pin"); adb("shell", "input", "text", pin); adb("shell", "input", "keyevent", "66")
else:
    print(adb("shell", "am", "start", "-n", f"{PKG}/.ViewerActivity", "--es", "host", "127.0.0.1", "--es", "pin", pin))
time.sleep(12); shot("5-viewer")
check("viewer shows the stream", "viewer: first frame" in adb("logcat", "-d", "-s", "VseeCast"))
adb("shell", "input", "keyevent", "82"); time.sleep(2); shot("6-viewer-remote")

if sdk >= 29 and tap("Channels and timers", 20):
    time.sleep(12); shot("7-recordings")
if sdk >= 29:
    adb("shell", "am", "start", "-n", f"{PKG}/.MainActivity"); time.sleep(5)
    if tap("Sharing options") and tap("ADB debugging"):
        time.sleep(3); shot("8-adb")
        check("ADB screen shows the status", "USB debugging: on" in ui())
        check("opens Developer options", tap("Developer options", 8, True) or tap("DEVELOPER OPTIONS", 3, True))
        time.sleep(4); check("Developer options is on screen", "settings" in resumed().lower(), resumed()[:120])
    else:
        check("ADB menu item", False)
shots = sorted(f for f in os.listdir(OUT) if f.endswith(".png") and os.path.getsize(f"{OUT}/{f}"))
if shots:  # small contact sheet in the log, for a quick look without downloading
    args = [x for f in shots for x in ("-i", f"{OUT}/{f}")]
    n = len(shots)
    graph = "".join(f"[{i}]scale=640:360:force_original_aspect_ratio=decrease,pad=640:360,setsar=1,format=yuv420p[a{i}];" for i in range(n))
    graph += "".join(f"[a{i}]" for i in range(n)) + (f"concat=n={n},tile=3x{(n + 2) // 3}" if n > 1 else "null")
    print(sh("ffmpeg", "-y", "-v", "error", *args, "-filter_complex", graph, "-q:v", "6", "-frames:v", "1", "sheet.jpg"))
    import base64
    print("SHOTS " + " ".join(shots))
    b = base64.b64encode(open("sheet.jpg", "rb").read()).decode()
    for i in range(0, len(b), 4000):
        print("SHEET " + b[i:i + 4000])

log = adb("logcat", "-d", "-b", "main,crash")
open(f"{OUT}/logcat.txt", "w").write(log)
check("no crashes", "FATAL EXCEPTION" not in log)
adb("shell", "am", "force-stop", PKG)
print("FAILED: " + ", ".join(failures) if failures else "ALL PASSED")
sys.exit(1 if failures else 0)
