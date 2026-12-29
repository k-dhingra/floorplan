"""Drives the debug app on an emulator by what is visible on screen."""
import json, os, re, subprocess, time, urllib.request
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).parent.parent
ADB = os.path.join(os.environ["LOCALAPPDATA"], "Android/Sdk/platform-tools/adb.exe")
APP = "app.floorplan.debug"
SHOTS = ROOT / "artifacts" / "shots"


def adb(*args, serial="emulator-5580", raw=False):
    r = subprocess.run([ADB, "-s", serial, *args], capture_output=True, timeout=60)
    return r.stdout if raw else r.stdout.decode("utf-8", "replace")


def cloud(path):
    with urllib.request.urlopen("http://127.0.0.1:8009/" + path, timeout=10) as r: return json.load(r)


def sent(name=None, did=None, since=0):
    return [e for e in cloud("log") if e["at"] >= since and (name is None or e["name"] == name) and (did is None or e["did"] == did)]


class Node:
    def __init__(self, e):
        self.e = e
        self.text = e.get("text") or ""
        self.desc = e.get("content-desc") or ""
        self.box = tuple(map(int, re.findall(r"\d+", e.get("bounds"))))
        self.on = e.get("checked") == "true" or e.get("selected") == "true"
        self.enabled = e.get("enabled") == "true"

    @property
    def middle(self): return (self.box[0] + self.box[2]) // 2, (self.box[1] + self.box[3]) // 2


def screen():
    for _ in range(6):
        adb("shell", "uiautomator", "dump", "/sdcard/ui.xml")
        text = adb("exec-out", "cat", "/sdcard/ui.xml")
        if "<hierarchy" in text:
            try: return [Node(e) for e in ET.fromstring(text[text.index("<?xml"):]).iter("node")]
            except ET.ParseError: pass
        time.sleep(.5)
    raise AssertionError("no screen")


def words(): return [t for n in screen() for t in (n.text, n.desc) if t]


def find(label, nodes=None, exact=True):
    for n in nodes or screen():
        if any((t == label) if exact else (label in t) for t in (n.text, n.desc) if t): return n


def wait(label, seconds=15, exact=False):
    end = time.time() + seconds
    while time.time() < end:
        n = find(label, exact=exact)
        if n: return n
        time.sleep(.4)
    raise AssertionError(f"'{label}' never appeared. On screen: {words()}")


def gone(label, seconds=15):
    end = time.time() + seconds
    while time.time() < end:
        if not find(label, exact=False): return
        time.sleep(.4)
    raise AssertionError(f"'{label}' is still on screen")


def until(check, what, seconds=15):
    end = time.time() + seconds
    while time.time() < end:
        r = check()
        if r: return r
        time.sleep(.3)
    raise AssertionError(what)


def tap_at(x, y): adb("shell", "input", "tap", str(int(x)), str(int(y)))
def swipe(x1, y1, x2, y2, ms=300): adb("shell", "input", "swipe", *map(lambda v: str(int(v)), (x1, y1, x2, y2, ms)))


def pinch(x, y, start=90, end=500, steps=14):
    """Two fingers moving apart (or together) on the emulator's touch screen. Needs adb root."""
    adb("root"); time.sleep(2); adb("wait-for-device")
    adb("shell", "settings", "put", "secure", "stylus_handwriting_enabled", "0")  # Otherwise the keyboard opens a stylus lesson next.
    w, h = 1080, 2400; out = []
    def put(slot, px): out.extend([(3, 47, slot), (3, 53, int(px * 32767 / w)), (3, 54, int(y * 32767 / h)), (3, 58, 1024), (3, 48, 100)])
    for n, px in ((0, x - start), (1, x + start)): out.extend([(3, 47, n), (3, 57, 70 + n)]); put(n, px)
    out.append((1, 330, 1)); out.append((0, 0, 0))
    for i in range(1, steps + 1): d = start + (end - start) * i / steps; put(0, x - d); put(1, x + d); out.append((0, 0, 0))
    for n in (0, 1): out.extend([(3, 47, n), (3, 57, 4294967295)])
    out.extend([(1, 330, 0), (0, 0, 0)])
    adb("shell", ";".join(f"sendevent /dev/input/event2 {a} {b} {c}" for a, b, c in out)); time.sleep(1.2)


