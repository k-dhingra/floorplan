"""Every feature, on the emulator, against the fake cloud. Checks both the screen and what was sent.

    python fakecloud/acceptance.py [part of a test name]
"""
import json, sys, traceback
from phone import *

T20, OZMO = "t20-0001", "ozmo-0001"
tests = []
def test(f): tests.append(f); return f
def state(did=T20): return cloud("state")[did]
def last(name, did=T20): return sent(name, did)[-1]["data"]
def quick(speed=40): cloud(f"speed/{speed}")

def settle(did=T20):
    """Back on the dock and on the home screen."""
    quick(200)
    if state(did)["state"] != "idle":
        n = find("Return to dock")
        if n: tap_at(*n.middle)
        until(lambda: state(did)["state"] == "idle", "never docked", 60)
    quick(1)

ROOMS = ("Kitchen", "Dining", "Lounge", "Hallway", "Main bedroom", "Study", "Bathroom", "Laundry", "Entry", "Rumpus", "Bedroom 2", "Bedroom 3", "Sunroom", "Storeroom", "Nook")
def go_home():
    if not find("Open ", exact=False): back()
    wait("Open ")
    for _ in range(3):
        if find("Open T20 Omni"): break
        swipe(540, 700, 540, 1900); time.sleep(.6)
    wait("Open T20 Omni")
def tap_in(robot, label):
    """A button in that robot's room on the home screen."""
    for _ in range(30):
        nodes = screen(); r = find("Open " + robot, nodes)
        n = r and next((x for x in nodes if label in (x.text, x.desc) and r.box[1] <= x.middle[1] <= r.box[3]), None)
        if n: tap_at(*n.middle); time.sleep(.5); return
        time.sleep(.4)
    raise AssertionError(f"no {label} for {robot}: {words()}")
def pick(robot): go_home(); open_map(robot); wait("Clean ", 20)
def settings(): tap("T20 Omni settings"); wait("Cleaning", exact=True)
def edges(on):
    n = wait(" edges"); is_on = n.text == "with edges"
    if is_on != on: tap_at(*n.middle); time.sleep(.4)
def aim():
    """Touches the word that says what will be cleaned."""
    n = next(x for x in screen() if (x.text in ROOMS or x.text in ("whole home", "this zone", "Housekeeper", "Weeknight") or x.text.endswith((" rooms", "1 room", " zones"))))
    tap_at(*n.middle); time.sleep(.5)
def clear_rooms():
    if not find("whole home"): aim(); tap("Whole home"); wait("whole home", exact=True)
def room(name): tap(name)

@test
def signs_in_with_device_code():
    cloud("reset")
    launch(clear=True); wait("Sign in to Ecovacs")
    tap("Email"); type_in("test@example.com"); adb("shell", "input", "keyevent", "61"); type_in("wrong"); back()
    tap("Sign in"); wait("One more login attempt left"); assert len(sent("user/login2")) == 1 and not sent("user/login"), "used more than one attempt"; shot("signin"); cloud("login-error/0015"); tap("Sign in"); wait("isn't about your password"); cloud("login-error")
    launch(clear=True); sign_in(); wait("Map tools"); wait("Kitchen")

@test
def stays_signed_in_after_restart():
    before = len(sent("user/login2")); launch(); wait("T20 Omni", 20); wait("Map tools", 20)
    assert len(sent("user/login2")) == before, "asked for the password login again"

@test
def home_has_photos_quick_start_and_dock():
    go_home(); wait("Photo of DEEBOT T20 OMNI"); wait("Photo of DEEBOT OZMO 920"); time.sleep(1); shot("home"); before = state()["settings"]
    mark = time.time(); tap_in("T20 Omni", "Clean all"); wait("Pause"); assert last("clean") == {"act": "start", "type": "auto"}; time.sleep(1); shot("home-cleaning")
    assert not [e for e in sent(did=T20, since=mark) if e["name"].startswith("set")] and state()["settings"] == before, "quick start changed settings"
    tap_in("T20 Omni", "Pause"); wait("Resume"); tap_in("T20 Omni", "Resume"); wait("Pause"); tap_in("T20 Omni", "Return to dock"); wait("Returning to dock"); assert last("charge") == {"act": "go"}
    quick(200); gone("Returning to dock", 40); quick(1)

@test
def home_controls_the_right_robot():
    tap_in("Ozmo 920", "Clean all"); wait("Pause"); assert last("clean", OZMO)["type"] == "auto" and state()["state"] == "idle", "started the wrong robot"
    settle(OZMO); tap("Add a robot"); wait("Which Wi-Fi"); back(); pick("Ozmo 920"); wait("Rumpus"); assert not find("T20 Omni settings"); pick("T20 Omni")

@test
def app_settings_open_from_home_only():
    pick("T20 Omni"); settings(); reach("Remove from account"); assert not find("Account", exact=False) and not find("Sign out"), words(); go_home_from_settings()
    app_settings(); shot("profiles-one"); assert find("T20 Omni, Ozmo 920") and "Reset password" in words(); back(); wait("Open T20 Omni")

def go_home_from_settings(): back(); wait("Map tools"); go_home()
def beach(): return [e["data"] for e in sent("mqtt-connect") if e["data"].startswith("u0002")]

@test
def adding_a_profile_can_be_abandoned():
    app_settings(); tap("Add a profile"); wait("Sign in to Ecovacs"); time.sleep(.5); shot("profile-add"); back(); wait("Open T20 Omni")
    app_settings(); tap("Add a profile"); wait("Sign in to Ecovacs"); launch(to_map=False); wait("Open T20 Omni", 30)  # closed half way
    app_settings(); assert words().count("test@example.com") == 1, words(); tap("Add a profile"); n = len(sent("mqtt-connect"))
    tap("Email"); type_in("test@example.com"); adb("shell", "input", "keyevent", "61"); type_in("robots"); back(); tap("Sign in")
    wait("already one of your profiles"); shot("profile-duplicate"); assert len(sent("mqtt-connect")) == n, "opened a second connection for one account"
    tap("Back"); wait("Open T20 Omni")
    app_settings(); tap("Add a profile"); tap("Email"); type_in("beach@example.com"); adb("shell", "input", "keyevent", "61"); type_in("robots"); back(); tap("Sign in"); wait("Check your email"); time.sleep(.5); shot("profile-code")
    tap("Use a different account"); wait("Sign in to Ecovacs"); assert find("Add a profile"); back(); wait("Open T20 Omni"); app_settings(); assert not find("beach@example.com"); back()

