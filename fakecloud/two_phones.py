"""Two phones, one login, for several minutes. Needs emulators on 5580 and 5582."""
import phone
from phone import *

A, B = "emulator-5580", "emulator-5582"
real = phone.adb
def on(serial): phone.adb = lambda *a, raw=False, **_: real(*a, serial=serial, raw=raw)

if __name__ == "__main__":
    cloud("reset")
    for p in (A, B): on(p); launch(clear=True); sign_in(); wait("Map tools", 20)
    start = time.time()
    on(A); tap("Clean whole home"); wait("Pause")
    on(B); wait("Pause", 10, exact=True); print("ok   B sees the clean A started")
    tap("Pause"); wait("Paused"); on(A); wait("Paused", 10); print("ok   A sees B pause it")
    for i in range(8):
        on(A if i % 2 else B); tap("Resume" if i % 2 == 0 else "Pause"); time.sleep(8)
    for p in (A, B):  # leave and reopen both, the case that upset the official app
        on(p); adb("shell", "input", "keyevent", "3"); time.sleep(4); adb("shell", "am", "start", "-n", f"{APP}/app.floorplan.MainActivity")
        wait("End clean", 15); assert not find("Not connected to Wi-Fi") and not find("Reconnecting"), words()
    time.sleep(60)
    ids = {e["data"] for e in sent("mqtt-connect")}
    print("seconds", round(time.time() - start), "| connections opened", len(sent("mqtt-connect")), "| distinct phones", len(ids), "| takeovers", len(sent("mqtt-takeover")), "| password logins", len(sent("user/login2")))
    assert len(ids) == 2 and len(sent("mqtt-connect")) == 2 and not sent("mqtt-takeover") and len(sent("user/login2")) == 2
    on(A); launch(); on(A); wait("Map tools", 20); back(); app_settings(); tap("Sign out"); wait("will be removed"); tap_at(*[x for x in screen() if x.text == "Sign out"][-1].middle); wait("Sign in to Ecovacs")
    on(B); time.sleep(3); assert find("End clean"), "signing out on A affected B"; print("ok   signing out on A leaves B alone")
