"""Installs a new build over an older one, then reopens it with slow servers to see what shows first.

    python fakecloud/upgrade.py <older test apk> <newer test apk>

Both must be built for the fake cloud, with the older one's version code no higher than the newer one's.
"""
import sys
from phone import *

OLD, NEW = sys.argv[1:3]
def install(path):
    print(subprocess.run([ADB, "-s", "emulator-5580", "install", "-r", path], capture_output=True, text=True).stdout.strip(), version())
def version():
    found = re.search(r"versionName=(\S+)", adb("shell", "dumpsys", "package", APP)); return found and found.group(1)

cloud("reset"); adb("uninstall", APP)
install(OLD); launch(clear=True); sign_in(); wait("Kitchen", 40); time.sleep(8)
logins = len(sent("user/login2"))
install(NEW); launch(); wait("Kitchen", 40)
assert len(sent("user/login2")) == logins and not find("Sign in"); print("ok   still signed in after the update")

time.sleep(9); cloud("long-clean/t20-0001/3000"); launch(); time.sleep(14)
cloud("delay/3000/3000")
adb("shell", "am", "force-stop", APP); adb("shell", "am", "start", "-W", "-n", f"{APP}/app.floorplan.MainActivity"); time.sleep(1)
shot("reopen-home"); n = find("Open T20 Omni"); assert n, words()
tap_at(n.middle[0], n.box[1] + 120); time.sleep(1); shot("reopen-map"); print("early:", words()[:25])
time.sleep(12); shot("reopen-path"); print("later:", words()[:25])
cloud("delay/0/0"); gone("Last saved map", 90); shot("reopen-current"); print("ok   the current map took over")
crash = adb("logcat", "-d", "-b", "crash"); assert APP not in crash, crash[-1500:]
cloud("reset")