@test
def second_profile_has_its_own_robots():
    app_settings(); tap("Add a profile"); sign_in("beach@example.com", None); wait("Open Beach robot", 30); time.sleep(1.5); shot("profile-two-home")
    w = words(); assert "beach@example.com" in w and "Open T20 Omni" not in w, w
    tap_in("Beach robot", "Clean all"); wait("Pause"); assert state("ozmo-0009")["state"] == "clean" and state()["state"] == "idle", "wrong robot"
    app_settings(); shot("profiles-two"); tap("test@example.com"); wait("Open T20 Omni"); assert not find("Open Beach robot"); shot("profile-switched")
    app_settings(); tap("beach@example.com"); wait("Open Beach robot", 3); quick(200); until(lambda: state("ozmo-0009")["state"] == "idle", "never docked", 60); quick(1)

@test
def both_profiles_survive_a_restart():
    n = len(sent("user/login2")); launch(to_map=False); wait("Open Beach robot", 30); app_settings(); wait("T20 Omni, Ozmo 920", 20); assert len(sent("user/login2")) == n
    assert not sent("mqtt-takeover"), sent("mqtt-takeover"); back()

@test
def alerts_arrive_for_the_other_profile_and_open_it():
    wait("Open Beach robot"); adb("shell", "service", "call", "notification", "1"); quick(1); cloud(f"robot/{T20}/other-phone/clean/%7B%22act%22%3A%22start%22%2C%22type%22%3A%22auto%22%7D")
    until(lambda: "T20 Omni: cleaning" in adb("shell", "dumpsys", "notification", "--noredact"), "not watching the other profile", 30)
    quick(200); until(lambda: "T20 Omni is back on the dock" in adb("shell", "dumpsys", "notification", "--noredact"), "no alert", 60); quick(1)
    adb("shell", "cmd", "statusbar", "expand-notifications"); tap("T20 Omni is back on the dock", seconds=15); wait("Open T20 Omni", 15); assert find("test@example.com")

@test
def one_expired_profile_leaves_the_other_alone():
    cloud("revoke-account/beach@example.com"); launch(to_map=False); wait("Open T20 Omni", 30); app_settings(); wait("Sign in again", 30); shot("profile-expired")
    tap("beach@example.com"); wait("Ecovacs ended your last session"); time.sleep(.5); shot("profile-expired-signin"); assert find("Settings") and "beach@example.com" in words()
    app_settings(); assert not find("Reset password"); tap("test@example.com"); wait("Open T20 Omni")

@test
def signing_out_removes_only_that_profile():
    app_settings(); tap("beach@example.com"); wait("Ecovacs ended your last session"); app_settings(); tap("Sign out"); wait("beach@example.com will be removed"); time.sleep(.4); shot("profile-signout")
    tap("Cancel"); tap("Sign out"); wait("will be removed"); time.sleep(.4); tap_at(*[x for x in screen() if x.text == "Sign out"][-1].middle)
    wait("Open T20 Omni"); assert not find("test@example.com"), "one profile needs no label"; app_settings(); assert not find("beach@example.com"); back()
    tap_in("T20 Omni", "Clean all"); wait("Pause"); settle(); pick("T20 Omni")

@test
def cleans_rooms_in_order_with_edges():
    pick("T20 Omni"); clear_rooms(); room("Dining"); room("Kitchen"); edges(True); shot("rooms-edges")
    mark = time.time(); tap("Clean 2 rooms"); wait("Pause")
    assert last("clean") == {"act": "start", "type": "spotArea", "content": "1,0", "count": 1}, last("clean")
    order = [e["name"] for e in sent(did=T20, since=mark) if e["name"].startswith(("set", "clean", "getBorder"))]
    assert order[:3] == ["setBorderSpin", "getBorderSpin", "clean"], order
    assert last("setBorderSpin") == {"enable": 1, "type": 1}
    quick(3); time.sleep(5); shot("cleaning"); wait("m\u00B2")

@test
def pauses_resumes_and_ends():
    tap("Pause"); wait("Paused"); assert last("clean")["act"] == "pause"
    tap("Resume"); wait("Pause", exact=True); assert last("clean")["act"] == "resume"
    tap("End clean"); wait("Stopped"); assert last("clean")["act"] == "stop"

@test
def returns_to_dock():
    quick(1); clear_rooms(); room("Kitchen"); tap("Clean Kitchen"); wait("Return to dock"); tap("Return to dock"); wait("Returning to dock")
    assert last("charge") == {"act": "go"}; quick(200); wait("Charging", 30); quick(1)

@test
def tapping_the_map_selects_a_room():
    clear_rooms(); room("Lounge"); wait("Clean Lounge"); room("Lounge"); wait("Clean whole home")

@test
def cleans_a_zone_with_edges():
    aim(); tap("Zone"); edges(True); shot("zone"); m = wait("Map. "); x, y = m.middle
    swipe(x, y, x + 150, y - 60, 600); time.sleep(.4); tap("Clean this zone"); wait("Pause")
    c = last("clean"); assert c["type"] == "customArea", c
    l, t, r, b = map(int, c["content"].split(",")); assert r - l > 1000 and abs((r - l) - (t - b)) < 3, c  # moved, not resized
    assert state()["settings"]["BorderSpin"]["enable"] == 1; settle()

@test
def cleans_several_zones():
    aim(); tap("Zone"); wait("Add a zone"); tap("Add a zone"); wait("Remove zone 2"); time.sleep(.5); shot("zones"); tap("Clean 2 zones"); wait("Pause")
    c = last("clean"); assert c["type"] == "customArea" and c["content"].count(";") == 2, c; settle()
    aim(); tap("Save this clean"); tap("Name", exact=True); type_in("Corners"); tap("Save", exact=True); clear_rooms(); launch(); aim(); tap("Corners"); wait("Clean 2 zones"); tap("Clean 2 zones"); wait("Pause"); assert last("clean")["content"] == c["content"], last("clean"); settle()
    tap("Remove zone 1"); wait("Clean this zone"); assert not find("Remove zone", exact=False); aim(); tap("Delete Corners"); tap("Whole home")
    pick("Ozmo 920"); aim(); tap("Zone"); wait("Clean this zone"); assert not find("Add a zone"); clear_rooms(); pick("T20 Omni")

