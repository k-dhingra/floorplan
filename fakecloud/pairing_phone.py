"""Joins a real (emulated) Wi-Fi network through Android's own dialog, with and without a VPN in the way.

    python fakecloud/pairing_phone.py [serial] [part of a case name] [how many times]

Needs fakecloud/server.py running, the app built with -PfakeCloud=127.0.0.1, and fakevpn installed. On Android 17 it also covers
the local network permission. The fake robot answers at its real address, 192.168.0.1.
"""
import sys
import phone
from phone import *

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5580"
real = phone.adb
def adb(*a, raw=False, **_): return real(*a, serial=SERIAL, raw=raw)
phone.adb = adb
VPN = "app.floorplan.fakevpn"
LOCAL = "android.permission.ACCESS_LOCAL_NETWORK"
SDK = int(adb("shell", "getprop", "ro.build.version.sdk"))
cases = []
def case(f): cases.append(f); return f


def vpn(on, exclude=None):
    adb("shell", "appops", "set", VPN, "ACTIVATE_VPN", "allow")
    extras = [] if on else ["--ez", "stop", "true"]
    if exclude: extras += ["--es", "exclude", exclude]
    adb("shell", "am", "start", "-W", "-n", f"{VPN}/.Start", *extras)
    until(lambda: ("tun0" in adb("shell", "ip", "-4", "addr")) == on, "VPN did not switch"); time.sleep(1)


def permission(state):
    if SDK < 37: return
    adb("shell", "pm", "grant" if state else "revoke", APP, LOCAL)
    if not state: adb("shell", "pm", "clear-permission-flags", APP, LOCAL, "user-set", "user-fixed")


def to_reset_page():
    """The page with the Connect to robot button."""
    launch(to_map=False); wait("Open T20 Omni", 40)
    for _ in range(6):
        if find("Add a robot"): break
        swipe(540, 1700, 540, 700); time.sleep(.6)
    tap("Add a robot"); wait("Which Wi-Fi")
    tap("Wi-Fi name"); type_in("Home"); adb("shell", "input", "keyevent", "61"); type_in("correct-horse"); back(); tap("Next")


def press_connect(seconds=130):
    """Answers Android's own dialog if it shows, then returns the words on the page pairing ends on."""
    tap("Connect to robot"); return finish(seconds)


def finish(seconds=130):
    end = time.time() + seconds
    while time.time() < end:
        nodes = screen()
        n = next((x for x in nodes if x.text == "Connect" and x.enabled), None) or next((x for x in nodes if x.text == "AndroidWifi"), None)
        if find("Something came up", nodes, exact=False): tap("OK")  # Only here: the emulator is already on the "robot's" network
        elif n: tap_at(*n.middle)
        elif find("Robot name", nodes) or find("Try again", nodes): return " / ".join(x.text for x in nodes if x.text)
        time.sleep(1)
    raise AssertionError(f"pairing never ended: {words()}")


def pair():
    n = len(sent("SetApConfig")); end = press_connect()
    assert "Robot name" in end and len(sent("SetApConfig")) == n + 1, end
    assert "NetworkRequestDialog" not in adb("shell", "dumpsys", "activity", "activities"), "Android's picker is still open"


@case
def pairs_over_a_joined_network():
    vpn(False); permission(True); to_reset_page(); pair(); shot("pair-joined")


@case
def vpn_is_caught_before_the_robot_is_reset():
    vpn(True); permission(True)
    try: to_reset_page()
    except AssertionError: pass
    wait("Your VPN is blocking"); shot("pair-vpn"); assert not sent("SetApConfig")
    tap("Try again"); time.sleep(2); wait("Your VPN is blocking"); vpn(False); adb("shell", "am", "start", "-n", f"{APP}/app.floorplan.MainActivity")
    tap("Try again"); wait("Connect to robot"); pair()


@case
def vpn_turned_on_later_is_named():
    vpn(False); permission(True); to_reset_page(); vpn(True); adb("shell", "am", "start", "-n", f"{APP}/app.floorplan.MainActivity")
    end = press_connect(); assert "Your VPN is blocking" in end and not sent("SetApConfig"), end


@case
def vpn_that_excludes_the_app_is_fine():
    vpn(True, exclude=APP); permission(True); to_reset_page(); pair()


@case
def asks_for_the_local_network_and_pairs():
    if SDK < 37: return
    vpn(False); permission(False); to_reset_page(); shot("pair-before-permission"); tap("Connect to robot"); n = wait("Allow", 10, exact=True); shot("pair-permission"); tap_at(*n.middle); time.sleep(1)
    end = finish(); assert "Robot name" in end and len(sent("SetApConfig")) == 1, end


@case
def refusing_the_local_network_is_explained():
    if SDK < 37: return
    vpn(False); permission(False); to_reset_page(); tap("Connect to robot"); tap_at(*wait("Don", 10).middle)
    wait("isn't allowed to reach the robot"); shot("pair-refused"); assert find("Open app settings") and not sent("SetApConfig")
    tap("Try again"); tap_at(*wait("Allow", 10, exact=True).middle); end = finish(); assert "Robot name" in end, end


if __name__ == "__main__":
    cloud("reset"); robot_hotspot()
    adb("shell", "settings", "put", "global", "wifi_scan_throttle_enabled", "0")  # these cases scan far more than a person would
    for port in (8007, 1883): adb("reverse", f"tcp:{port}", f"tcp:{port}")
    launch(clear=True); sign_in(robot=None); wait("Open T20 Omni", 40)
    only = sys.argv[2] if len(sys.argv) > 2 else ""
    cases *= int(sys.argv[3]) if len(sys.argv) > 3 else 1
    bad = 0
    for c in cases:
        if only not in c.__name__: continue
        adb("shell", "am", "force-stop", "com.android.settings")  # a picker left by force-stopping the app
        cloud("reset"); launch(clear=True); sign_in(robot=None); wait("Open T20 Omni", 40)
        try: c(); print("ok  ", c.__name__, flush=True)
        except Exception as e: bad += 1; shot("FAIL-" + c.__name__); print("FAIL", c.__name__, "|", str(e)[:700], "| robot got", len(sent("SetApConfig")), "| cloud added", len(sent("AddOneDevice")), flush=True)
    vpn(False)
    sys.exit(bad)
