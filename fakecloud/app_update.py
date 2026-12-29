"""The app updating itself from a made-up GitHub release, on the emulator.

    gradlew :app:assembleDebug -PfakeCloud -PnextVersion, copy the APK to artifacts/update-test.apk
    gradlew :app:assembleDebug -PfakeCloud, then: python fakecloud/app_update.py [serial]
"""
import sys
import phone
from phone import *

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5580"
phone.adb.__kwdefaults__["serial"] = SERIAL
APK = ROOT / "app/build/outputs/apk/debug/app-debug.apk"
def version(): return re.search(r"versionName=(\S+)", adb("shell", "dumpsys", "package", APP)).group(1)
def press(*labels):
    n = until(lambda: next((x for x in screen() if x.text in labels), None), f"none of {labels}: {words()}", 25); tap_at(*n.middle); time.sleep(1)
def notes(): return adb("shell", "dumpsys", "notification", "--noredact")

cloud("reset"); adb("uninstall", APP)
print(subprocess.run([ADB, "-s", SERIAL, "install", str(APK)], capture_output=True, text=True).stdout.strip())
old = version(); assert old != "99.0.0", "build the normal version last"
launch(clear=True); sign_in(robot=None); wait("Open T20 Omni", 40)
assert not find("is available", exact=False), "offered with nothing published"
app_settings(); reach("You have the newest version."); print("ok   nothing published")

cloud("app-release/damaged"); tap("Check for updates"); wait("Version 99.0.0 is available"); shot("app-update"); tap_at(*reach("Update Floorplan").middle)
wait("Let Floorplan update itself"); shot("app-update-allow"); tap("Continue"); time.sleep(2); shot("app-update-android")
n = next(x for x in screen() if "llow from this source" in x.text or "llow" in x.text and "permission" not in x.text); tap_at(*n.middle); time.sleep(1.5)
if not find("App update"): back()
wait("doesn't match what was published", 60); shot("app-update-damaged"); assert version() == old; print("ok   a damaged file is refused")

cloud("app-release/good"); launch(to_map=False); wait("Floorplan 99.0.0 is available", 40); shot("app-update-notice"); tap("See update"); tap_at(*reach("Update Floorplan").middle)
end = time.time() + 90; asked = False
while version() == old and time.time() < end:
    n = next((x for x in screen() if x.text in ("Update", "Install")), None)
    if n: asked = True; shot("app-update-confirm"); tap_at(*n.middle)
    time.sleep(1)
assert version() == "99.0.0", words(); print("ok   installed", "after Android asked" if asked else "without Android asking")
until(lambda: "Floorplan 99.0.0 is installed" in notes(), "no notification", 20)
launch(to_map=False); wait("Open T20 Omni", 40); assert not find("is available", exact=False); print("ok   still signed in, nothing more to install")
cloud("app-release/none")