@test
def starts_a_scenario_from_ecovacs_home():
    aim(); assert not find("Weeknight"); tap("Scenario", exact=True); wait("Weeknight"); shot("scenario"); w = words(); assert not {"Patrol", "Upstairs only", "Old rooms"} & set(w), w
    tap("Weeknight"); wait("Start Weeknight"); assert not find("with edges") and not find("once"); mark = time.time(); tap("Start Weeknight"); wait("Pause")
    assert last("clean_V2") == {"act": "start", "content": {"type": "qcClean", "value": "5773"}}; assert not [e for e in sent(did=T20, since=mark) if e["name"].startswith("set")]; settle(); clear_rooms()

@test
def says_why_there_are_no_scenarios():
    cloud(f"scene-style/{T20}/none"); aim(); tap("Scenario", exact=True); wait("The robot lists no scenarios", 20); shot("scenario-none"); assert find("Copy details")
    cloud(f"scene-style/{T20}/refused"); tap("Scenario", exact=True); wait("didn't list its scenarios", 20); shot("scenario-refused")
    cloud(f"scene-style/{T20}/silent"); tap("Scenario", exact=True); wait("it didn't answer", 20); shot("scenario-silent"); assert find("Copy details")
    cloud(f"scene-style/{T20}/hang-type"); tap("Scenario", exact=True); wait("Weeknight", 40)
    cloud(f"scene-style/{T20}/usual"); tap("Scenario", exact=True); wait("Weeknight", 20); tap("Whole home"); wait("Clean whole home")
    pick("Ozmo 920"); aim(); assert not find("Scenario", exact=True), words(); back(); pick("T20 Omni")

@test
def finds_scenarios_however_the_robot_lists_them():
    aim()
    for style in ("older-type", "bare", "flat", "no-content"):
        cloud(f"scene-style/{T20}/none"); tap("Scenario", exact=True); wait("The robot lists no scenarios", 20)
        cloud(f"scene-style/{T20}/{style}"); tap("Scenario", exact=True); wait("Weeknight", 20); assert find("Copy details"), words()
    shot("scenario-found"); cloud(f"scene-style/{T20}/invalid"); tap("Scenario", exact=True); wait("Old rooms can't run", 20); shot("scenario-invalid")
    cloud(f"scene-style/{T20}/elsewhere"); tap("Scenario", exact=True); wait("None for this map. Upstairs only is for", 20); shot("scenario-elsewhere"); assert find("Copy details")
    cloud(f"scene-style/{T20}/usual"); tap("Scenario", exact=True); wait("Weeknight", 20); tap("Whole home"); wait("Clean whole home")

@test
def a_room_gets_its_own_settings():
    tap("Map tools"); tap("Edit rooms"); wait("Tap one room"); room("Kitchen"); tap("Cleaning settings"); wait("Passes"); tap("Max+"); tap("Twice"); time.sleep(.4); shot("room-care"); tap("Save")
    until(lambda: state()["care"].get("0") == "2,2,2", "not saved"); wait("Tap one room", 20); assert state()["settings"]["CleanPreference"]["enable"] == 1; back(); wait("Map tools")

@test
def carpets_hot_water_voice_and_firmware():
    settings(); tap_at(*reach("Go around").middle); until(lambda: state()["settings"]["CarpetInfo"]["mode"] == 1, "carpet"); time.sleep(1)
    tap_at(*reach("Wash pads with hot water").middle); until(lambda: state()["settings"]["WashInfo"]["mode"] == 0, "hot water"); time.sleep(1); shot("hot-wash")
    tap_at(*reach("Robot's voice").middle); wait("Calm", 20); time.sleep(.5); shot("voices"); tap("Deutsch"); wait("Calm", 20); time.sleep(.5)
    n = find("Calm"); tap_at(*min((x for x in screen() if x.text == "Use"), key=lambda x: abs(x.middle[1] - n.middle[1])).middle); wait("Downloading", 10); shot("voice-downloading"); until(lambda: state()["voice"]["vid"] == "v-calm", "voice"); wait("In use", 15); back()
    tap_at(*reach("Firmware").middle); wait("Version 1.9.2 is available", 20); wait("Better obstacle avoidance", 5); shot("firmware"); assert not sent("ota")
    tap("Install update"); wait("can't go back"); tap("Cancel"); assert not sent("ota"); tap("Install update"); tap("Install", exact=True); wait("Leave T20 Omni on its dock", 20); shot("firmware-running"); wait("This is the newest version", 60); assert state()["version"] == "1.9.2"; back(); back(); wait("Map tools")

@test
def cleans_whole_home_with_edges():
    clear_rooms(); edges(True); tap("Clean whole home"); wait("Pause"); assert last("clean") == {"act": "start", "type": "auto"}; settle()

@test
def housekeeper_with_edges_off():
    aim(); tap("Housekeeper"); edges(False); tap("Start Housekeeper"); wait("Pause")
    assert last("clean_V2")["content"]["type"] == "entrust" and state()["settings"]["BorderSpin"]["enable"] == 0; settle()

@test
def options_are_applied_before_starting():
    clear_rooms(); room("Kitchen")
    for term, choice in (("Vacuum and mop", "Vacuum, then mop"), ("standard clean", "Deep"), ("standard suction", "Max"), ("medium water", "High")): tap(term); shot("options-" + choice.split()[0].strip(",")); tap(choice)
    tap("once"); wait("twice"); shot("options"); mark = time.time(); tap("Clean Kitchen"); wait("Pause")
    names = [e["name"] for e in sent(did=T20, since=mark) if e["name"].startswith(("set", "clean"))]
    assert names[-1] == "clean" and {"setWorkMode", "setSpeed", "setWaterInfo"} <= set(names), names
    s = state()["settings"]; assert s["CustomAreaMode"]["sweepMode"] == 1, s; assert (s["WorkMode"]["mode"], s["Speed"]["speed"], s["WaterInfo"]["amount"]) == (3, 1, 3), s
    assert last("clean")["count"] == 2; settle()

@test
def never_starts_if_edge_setting_does_not_stick():
    cloud(f"robot/{T20}/ignore/BorderSpin"); clear_rooms(); room("Kitchen"); edges(True); before = len(sent("clean"))
    tap("Clean Kitchen"); wait("kept its previous setting", 20); assert len(sent("clean")) == before, "started anyway"

@test
def saved_cleans():
    if find("whole home"): tap("Kitchen")
    aim(); shot("target"); tap("Save this clean"); tap("Name"); type_in("Kitchen quick"); tap("Save"); wait("Clean Kitchen")
    clear_rooms(); launch(); aim(); tap("Kitchen quick"); wait("Clean Kitchen")
    aim(); tap("Delete Kitchen quick"); gone("Kitchen quick"); back(); wait("Clean Kitchen")

