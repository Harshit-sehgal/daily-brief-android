"""Drives the built Expo release app on an emulator. python3 phone.py <base.apk> <new.apk> <outdir>"""
import json, os, re, statistics, subprocess, sys, time, urllib.request, xml.etree.ElementTree as ET
import numpy as np
from PIL import Image

BASE, NEW, OUT = sys.argv[1:4]
PKG = "com.anonymous.mobile"
LINK = "http://127.0.0.1:8090"
os.makedirs(OUT, exist_ok=True)
fails = []
N = int(os.environ.get("N", "10"))


def adb(*a, raw=False, timeout=90):
    try:
        p = subprocess.run(["adb", *a], capture_output=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return b"" if raw else ""
    return p.stdout if raw else (p.stdout + p.stderr).decode(errors="replace")


def sh(cmd, **k):
    return adb("shell", cmd, **k)


def link(**k):
    q = "&".join(f"{a}={b}" for a, b in k.items())
    return json.load(urllib.request.urlopen(f"{LINK}/__link?{q}", timeout=10))


def api(method, path, body=None):
    r = urllib.request.Request("http://127.0.0.1:8091" + path, method=method, data=None if body is None else json.dumps(body).encode())
    r.add_header("Authorization", link()["token"])
    r.add_header("Content-Type", "application/json")
    return json.load(urllib.request.urlopen(r, timeout=30))


def say(*a):
    print("PHONE", *a, flush=True)


def shot(name):
    open(f"{OUT}/{name}.png", "wb").write(adb("exec-out", "screencap", "-p", raw=True))


def frame():
    b = adb("exec-out", "screencap", raw=True, timeout=20)
    w, h = np.frombuffer(b[:8], "<u4") if len(b) > 16 else (0, 0)
    if not w:
        return None
    return np.frombuffer(b[len(b) - w * h * 4:], np.uint8).reshape(h, w, 4)[:, :, :3].astype(np.int16)


def nodes():
    for _ in range(6):
        sh("rm -f /sdcard/u.xml; uiautomator dump /sdcard/u.xml", timeout=40)
        x = adb("exec-out", "cat", "/sdcard/u.xml", raw=True).decode(errors="replace")
        if x.startswith("<?xml"):
            try:
                return [n.attrib for n in ET.fromstring(x).iter("node")]
            except ET.ParseError:
                pass
        time.sleep(0.5)
    return []


def text_of(n):
    return ((n.get("text") or "") + " " + (n.get("content-desc") or "")).strip()


def find(pattern, wait=20):
    end = time.time() + wait
    while True:
        ns = nodes()
        for n in ns:
            if re.search(pattern, text_of(n), re.I):
                return n
        # An "isn't responding" box from the emulator's own system is not ours to answer for.
        for n in ns:
            if re.fullmatch(r"\s*(Wait|Close app|While using the app|Allow)\s*", text_of(n)):
                say("SYSTEM DIALOG", [text_of(m) for m in ns][:6]); tap_node(n)
        if time.time() > end:
            return None


def tap_node(n):
    l, t, r, b = map(int, re.findall(r"\d+", n["bounds"]))
    sh(f"input tap {(l + r) // 2} {(t + b) // 2}")


def tap(pattern, wait=20):
    n = find(pattern, wait)
    if n is None:
        return False
    tap_node(n)
    return True


def scroll_to(pattern, tries=8):
    for _ in range(tries):
        n = find(pattern, 0)
        if n is not None:
            l, t, r, b = map(int, re.findall(r"\d+", n["bounds"]))
            if b - t > 5 and b < 880:
                return n
        sh("input swipe 240 650 240 300 300")
        time.sleep(0.8)
    return None


def check(name, ok, extra=""):
    say("OK  " if ok else "FAIL", name, extra)
    if not ok:
        fails.append(name)
        shot("fail-" + re.sub(r"\W+", "-", name)[:60])
        say("   on screen:", [t for t in (text_of(n).strip() for n in nodes()) if t][:70])


def stop():
    sh(f"am force-stop {PKG}")


def start(path=None):
    if path:
        sh(f"am start -n {PKG}/.MainActivity -a android.intent.action.VIEW -d mobile:///{path}")
    else:
        sh(f"am start -n {PKG}/.MainActivity -a android.intent.action.MAIN -c android.intent.category.LAUNCHER")


def install(apk):
    out = adb("install", "-r", "-d", apk, timeout=240)
    if "Success" not in out:
        adb("push", apk, "/data/local/tmp/a.apk", timeout=240)
        out = sh("pm install -r -d /data/local/tmp/a.apk", timeout=240)
    sh(f"pm grant {PKG} android.permission.POST_NOTIFICATIONS")
    return "Success" in out


def crashes():
    log = adb("logcat", "-d", "-v", "brief", raw=True).decode(errors="replace")
    return [l for l in log.splitlines() if re.search(r"FATAL EXCEPTION: |ANR in com.anonymous|ReactNativeJS.*(Error|Unhandled)", l)]


def crash_text():
    log = adb("logcat", "-d", "-v", "brief", raw=True).decode(errors="replace").splitlines()
    for i, l in enumerate(log):
        if "FATAL EXCEPTION: " in l:
            for m in [m for m in log[i:i + 80] if "AndroidRuntime" in m][:22]:
                say("   crash:", m[:200])
            pid = re.search(r"\(\s*(\d+)\)", l).group(1)
            for m in [m for m in log if f"Start proc {pid}:" in m]: say("   crash of:", m[:200])


def preview():
    """Planning with no server, in main's app and in the new one."""
    for v, apk in (("main", BASE), ("new", NEW)):
        adb("logcat", "-c"); adb("uninstall", PKG); link(mode="ok", rtt=0, kbps=0, cut=1); install(apk); start(); tap(r"Try the demo", 60); find(r"How the day divides", 40)
        pid = next(p["id"] for p in api("GET", "/v1/projects") if p.get("isDefault")); b = api("GET", f"/v1/projects/{pid}")
        for i in range(2):
            api("POST", f"/v1/projects/{pid}/tasks", {"id": f"sized{i}", "boardId": pid, "columnId": b["stages"][0]["id"], "title": f"Sized work {i}", "rank": i, "effortMinutes": 60})
        stop(); start("planner"); find(r"Sized work", 30); time.sleep(3)
        link(mode="dead", cut=1)
        for path in ("same visit", "opened offline"):
            if path == "opened offline":
                stop(); start("planner"); find(r"Sized work", 30); time.sleep(4)
            n = scroll_to(r"^Plan my week|^Replan my week")
            t = time.monotonic(); n is not None and tap_node(n)
            got = scroll_to(r"Offline preview|Dismiss preview", 5)
            say("PREVIEW", v, path, "shown" if got is not None else "MISSING", round(time.monotonic() - t, 1), [t for t in (text_of(n) for n in nodes()) if t][-16:])
        say("PREVIEW", v, "crashes", crashes()); crash_text()


def add_words(words):
    n = scroll_to(r"Add a task")
    if n is None:
        return False
    tap_node(n); time.sleep(0.7)
    sh("input text '" + words.replace(" ", "%s") + "'")
    time.sleep(0.5)
    sh("input keyevent 66")
    return True


def titles():
    return [t["title"] for t in api("GET", "/v1/tasks")]


def flows():
    adb("logcat", "-c")
    link(mode="ok", rtt=0, kbps=0)
    adb("uninstall", PKG)
    check("install main's app", install(BASE))
    start()
    check("main: login screen", tap(r"Try the demo", 60))
    check("main: Today after sign-up", find(r"How the day divides", 40) is not None)
    shot("main-today")
    t = [p for p in api("GET", "/v1/projects")]
    pid = next((p["id"] for p in t if p.get("isDefault")), t[0]["id"])
    stop(); start("planner")
    check("main: planner opens", find(r"Plan my week|Updating|No tasks yet", 40) is not None)
    stop()

    check("update to the new app", install(NEW))
    start()
    check("new: still signed in after the update", find(r"How the day divides", 40) is not None)
    shot("new-today")
    check("new: planner tab", tap(r"Planner"))
    check("new: planner drawn", scroll_to(r"Add a task") is not None)
    b = api("GET", f"/v1/projects/{pid}")
    for i in range(3):
        api("POST", f"/v1/projects/{pid}/tasks", {"id": f"sized{i}", "boardId": pid, "columnId": b["stages"][0]["id"], "title": f"Sized work {i}", "rank": i, "effortMinutes": 60})
    for w in ("Write the report", "Call the bank"):
        add_words(w)
        for _ in range(20):
            if w in titles(): break
            time.sleep(0.5)
    check("new: two tasks added reach the server", {"Write the report", "Call the bank"} <= set(titles()), str(titles()))
    check("new: and are on the page", find(r"Call the bank", 10) is not None)
    n = scroll_to(r"^Plan my week|^Replan my week"); n is not None and tap_node(n)
    check("new: plan gives a proposal", scroll_to(r"^Apply") is not None)
    shot("new-proposal")
    n = scroll_to(r"^Apply"); n is not None and tap_node(n)
    check("new: applied", scroll_to(r"Undo last apply") is not None)
    check("new: blocks on the server", len(api("GET", "/v1/plan-blocks")) > 0)
    n = scroll_to(r"Undo last apply"); n is not None and tap_node(n)
    time.sleep(3)
    check("new: undo takes them off", len(api("GET", "/v1/plan-blocks")) == 0)

    # A silent link: open, read, write.
    stop(); link(mode="silent", cut=1); start()
    check("silent: Today opens on the kept page", find(r"How the day divides", 15) is not None)
    shot("silent-today")
    tap(r"Planner")
    check("silent: planner shows the kept tasks", find(r"Write the report", 15) is not None)
    shot("silent-planner")
    add_words("From the lift")
    check("silent: the added task shows at once", find(r"From the lift", 10) is not None)
    check("silent: after a minute it says so and gives the words back", find(r"may or may not be saved", 100) is not None or scroll_to(r"may or may not be saved") is not None)
    shot("silent-add-unanswered")
    check("silent: nothing reached the server", "From the lift" not in titles())
    link(mode="ok", cut=1)
    n = scroll_to(r"^\s*Add\s*$") ; n is not None and tap_node(n)
    time.sleep(5)
    check("back: the same words add one copy", titles().count("From the lift") == 1, str(titles()))
    # The reply is lost: the server has it, the phone does not know.
    link(mode="lost")
    add_words("Reply lost"); time.sleep(3)
    check("lost reply: the server has it", titles().count("Reply lost") == 1)
    stop(); link(mode="ok", cut=1); start("planner")
    check("lost reply, app killed: it is there on the next open", find(r"Reply lost", 20) is not None)
    check("and once", titles().count("Reply lost") == 1)

    # No network at all.
    stop(); sh("svc wifi disable; svc data disable"); time.sleep(3)
    if "Active default network: none" not in sh("dumpsys connectivity | head -40"):
        say("this image keeps its network; the link refuses instead"); link(mode="dead", cut=1)
    start()
    check("no network: Today opens", find(r"How the day divides", 20) is not None)
    check("no network: says offline", find(r"Offline", 30) is not None)
    shot("offline-today")
    tap(r"Planner"); check("no network: planner opens", find(r"Write the report", 15) is not None)
    check("no network: planner says so", scroll_to(r"Offline . showing saved") is not None or find(r"Offline", 20) is not None)
    n = scroll_to(r"^Plan my week|^Replan my week"); n is not None and tap_node(n)
    check("no network: a local preview without Apply", scroll_to(r"Offline preview|Dismiss preview") is not None)
    shot("offline-preview")
    sh("svc wifi enable; svc data enable"); link(mode="ok", cut=1); time.sleep(8)

    # Killed while pages are being written, twenty times, then opened with no server.
    for i in range(20):
        stop(); start("planner" if i % 2 else None); time.sleep(0.8 + i * 0.12)
    stop(); link(mode="dead", cut=1); start("planner")
    check("killed 20 times mid-load: planner still opens on kept pages", find(r"Write the report", 20) is not None)
    stop(); start(); check("and Today", find(r"How the day divides", 20) is not None)

    # Damaged and full-of-junk pages on disk (needs a rooted image).
    adb("root"); time.sleep(3); adb("wait-for-device")
    d = f"/data/data/{PKG}/files/dailybrief-cache"
    ls = sh(f"ls {d}")
    say("kept files", ls.split())
    if "json" in ls or "today" in ls:
        stop(); sh(f"for f in {d}/*; do echo '{{half' > $f; done"); link(mode="ok", cut=1); start("planner")
        check("damaged pages: opens from the server", find(r"Write the report", 25) is not None)
        stop(); sh(f"rm -rf {d}; touch {d}"); start("planner")
        check("folder is a file: opens from the server", find(r"Write the report", 25) is not None)
        stop(); sh(f"rm -f {d}"); start("planner"); find(r"Write the report", 25)

    # Back and forth while loading, then leaving with the home key.
    link(rtt=700)
    stop(); start()
    for _ in range(4):
        tap(r"Planner", 10); tap(r"Today", 10)
    sh("input keyevent 3"); time.sleep(1); start()
    check("to and fro on a slow link: Today", find(r"How the day divides", 20) is not None)
    link(rtt=0)

    # Signing out on a silent link.
    tap(r"Settings"); link(mode="silent", cut=1)
    n = scroll_to(r"Sign out"); n is not None and tap_node(n)
    check("sign out on a silent link", find(r"Try the demo", 15) is not None)
    say("files after sign-out", sh(f"ls {d}").split())
    stop(); start()
    check("reopened: still signed out", find(r"Try the demo", 20) is not None)
    link(mode="ok", cut=1)
    tap(r"Try the demo")
    check("signed in again: Today", find(r"How the day divides", 30) is not None)
    c = crashes(); crash_text()
    check("no crash or JS error in the log", not c, str(c[:6]))


def opening(path, ref, limit):
    """ms from the tap until the page's body looks as it does when finished; None if never."""
    stop(); time.sleep(0.7)
    t = time.monotonic(); start(path)
    while time.monotonic() - t < limit:
        at = time.monotonic(); f = frame()
        if f is not None and f.shape == ref.shape and differs(f, ref) < 0.01:
            return round((at - t) * 1000), f
    return None, f


def body(f):
    h = f.shape[0]
    return f[int(h * 0.22):int(h * 0.88)]


def differs(a, b):
    return float((np.abs(body(a) - body(b)).max(axis=2) > 48).mean())


def save(f, name):
    Image.fromarray(f.astype(np.uint8)).save(f"{OUT}/{name}.png")


def timing():
    link(mode="ok", rtt=0, kbps=0, cut=1)
    ps = api("GET", "/v1/projects"); pid = next((p["id"] for p in ps if p.get("isDefault")), ps[0]["id"])
    board = api("GET", f"/v1/projects/{pid}")
    for i in range(100):
        api("POST", f"/v1/projects/{pid}/tasks", {"id": f"seed{i}", "boardId": pid, "columnId": board["stages"][i % 3 % len(board["stages"])]["id"], "title": f"Prepare the figures for client {i}", "rank": i, "effortMinutes": 60})
    pages = {"today": (None, r"How the day divides"), "planner": ("planner", r"figures for client")}
    links = {"good (60 ms)": dict(rtt=60, kbps=0), "slow 3G (2 s, 400 kbps)": dict(rtt=2000, kbps=400), "silent": dict(mode="silent")}
    refs, res = {}, {}
    for name, (path, words) in pages.items():
        for v, apk in (("main", BASE), ("new", NEW)):
            install(apk); link(mode="ok", rtt=0, kbps=0, cut=1); stop(); start(path); find(words, 40); time.sleep(4)
            refs[name, v] = frame(); save(refs[name, v], f"ref-{name}-{v}")
    for rnd in range(2):
        for v, apk in (("main", BASE), ("new", NEW)):
            install(apk); link(mode="ok", rtt=0, kbps=0, cut=1)
            for path, words in pages.values():
                stop(); start(path); find(words, 40); time.sleep(3)
            for ln, l in links.items():
                for name, (path, _) in pages.items():
                    silent = "mode" in l
                    n = 2 if silent and v == "main" else N // 2
                    if silent and v == "main" and rnd: continue
                    for i in range(n):
                        link(mode="ok", cut=1); link(**{"rtt": 0, "kbps": 0, **l})
                        ms, f = opening(path, refs[name, v], 30)
                        res.setdefault((name, ln, v), []).append(ms)
                        if i == 0 and rnd == 0: save(f, f"open-{name}-{ln.split()[0]}-{v}")
                    link(mode="ok", rtt=0, kbps=0, cut=1)
    for k in sorted(res):
        got = [x for x in res[k] if x is not None]
        say("TIME", " | ".join(k), "n", len(res[k]), "never in 30 s:", len(res[k]) - len(got),
            f"median {statistics.median(got)} [{min(got)}-{max(got)}]" if got else "", res[k])


sh("wm size 480x960; wm density 200; settings put global window_animation_scale 0; settings put global transition_animation_scale 0; svc power stayon true; input keyevent 82")
say("android", sh("getprop ro.build.version.sdk").strip())
for part in (flows,):
    try:
        part()
    except Exception as e:  # one part failing must not hide the other's numbers
        import traceback; traceback.print_exc(); fails.append(f"{part.__name__}: {e}"); shot("crash-" + part.__name__)
open(f"{OUT}/logcat.txt", "w").write(adb("logcat", "-d", raw=True).decode(errors="replace"))
say("FAILS", len(fails), fails)
sys.exit(1 if fails else 0)