def tap(label, exact=True, seconds=15):
    n = wait(label, seconds, exact)
    tap_at(*n.middle); time.sleep(.5)
    return n


def reach(label, exact=True, up=False):
    """Scrolls a long page until the label is fully clear of the edges."""
    last = None
    for _ in range(22):
        nodes = screen(); n = find(label, nodes, exact)
        if n and 260 < n.middle[1] < 2250: return n
        now = [(x.text, x.box) for x in nodes if x.text]
        if now == last: break
        last = now
        swipe(540, 700 if up else 1700, 540, 1700 if up else 700, 350); time.sleep(.5)
    raise AssertionError(f"'{label}' not on this page: {words()}")


def type_in(text): adb("shell", "input", "text", text.replace(" ", "%s")); time.sleep(.3)
def back(): adb("shell", "input", "keyevent", "4"); time.sleep(.6)


def shot(name):
    SHOTS.mkdir(parents=True, exist_ok=True)
    (SHOTS / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", raw=True))


def robot_hotspot():
    """Sends the robot's real setup address to the fake one, so Android's own network rules are tested too."""
    adb("root"); time.sleep(3); adb("wait-for-device")
    rule = ("OUTPUT", "-p", "tcp", "-d", "192.168.0.1", "--dport", "8888", "-j", "DNAT", "--to-destination", "10.0.2.2:8010")
    adb("shell", "iptables", "-t", "nat", "-D", *rule); adb("shell", "iptables", "-t", "nat", "-A", *rule)


def choose_network():
    """Answers Android's own Wi-Fi picker."""
    for _ in range(20):
        nodes = screen(); n = find("AndroidWifi", nodes) or next((x for x in nodes if x.text == "Connect" and x.enabled), None)
        if n: tap_at(*n.middle)
        elif not find("Cancel", nodes) and find("Adding it to your account", nodes) or find("Robot name", nodes): return
        time.sleep(1)


def launch(clear=False, to_map=True, robot="T20 Omni"):
    if clear: adb("shell", "pm", "clear", APP)
    adb("shell", "am", "force-stop", APP)
    adb("shell", "pm", "grant", APP, "android.permission.POST_NOTIFICATIONS")
    adb("shell", "am", "start", "-W", "-n", f"{APP}/app.floorplan.MainActivity"); time.sleep(1)
    if clear or not to_map: return
    end = time.time() + 60
    while time.time() < end:
        nodes = screen()
        if find("Open " + robot, nodes): return open_map(robot)
        if find("Sign in", nodes): return
        time.sleep(.5)


def open_map(robot="T20 Omni"):
    """Touches the robot's room on its name, clear of the buttons in it."""
    wait("Open " + robot, 30, True)
    for _ in range(5):
        nodes = screen(); name = find(robot, nodes); room = find("Open " + robot, nodes)
        if name and 250 < name.middle[1] < 2250: break
        # The room is cut off at the top or at the bottom.
        if room and room.box[1] < 900: swipe(540, 700, 540, 1200)
        else: swipe(540, 1700, 540, 1100)
        time.sleep(.8)
    tap_at(*name.middle); wait(robot + " settings", 30, True); time.sleep(.6)


def app_settings(): tap("Settings"); wait("Add a profile"); time.sleep(.4)


def sign_in(email="test@example.com", robot="T20 Omni"):
    tap("Email"); type_in(email)
    adb("shell", "input", "keyevent", "61"); type_in("robots"); back()
    tap("Sign in")
    wait("Check your email")
    tap("Code"); type_in("123456"); back()
    tap("Verify code")
    if robot: wait("Add a robot", 30); open_map(robot)