@test
def sends_robot_to_a_spot():
    tap("Map tools"); tap("Send to a spot"); wait("Tap where"); m = wait("Map. "); tap_at(*m.middle)
    until(lambda: sent("clean_V2", T20)[-1]["data"]["content"]["type"] == "mapPoint", "no mapPoint"); assert "," in last("clean_V2")["content"]["value"]
    quick(200); until(lambda: state()["state"] == "idle", "did not come back", 40); quick(1)

@test
def rotates_and_relocates():
    tap("Map tools"); tap("Rotate map"); time.sleep(.6); shot("rotated"); tap("Map tools"); tap("Find position on map")
    until(lambda: sent("setRelocationState", T20), "no relocation"); assert last("setRelocationState") == {"mode": "manu"}
    launch(); wait("Kitchen", 20); shot("rotated-after-restart")
    for _ in range(3): tap("Map tools"); tap("Rotate map")

@test
def switches_maps():
    tap("Map tools"); tap("Switch to Upstairs"); until(lambda: state()["map"] == "1298761990", "map not switched")
    time.sleep(3); tap("Map tools"); tap("Switch to Ground floor"); until(lambda: state()["map"] == "1298761989", "map not switched back"); time.sleep(3)

def mapped(label="Map tools"):
    quick(400); until(lambda: state()["state"] == "idle", "never came back", 60); quick(1); time.sleep(3); wait(label)

@test
def quick_maps_a_new_floor():
    tap("Kitchen"); aim(); tap("Save this clean"); wait("Name", exact=True); tap("Name", exact=True); type_in("Ground"); tap("Save", exact=True); time.sleep(.6)
    before = state()["maps"]; assert state()["multi"] == 0
    tap("Map tools"); shot("maps-menu"); tap("Maps and quick map"); wait("Saved maps"); wait("Ground floor"); shot("maps")
    tap("Start quick map"); wait("Ready to map?"); shot("maps-ready"); tap("Start", exact=True)
    wait("is drawing a new map", 20); wait("Mapping"); shot("maps-mapping"); assert state()["multi"] == 1; assert last("clean_V2") == {"act": "start", "content": {"type": "quickBuilding"}}, last("clean_V2")
    tap("Pause"); wait("Mapping paused"); tap("Resume"); mapped()
    assert state()["maps"][:2] == before and len(state()["maps"]) == 3 and state()["map"] == state()["maps"][2][0], state()["maps"]
    wait("Kitchen", 20); wait("whole home"); shot("maps-new"); aim(); assert not find("Ground", exact=True), "a clean from another floor is offered"; tap("Whole home")
    tap("Map tools"); tap("Maps and quick map"); wait("Map 3"); shot("maps-three")
    n = [x for x in screen() if x.text == "Rename"][-1]; tap_at(*n.middle); wait("Rename map"); tap("Name", exact=True); type_in("X"); tap("Save", exact=True); until(lambda: "X" in state()["maps"][2][1], "not renamed"); time.sleep(1.5)
    back(); tap("T20 Omni settings"); wait("Schedules"); wait("on Ground floor"); shot("maps-schedule"); tap("10:30"); wait("Switch to that map"); shot("maps-schedule-edit"); back(); back()
    tap("Map tools"); tap("Switch to Ground floor"); until(lambda: state()["map"] == before[0][0], "not switched"); time.sleep(3); aim(); wait("Ground", exact=True); tap("Delete Ground", exact=True); tap("Whole home")

@test
def fourth_map_and_deleting():
    for _ in range(4 - len(state()["maps"])):
        tap("Map tools"); tap("Maps and quick map"); tap("Start quick map"); tap("Start", exact=True); wait("is drawing", 20); mapped()
    old = state()["maps"]; tap("Map tools"); tap("Maps and quick map"); wait("Temporary."); shot("maps-four")
    tap("Keep it"); wait("Which map should it replace?"); shot("maps-replace"); tap_at(*[x for x in screen() if x.text == "Upstairs"][-1].middle); tap("Replace", exact=True)
    until(lambda: len(state()["maps"]) == 3, "not replaced"); assert {m for m, _ in state()["maps"]} == {old[0][0], old[2][0], old[3][0]}; gone("Temporary.", 10); time.sleep(1)
    keep = state()["map"]
    while len(state()["maps"]) > 1:
        n = len(state()["maps"]); tap("Delete", exact=True); wait("can't be undone"); tap_at(*[x for x in screen() if x.text == "Delete"][-1].middle); until(lambda: len(state()["maps"]) == n - 1, "not deleted"); time.sleep(1.5)
    assert state()["map"] == keep; back(); cloud("reset"); launch(clear=True); sign_in(); wait("Kitchen", 40)

@test
def dock_and_robot_stay_together():
    e = wait("Entry", exact=True).middle; cloud("dock-drift/t20-0001"); time.sleep(3); shot("dock"); pinch(*e, 90, 260); shot("dock-zoomed"); wait("whole home")
    assert not find("Clean Entry"), "a pinch selected a room"
    launch(); cloud("reset"); launch(clear=True); sign_in(); wait("Kitchen", 40)

@test
def edits_boundaries():
    tap("Map tools"); tap("No-go and no-mop areas"); wait("Tap an area"); shot("boundaries")
    for button, save, kind, numbers in (("No-go", "Save no-go area", "vw", 8), ("No-mop", "Save no-mop area", "mw", 8), ("Wall", "Save wall", "vw", 4)):
        n = len(state()["bounds"][kind]); tap(button); shot("boundary-" + button); tap(save); gone("Save ", 20)
        b = state()["bounds"][kind]; assert len(b) == n + 1 and len(list(b.values())[-1]) == numbers, b
    n = len(state()["bounds"]["mw"]); m = wait("Map. "); tap_at(*m.middle); time.sleep(.6); label = find("Remove", exact=False); assert label, words()
    before = state()["bounds"]; tap(label.text); wait("Tap an area", 20); after = state()["bounds"]
    assert sum(map(len, after.values())) == sum(map(len, before.values())) - 1; back(); wait("Map tools")

SWITCHES = [("Edge deep clean", "BorderSpin", "enable"), ("Use each room's own settings", "CleanPreference", "enable"), ("Resume after charging", "BreakPoint", "enable"),
            ("More suction on carpet", "CarpertPressure", "enable"), ("Obstacle detection", "TrueDetect", "enable"), ("Empty the dustbin automatically", "AutoEmpty", "enable"),
            ("Spoken updates", "VoiceSimple", "on"), ("YIKO voice assistant", "VoiceAssistantState", "enable"), ("Do not disturb", "Block", "enable"),
            ("Lock the robot's buttons", "ChildLock", "on"), ("Update firmware automatically", "Ota", "autoSwitch")]

