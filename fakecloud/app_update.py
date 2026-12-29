"""The app updating itself from a made-up GitHub release, on the emulator.

    gradlew :app:assembleDebug -PfakeCloud -PnextVersion, copy the APK to artifacts/update-test.apk
    gradlew :app:assembleDebug -PfakeCloud, then: python fakecloud/app_update.py [serial]
"""
import sys
import phone
from phone import *

SERIAL = sys.argv[1] if len(sys.argv) > 1 else "emulator-5580"
phone.adb.__kwdefaults__["serial"] = SERIAL
# Set APK to test another build, such as the shrunk one from :app:assembleTrial.
APK = Path(os.environ.get("APK") or ROOT / "app/build/outputs/apk/debug/app-debug.apk")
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

def home(): adb("shell", "input", "keyevent", "3"); time.sleep(1)
def begin(kind):
    """Starts an update and leaves the app."""
    cloud("app-release/" + kind); launch(to_map=False); wait("Floorplan 99.0.0 is available", 40); shot("app-update-notice"); tap("See update"); tap_at(*reach("Update Floorplan").middle); wait("You can leave the app"); shot("app-update-downloading"); home()
def fresh():
    """Back to the older version with nobody signed out."""
    print(subprocess.run([ADB, "-s", SERIAL, "install", "-r", "-d", str(APK)], capture_output=True, text=True).stdout.strip()); assert version() == old
def installed(): until(lambda: version() == "99.0.0", "never installed", 90); until(lambda: "Floorplan 99.0.0 is installed" in notes(), "no notification", 20)

begin("slow"); until(lambda: "Downloading Floorplan 99.0.0" in notes(), "no progress shown", 10); adb("shell", "cmd", "statusbar", "expand-notifications"); time.sleep(1.5); shot("app-update-progress"); adb("shell", "cmd", "statusbar", "collapse"); assert version() == old
installed(); assert len(sent("app.apk")) == 2, sent("app.apk"); print("ok   downloads and installs from the home screen")
launch(to_map=False); wait("Open T20 Omni", 40); assert not find("is available", exact=False); print("ok   still signed in, nothing more to install")

fresh(); begin("slow"); adb("shell", "input", "keyevent", "187"); time.sleep(1.5); swipe(540, 1200, 540, 200, 200); time.sleep(1); home(); assert "Downloading Floorplan" in notes(), "stopped when swiped away"
installed(); print("ok   carries on after being swiped away")

fresh(); n = len(sent("app.apk")); begin("drops"); installed(); at = [e["data"] for e in sent("app.apk")][n:]; assert len(at) >= 3 and at == sorted(at) and at[1] > 0, at; print("ok   resumes after dropped connections", at)

adb("shell", "cmd", "package", "set-silent-updates-policy", "--throttle-time", "86400")
try:
    fresh(); begin("slow"); until(lambda: "is ready to install" in notes(), "never asked", 90); assert version() == old and "Downloading Floorplan" not in notes()
    launch_again = adb("shell", "am", "start", "-W", "-n", f"{APP}/app.floorplan.MainActivity"); wait("Version 99.0.0 is downloaded"); shot("app-update-ready"); home()
    adb("shell", "cmd", "statusbar", "expand-notifications"); tap("Floorplan 99.0.0 is ready to install"); press("Cancel"); until(lambda: find("Update Floorplan") or adb("shell", "am", "start", "-W", "-n", f"{APP}/app.floorplan.MainActivity") and find("Update Floorplan"), "not offered again"); assert version() == old
    tap("Update Floorplan"); wait("You can leave the app"); home(); until(lambda: "is ready to install" in notes(), "never asked", 90); adb("shell", "cmd", "statusbar", "expand-notifications"); tap("Floorplan 99.0.0 is ready to install"); time.sleep(1); shot("app-update-confirm"); press("Update", "Install"); installed(); print("ok   asks through a notification when Android wants a yes")
finally: adb("shell", "cmd", "package", "set-silent-updates-policy", "--reset")
cloud("app-release/none")