@test
def every_switch_changes_the_robot():
    cloud("robot/" + T20 + "/online"); settings(); shot("settings"); assert "DEEBOT T20 OMNI" in words(), words()
    for label, topic, field in SWITCHES:
        if topic == "BorderSpin": continue  # this robot is still ignoring it from an earlier test
        n = reach(label); was = state()["settings"][topic][field]; tap_at(*n.middle)
        until(lambda: state()["settings"][topic][field] == 1 - was, f"{label} did not change"); time.sleep(1)

@test
def station_controls():
    for label, check in (("Empty dustbin", ("stationAction", {"act": 1, "type": 1})), ("Dry mop pads", ("stationAction", {"act": 1, "type": 2})), ("Stop drying", ("stationAction", {"act": 4, "type": 2}))):
        tap_at(*reach(label, up=label == "Empty dustbin").middle); until(lambda: sent(check[0], T20) and last(check[0]) == check[1], label); time.sleep(1.2)
    tap_at(*reach("Wash mop pads", up=True).middle); wait("Stop washing"); shot("station"); tap("Stop washing"); wait("Wash mop pads")
    tap_at(*reach("3 hours").middle); until(lambda: state()["settings"]["DryingDuration"]["duration"] == 180, "drying time"); time.sleep(.8)
    tap_at(*reach("Every 25 min").middle); until(lambda: state()["settings"]["WashInfo"]["interval"] == 25, "wash interval"); time.sleep(.8)

@test
def volume_locate_and_quiet_hours():
    n = reach("Volume"); s = next(x for x in screen() if "SeekBar" in x.e.get("class")); tap_at(s.box[0] + (s.box[2] - s.box[0]) * .8, s.middle[1])
    until(lambda: state()["settings"]["Volume"]["volume"] in (7, 8, 9), "volume"); time.sleep(.8)
    tap_at(*reach("From").middle); time.sleep(1); shot("time-picker"); tap("OK"); time.sleep(1)
    assert state()["settings"]["Block"]["start"] == "22:00"
    tap_at(*reach("Play a sound to find it").middle); until(lambda: sent("playSound", T20), "no sound"); assert last("playSound") == {"count": 1, "sid": 30}

@test
def parts_reset_needs_confirmation():
    reach("Side brush"); shot("parts"); n = find("Side brush"); r = min((x for x in screen() if x.text == "Reset"), key=lambda x: abs(x.middle[1] - n.middle[1])); tap_at(*r.middle)
    wait("Reset side brush?"); tap("Cancel"); assert not sent("resetLifeSpan"); tap_at(*r.middle); wait("Reset side brush?"); time.sleep(.4)
    tap_at(*[x for x in screen() if x.text == "Reset"][-1].middle); until(lambda: state()["life"]["sideBrush"][0] == 9000, "not reset"); assert last("resetLifeSpan") == {"type": "sideBrush"}

@test
def history_and_facts():
    for text in ("cleans, 5", "192.168.1.60"): reach(text, exact=False)
    tap_at(*reach("Cleaning history", up=True).middle); wait("m\u00B2 in"); wait("Stopped early"); shot("history"); assert sent("clean_result", T20); back(); back(); wait("Map tools")

@test
def schedules_can_be_added_edited_and_deleted():
    settings(); reach("10:30"); assert "Mon, Wed, Fri, Kitchen, Hallway" in words() and "09:00 schedule" in words(), words()
    tap("10:30"); wait("Edit schedule"); tap("Sat"); tap("Dining"); shot("schedule"); tap_at(*reach("Save schedule").middle); gone("Edit schedule")
    s = next(x for x in state()["sched"] if x["sid"] == "1"); assert s["repeat"] == "0101011" and json.loads(s["content"]["jsonStr"])["content"] == "0,3,1" and s["keep"] == "me", s
    tap_at(*reach("Add schedule").middle); wait("New schedule"); tap_at(*reach("Save schedule").middle); gone("New schedule")
    new = state()["sched"][-1]; assert new["repeat"] == "0111110" and json.loads(new["content"]["jsonStr"]) == {"type": "auto"} and new["trigger"] == "app", new
    tap_at(*reach("Once", up=True).middle); wait("Edit schedule"); tap_at(*reach("Delete schedule").middle); gone("Edit schedule"); assert [x["sid"] for x in state()["sched"]].count("2") == 0; back()

@test
def schedule_rooms_are_chosen_on_the_map():
    settings(); tap_at(*reach("Add schedule").middle); wait("New schedule"); assert not find("Map. ", exact=False); tap("Chosen rooms"); m = wait("Map. ", exact=False); time.sleep(1.5)
    x, y = m.middle; tap_at(x, y); time.sleep(.5); picked = [w for w in words() if w.startswith("Map. ") and ", selected" in w]; assert picked, words(); shot("schedule-map")
    swipe(x, y, x, y - 500, 500); time.sleep(.6); shot("schedule-map-scrolled"); assert find("Map. ", exact=False) is None or find("Map. ", exact=False).middle[1] < y - 150, "dragging on the map must scroll the page"
    tap_at(*reach("Save schedule").middle); gone("New schedule"); new = json.loads(state()["sched"][-1]["content"]["jsonStr"]); assert new["type"] == "spotArea" and len(new["content"].split(",")) == 1, new
    back(); wait("Map tools")

@test
def scheduled_scenario_is_named():
    cloud(f"scene-sched/{T20}"); launch(); wait("Map tools", 20); settings(); reach("20:15"); shot("schedule-scenario"); assert "Weeknight" in words(), words()
    tap("20:15"); wait("Edit schedule"); wait("Scenario", exact=True); assert find("Weeknight"), words(); shot("schedule-scenario-edit"); tap("Sat"); tap_at(*reach("Save schedule").middle); gone("Edit schedule")
    s = next(x for x in state()["sched"] if x["sid"] == "9"); assert s["repeat"] == "0111111" and json.loads(s["content"]["jsonStr"]) == {"type": "qcClean", "content": "5773", "name": "Weeknight"}, s; back(); wait("Map tools")

@test
def schedules_a_scenario():
    settings(); tap_at(*reach("Add schedule").middle); wait("New schedule"); tap("Scenario", exact=True); wait("Weeknight"); assert not find("Upstairs only"), words(); n = len(state()["sched"]); tap("Save schedule"); time.sleep(1); assert find("New schedule") and len(state()["sched"]) == n, "saved without a scenario"; tap("Weeknight"); time.sleep(.4); shot("schedule-new-scenario")
    tap_at(*reach("Save schedule").middle); gone("New schedule"); new = state()["sched"][-1]; assert json.loads(new["content"]["jsonStr"]) == {"type": "qcClean", "content": "5773", "name": "Weeknight"}, new; back(); wait("Map tools")

@test
def a_schedule_that_wont_save_or_run_explains_itself():
    cloud(f"odd-sched/{T20}"); cloud(f"sched-state/{T20}/1/2"); cloud(f"sched-style/{T20}/ignored"); launch(); wait("Map tools", 20); settings(); reach("18:45"); wait("Doesn't say what to clean"); shot("schedule-odd"); reach("Won't run: its rooms have changed", exact=False, up=True)
    tap_at(*reach("Add schedule").middle); wait("New schedule"); tap_at(*reach("Save schedule").middle); wait("Copy schedule details", 30); cloud(f"sched-style/{T20}/usual"); assert find("isn't in its list", exact=False), words(); shot("schedule-refused"); back(); back(); wait("Map tools")

@test
def a_broken_schedule_hiding_the_others_says_so():
    cloud(f"broken-sched/{T20}"); launch(); wait("Map tools", 20); settings(); reach("18:45"); wait("may be hiding your other schedules", exact=False); assert not find("10:30"), words(); shot("schedule-broken")
    tap("18:45"); wait("Edit schedule"); shot("schedule-broken-open"); tap_at(*reach("Delete schedule").middle); wait("10:30", 30); back(); wait("Map tools")

@test
def debugging_records_and_shares():
    go_home(); tap("Settings"); wait("Profiles"); n = reach("Debugging mode"); assert not find("Share the record"), words(); shot("debug-off"); tap_at(*n.middle); reach("Share the record"); reach("Note a problem", up=True)
    tap("Note a problem"); wait("What went wrong?"); tap("Note"); type_in("schedule"); shot("debug-note"); tap("Save"); time.sleep(3); reach("Share the record"); shot("debug-on")
    launch(); wait("Map tools", 20); home = adb("shell", "ls", f"/sdcard/Android/data/{APP}/files/debug"); assert "debug.log" in home, home
    text = adb("shell", "cat", f"/sdcard/Android/data/{APP}/files/debug/debug.log"); assert "NOTE    schedule" in text and "started. Floorplan" in text and "getSched_V2" in text, text[-2000:]
    assert "test@example.com" not in text and "t20-0001" not in text, "private details in the record"
    go_home(); tap("Settings"); wait("Profiles"); tap_at(*reach("Share the record").middle); wait("floorplan-debug-", 20, exact=False); shot("debug-share"); back(); time.sleep(1)
    tap_at(*reach("Delete the record").middle); wait("Delete the record?"); shot("debug-delete"); tap("Delete"); time.sleep(1); tap_at(*reach("Debugging mode", up=True).middle); time.sleep(3); back(); pick("T20 Omni")

@test
def scenarios_are_named_on_the_main_screen():
    clear_rooms(); tap("scenarios", exact=True); wait("Weeknight"); shot("scenario-direct"); tap("Weeknight"); wait("Start Weeknight"); aim(); tap("Whole home"); wait("Clean whole home")

@test
def rooms_can_be_renamed_split_and_merged():
    tap("Map tools"); tap("Edit rooms"); wait("Tap one room"); left, right, y = wait("Kitchen", exact=True).middle[0], wait("Dining", exact=True).middle[0], wait("Lounge", exact=True).middle[1]
    room("Lounge"); wait("Rename Lounge"); tap("Rename Lounge"); tap("Lounge"); type_in("2"); tap("Save"); until(lambda: state()["rooms"]["2"][0] != "Lounge", "not renamed"); wait("Tap one room", 20)
    n = len(state()["rooms"]); tap_at(right, y); time.sleep(.5); tap("Split"); shot("split"); tap("Split room"); wait("Tap one room", 20); assert len(state()["rooms"]) == n + 1
    time.sleep(1.5); tap_at(left, y); time.sleep(.5); tap_at(right, y); wait("Merge 2 rooms"); shot("merge"); tap("Merge 2 rooms"); wait("Tap one room", 20); assert len(state()["rooms"]) == n
    back(); wait("Map tools")

@test
def adds_renames_and_removes_a_robot():
    go_home(); swipe(540, 1700, 540, 700); tap("Add a robot"); wait("Which Wi-Fi"); shot("add-wifi")
    tap("Wi-Fi name"); type_in("Home"); adb("shell", "input", "keyevent", "61"); type_in("correct-horse"); back(); tap("Next"); wait("RESET", exact=False); shot("add-reset")
    robot_hotspot(); tap("Connect to robot"); choose_network(); wait("Robot name", 60, exact=True); shot("add-done")
    got = sent("SetApConfig")[-1]["data"]; assert got["s"] == "Home" and got["p"] == "correct-horse" and got["u"] == "u0001" and json.loads(got["i"])["a"] == "US", got  # the emulator's region
    tap("Save name"); wait("Open New Ozmo"); wait("Photo of DEEBOT OZMO 950", 20); time.sleep(1); shot("home-three"); open_map("New Ozmo"); tap("New Ozmo settings"); tap_at(*reach("Remove from account").middle); wait("Remove New Ozmo?"); tap("Remove"); wait("Open T20 Omni", 20); gone("New Ozmo"); launch(); wait("Map tools", 20)

@test
def ozmo_has_the_same_screen_without_t20_controls():
    pick("Ozmo 920"); wait("Rumpus"); time.sleep(1); shot("ozmo"); w = words(); assert not {"with edges", "no edges", "Vacuum and mop"} & set(w), w
    aim(); assert not find("Housekeeper"), words(); back(); room("Rumpus"); wait("once"); tap("Clean Rumpus"); wait("Pause"); assert last("clean", OZMO)["type"] == "spotArea"; settle(OZMO)
    wait("Clean "); clear_rooms(); assert not find("once"), words()
    tap("Ozmo 920 settings"); wait("Resume after charging"); shot("ozmo-settings"); w = words(); assert "Station" not in w and "Edge deep clean" not in w
    tap_at(*reach("Cleaning history").middle); wait("m\u00B2 in"); assert sent("GetCleanLogs", OZMO); back(); back(); pick("T20 Omni")

@test
def change_from_another_phone_shows_here():
    cloud(f"robot/{T20}/obey"); cloud(f"robot/{T20}/other-phone/setSpeed/%7B%22speed%22%3A1000%7D"); wait("quiet suction")
    cloud(f"robot/{T20}/battery/47"); wait("47%")
    cloud(f"robot/{T20}/other-phone/clean/%7B%22act%22%3A%22start%22%2C%22type%22%3A%22auto%22%7D"); wait("Pause"); settle()

@test
def schedule_switch_works_from_the_list():
    settings(); n = reach("10:30 schedule"); was = next(x for x in state()["sched"] if x["sid"] == "1"); tap_at(*n.middle)
    until(lambda: next(x for x in state()["sched"] if x["sid"] == "1")["enable"] == 1 - was["enable"], "schedule did not switch"); time.sleep(1); back(); wait("Map tools")

@test
def neo_shows_only_what_it_has():
    cloud("add-neo/eyfj07"); launch(to_map=False); wait("Photo of DEEBOT NEO 2.0", 30); time.sleep(1); shot("neo-home"); swipe(540, 1700, 540, 900); time.sleep(.6); open_map("Neo"); wait("Rumpus"); time.sleep(1); shot("neo-map")
    w = words(); assert not {"with edges", "no edges", "once", "Vacuum and mop"} & set(w), w
    tap("Map tools"); wait("Rotate map"); w = words(); shot("neo-tools"); assert not {"Edit rooms", "No-go and no-mop areas", "Send to a spot", "Find position on map"} & set(w) and not any(x.startswith("Switch to") for x in w), w
    back(); wait("Rumpus")
    aim(); w = words(); assert "Housekeeper" not in w and "Zone" not in w, w; back()
    room("Rumpus"); tap("standard suction"); tap("Max"); tap("medium water"); w = words(); assert "Very high" not in w and "High" in w, w; shot("neo-options"); tap("High"); tap("Clean Rumpus"); wait("Pause", 20); assert last("40007", "neo-0001")["cleanValues"] == [1] and state("neo-0001")["neo"]["fanMode"] == "strong"
    time.sleep(6); shot("neo-cleaning"); tap("Pause"); wait("Paused"); tap("Return to dock"); wait("Returning to dock"); quick(200); wait("Charging", 40); quick(1)
    tap("Neo settings"); wait("Cleaning", exact=True); w = words(); shot("neo-settings"); assert "Station" not in w and "Schedules" not in w, w
    n = reach("Lock the robot's buttons"); tap_at(*n.middle); until(lambda: state("neo-0001")["neo"]["childLock"], "child lock"); time.sleep(2); back(); pick("T20 Omni")

@test
def history_shows_where_the_neo_went():
    cloud("reset"); cloud("add-neo/eyfj07"); launch(clear=True); sign_in(robot=None); wait("Open T20 Omni", 40); swipe(540, 1900, 540, 400); time.sleep(.6); open_map("Neo"); wait("Rumpus", 20)
    assert not find("standard clean"), "the Neo has no such choice"
    room("Rumpus"); tap("Clean Rumpus"); wait("Pause", 20); quick(60); until(lambda: state("neo-0001")["state"] == "idle", "never came back", 90); quick(1); wait("Charging", 20)
    tap("Neo settings"); wait("Cleaning", exact=True); tap_at(*reach("Cleaning history").middle); wait("Map of this clean", 20); time.sleep(1); shot("history-neo")
    tap("Map of this clean"); wait("Where Neo went"); time.sleep(2); shot("history-neo-map"); back(); wait("Cleaning history")
    cloud("missed-clean/neo-0001"); launch(to_map=False); wait("Open ", 40); swipe(540, 1900, 540, 400); time.sleep(.6); open_map("Neo"); wait("Rumpus", 20); time.sleep(3)
    tap("Neo settings"); tap_at(*reach("Cleaning history").middle); wait("Before ", 20); time.sleep(1); shot("history-neo-missed")
    cloud("reset"); launch(clear=True); sign_in(); wait("Kitchen", 40)
    settings(); tap_at(*reach("Cleaning history").middle); wait("Map of this clean", 20); shot("history-picture"); tap("Map of this clean"); time.sleep(1); shot("history-picture-map"); back(); back(); back(); wait("Map tools")

@test
def map_stays_after_a_restart():
    cloud("reset"); launch(clear=True); sign_in(); wait("Kitchen", 40); time.sleep(7)
    cloud(f"map-quiet/{T20}/4"); launch(); wait("Last saved map", 30); assert find("Kitchen", exact=False), words(); shot("map-remembered")
    until(lambda: not find("Last saved map", exact=False), "never got the current map", 80); assert find("Kitchen", exact=False); room("Kitchen"); wait("Clean Kitchen")
    cloud("reset"); cloud(f"map-quiet/{T20}/9"); launch(clear=True); sign_in(); wait("The map didn't load", 60); shot("map-unread"); wait("Kitchen", 120)
    cloud("reset"); launch(clear=True); sign_in(); wait("Kitchen", 40)

@test
def n20_shows_only_what_it_has():
    cloud("reset"); cloud("add-n20/yes"); launch(clear=True); sign_in(robot=None); wait("Open T20 Omni", 40); swipe(540, 1900, 540, 400); time.sleep(.6); open_map("N20"); wait("Clean ", 20)
    tap("N20 settings"); wait("Cleaning", exact=True); time.sleep(1); shot("n20-settings"); seen = set()
    for i in range(8):
        seen |= set(words()); swipe(540, 1900, 540, 900); time.sleep(.6)
        if i == 1: shot("n20-settings-2")
    assert not {"Station", "Empty dustbin", "Wash mop pads", "Dry mop pads", "Drying time", "Wash pads during a clean", "Empty the dustbin automatically", "Obstacle detection", "YIKO voice assistant", "Edge deep clean", "Dust bag"} & seen, seen
    assert {"Schedules", "Add schedule", "More suction on carpet", "Lock the robot's buttons"} <= seen, seen
    back(); aim(); tap("Housekeeper"); tap("Start Housekeeper"); wait("Pause", 20); assert last("clean_V2", "n20-0001")["content"]["type"] == "entrust"
    cloud("reset"); cloud("add-n20/ignored"); launch(clear=True); sign_in(robot=None); wait("Open T20 Omni", 40); swipe(540, 1900, 540, 400); time.sleep(.6); open_map("N20"); wait("Clean ", 20)
    aim(); tap("Housekeeper"); tap("Start Housekeeper"); wait("didn't start Housekeeper", 30); shot("n20-no-housekeeper"); assert not find("Start Housekeeper")

@test
def silent_robot_never_loads_forever():
    cloud("add-mute"); launch(to_map=False); wait("Open T20 Omni", 30); swipe(540, 1900, 540, 400); time.sleep(.6); wait("Not answering", 40); wait("Ask again"); shot("silent-home"); open_map("Mystery"); wait("The map will show once the robot answers."); shot("silent-map"); n = find("Clean whole home"); before = len(sent("40001", "mute-001")); tap_at(*n.middle); time.sleep(1); assert len(sent("40001", "mute-001")) == before
    assert "Loading the map" not in words() and "Checking its status" not in words(), words(); tap("Mystery settings"); wait("The robot isn't answering", exact=False); shot("silent-settings"); back(); pick("T20 Omni")

@test
def one_failed_message_does_not_mean_offline():
    cloud("reject-next/getBattery"); launch(); wait("Map tools", 20); assert not find("Not connected to Wi-Fi", exact=False)

@test
def shows_offline_only_when_confirmed_and_recovers():
    cloud(f"robot/{T20}/offline"); clear_rooms(); room("Kitchen"); tap("Clean Kitchen"); wait("isn't connected to Wi-Fi"); wait("Not connected to Wi-Fi", 15); shot("offline")
    go_home(); shot("home-offline"); assert len([w for w in words() if w.startswith("Not connected")]) == 1, words(); tap_in("T20 Omni", "Reconnect"); wait("Reconnect T20 Omni"); back(); open_map()
    cloud(f"robot/{T20}/online"); gone("Not connected to Wi-Fi", 45)

@test
def survives_dropped_live_updates():
    n = len(sent("mqtt-connect")); cloud("drop-mqtt"); until(lambda: len(sent("mqtt-connect")) > n, "did not reconnect", 20); assert not find("Reconnecting", exact=False)

@test
def works_when_live_updates_are_blocked():
    cloud("refuse-mqtt/on"); time.sleep(2); clear_rooms(); room("Kitchen"); edges(False); tap("Clean Kitchen"); wait("Pause", 20); tap("Pause"); wait("Paused", 15); tap("End clean"); wait("Stopped", 15)
    cloud("refuse-mqtt/off"); n = len(sent("mqtt-connect")); until(lambda: len(sent("mqtt-connect")) > n, "live updates never came back", 90)

@test
def renews_expired_token_without_signing_out():
    before = len(sent("loginByItToken")); logins = len(sent("user/login2")); cloud("expire-tokens"); clear_rooms(); room("Dining"); tap("Clean Dining"); wait("Pause", 20)
    assert len(sent("loginByItToken")) > before and len(sent("user/login2")) == logins; settle()

@test
def recovers_from_server_errors():
    cloud("http-fail/6"); launch(); wait("Map tools", 60); wait("Kitchen", 30)

@test
def one_persistent_connection():
    """Checked before airplane mode, which leaves a dead socket on the server side."""
    ids = {e["data"] for e in sent("mqtt-connect")}; assert len(ids) == len({i.split("@")[0] for i in ids}), ids; assert not sent("mqtt-takeover"), sent("mqtt-takeover")

@test
def phone_offline_is_not_robot_offline():
    adb("shell", "cmd", "connectivity", "airplane-mode", "enable")
    try: wait("This phone is offline", 20); shot("phone-offline"); assert not find("Not connected to Wi-Fi", exact=False)
    finally: adb("shell", "cmd", "connectivity", "airplane-mode", "disable")
    gone("This phone is offline", 40)

@test
def fault_is_explained():
    cloud(f"robot/{T20}/fault/109"); wait("Main brush is tangled"); shot("fault"); cloud(f"robot/{T20}/fault/0"); gone("Main brush is tangled")

@test
def finished_alert_with_app_closed():
    clear_rooms(); room("Kitchen"); tap("Clean Kitchen"); wait("Pause"); time.sleep(2); adb("shell", "input", "keyevent", "3"); quick(200)
    until(lambda: "is back on the dock" in adb("shell", "dumpsys", "notification", "--noredact"), "no finished alert", 60); quick(1); launch(); wait("Map tools", 20)

@test
def signs_out_and_revoked_login_is_explained():
    cloud("revoke-account"); launch(); wait("Ecovacs ended your last session", 30); shot("expired"); assert find("test@example.com")

@test
def resets_a_forgotten_password():
    tap("Forgot your password?"); wait("Ecovacs will email you a code"); assert find("test@example.com") and not find("Settings"); shot("reset-email"); n = len(sent("user/login2")); tap("Send code"); wait("Enter the code sent to")
    tap("Code"); type_in("000000"); tap("New password"); type_in("robots"); back(); assert not wait("Change password").enabled or not sent("user/checkEmailVerifyByScene")
    tap("New password"); type_in("Clean12"); back(); time.sleep(.4); shot("reset-code"); tap("Change password"); wait("That code didn't work"); shot("reset-refused")
    tap("Send a new code"); wait("New code sent"); tap("Code"); type_in("654321"); back(); tap("Change password"); wait("Open T20 Omni", 40); assert len(sent("user/login2")) == n + 1

@test
def resets_from_settings_and_stays_signed_in():
    app_settings(); tap("Reset password"); wait("Ecovacs will email a code to test@example.com"); tap("Send code"); wait("Enter the code sent to"); tap("Code"); type_in("654321"); tap("New password"); type_in("Second34"); back()
    n = len(sent("mqtt-connect")); mark = time.time(); tap("Change password"); wait("Your password has been changed", 30); time.sleep(.5); shot("reset-done"); until(lambda: len(sent("mqtt-connect")) > n, "did not reconnect", 20); assert not sent("mqtt-takeover", since=mark)
    tap("Done"); wait("Add a profile"); back(); wait("Open T20 Omni"); tap_in("T20 Omni", "Clean all"); wait("Pause", 20); settle(); launch(); wait("Map tools", 20)

if __name__ == "__main__":
    only = sys.argv[1] if len(sys.argv) > 1 else ""
    if only.startswith("from:"):
        names = [t.__name__ for t in tests]; tests = tests[names.index(only[5:]):]; only = ""
        cloud("speed/1")
    bad = []
    if len(sys.argv) == 1: cloud("reset")
    for t in tests:
        if only not in t.__name__: continue
        try: t(); print("ok  ", t.__name__, flush=True)
        except Exception as e:
            bad.append(t.__name__); shot("FAIL-" + t.__name__); print("FAIL", t.__name__, "|", str(e)[:500] or traceback.format_exc()[-500:], flush=True)
            quick(200); time.sleep(3); launch(); time.sleep(3); quick(1)
    print(f"{len([t for t in tests if only in t.__name__]) - len(bad)} passed, {len(bad)} failed")
