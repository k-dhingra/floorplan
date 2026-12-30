"""Simulated Ecovacs cloud with a T20 Omni and an Ozmo 920, for testing on an emulator.

    python fakecloud/server.py            HTTP 8007, MQTT 1883, control 8009, all on 127.0.0.1

It proves what the app sends and how it reacts. It cannot prove how a real robot behaves.
Lines marked ASSUMED follow neither reference library.
"""
import zlib
import argparse, base64, hashlib, json, math, socketserver, struct, sys, threading, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qsl, unquote, urlparse

sys.path.insert(0, str(Path(__file__).parent))
from home import homes, pack, squeeze

EMAIL, PASSWORD, CODE = "test@example.com", "robots", "123456"
OTHER, RESET_CODE = "beach@example.com", "654321"
UIDS = {EMAIL: "u-long-0001", OTHER: "u-long-0002"}
USERS = {"u-long-0001": "u0001", "u-long-0002": "u0002"}
LOGIN = ("1520391301804", "6c319b2a5cd3e66e39159c2e28f2fce9")
AUTH = ("1520391491841", "77ef58ce3afbe337da74aa8c5ab963a9")
UNSUPPORTED = (20003, "rcp not support")


from cryptography.hazmat.primitives import serialization
from cryptography.hazmat.primitives.asymmetric import padding as rsa_padding, rsa
KEY = rsa.generate_private_key(65537, 2048)


def public_key(): return base64.b64encode(KEY.public_key().public_bytes(serialization.Encoding.DER, serialization.PublicFormat.SubjectPublicKeyInfo)).decode()
def unlock(text): return KEY.decrypt(base64.b64decode(text), rsa_padding.PKCS1v15()).decode()


def picture():
    """A small plan as Ecovacs might draw one: grey rooms with a blue path."""
    w, h = 120, 90
    rows = b"".join(b"\0" + b"".join(bytes((90, 170, 190) if (y // 6) % 2 and 12 < x < 70 and 10 < y < 80 else (225, 230, 232) if 6 < x < 114 and 6 < y < 84 and x != 74 else (255, 255, 255)) for x in range(w)) for y in range(h))
    def chunk(kind, data): return struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", w, h, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(rows)) + chunk(b"IEND", b"")


class Bot:
    map_quiet = 0  # Questions about the map that still go unanswered.
    unbuilt = False  # The map in use is marked unfinished, as in deebot-client's captured messages.
    def __init__(self, cloud, did, clazz, nick, model, home):
        self.cloud, self.did, self.clazz, self.nick, self.model, self.home = cloud, did, clazz, nick, model, home
        self.t20 = clazz == "p1jij8"
        self.new_sched = clazz != "vi829v"
        self.multi = 0
        self.owner = "u0001"
        self.res = "Gy2C"
        self.online, self.battery, self.fault = True, 83.0, 0
        self.state, self.motion, self.station = "idle", "", 0
        self.charging, self.pos, self.angle = True, (0.0, 0.0), 180.0
        self.path, self.trace, self.area, self.time, self.kind = [], [(0, 0)], 0.0, 0.0, "auto"
        self.totals = {"area": 5420, "time": 391500, "count": 183}
        self.ignore = set()  # settings the robot acknowledges but does not change
        self.settings = {
            "Speed": {"speed": 0}, "WaterInfo": {"enable": 1, "amount": 2}, "BreakPoint": {"enable": 1}, "CarpertPressure": {"enable": 1},
            "Volume": {"volume": 5, "total": 10}, "Block": {"enable": 0, "start": "22:00", "end": "07:00"}, "Ota": {"supportAuto": 1, "autoSwitch": 0, "ver": "1.7.8"},
        }
        if self.t20:
            self.settings |= {
                "WorkMode": {"mode": 0}, "CustomAreaMode": {"sweepMode": 0}, "CleanCount": {"count": 1}, "BorderSpin": {"enable": 0, "type": 1}, "CleanPreference": {"enable": 0},
                "TrueDetect": {"enable": 1}, "ChildLock": {"on": 0}, "VoiceSimple": {"on": 1}, "VoiceAssistantState": {"enable": 1},
                "AutoEmpty": {"enable": 1, "frequency": "auto"}, "WashInfo": {"interval": 15}, "DryingDuration": {"duration": 120}, "CarpetInfo": {"mode": 0},
            }
            self.settings["WashInfo"]["mode"] = 1
        self.voice = {"enable": 1, "type": "EN", "vid": "default", "downloads": [{"status": "idle", "progress": 0, "type": "EN", "vid": "default"}]}
        self.voice_works, self.update_works, self.update, self.version = True, True, None, "1.7.8"
        self.scenes = [{"name": "Weeknight", "qcid": "5773", "type": 1, "mid": home.map_id, "content": "1,3,,1,0,30,1,0;1,2,,1,0,30,1,0"}, {"name": "Upstairs only", "qcid": "5469", "type": 1, "mid": "1298761990", "content": "1,0,,1,0,30,0,0"},
                       {"name": "Patrol", "qcid": "7001", "type": 2, "mid": home.map_id, "content": ""},
                       {"name": "Old rooms", "qcid": "7002", "type": 1, "state": 1, "mid": home.map_id, "content": "1,9,,1,0,30,1,0"}]
        self.sched_style, self.sched_before, self.scene_style = "", None, ""
        self.care = {}  # room number to "passes,suction,water"
        self.life = {"brush": [9000, 18000], "sideBrush": [1000, 9000], "heap": [6200, 9000]}
        if self.t20:
            self.life |= {"roundMop": [7000, 9000], "unitCare": [120, 1800], "dustBag": [40, 60]}
        self.sched = [{"sid": str(i), "enable": on, "repeat": rep, "hour": h, "minute": m, "mid": home.map_id, "trigger": "app", "keep": "me", "content": {"name": "clean", "jsonStr": json.dumps(what)}}
                      for i, on, rep, h, m, what in ((1, 1, "0101010", 10, 30, {"type": "spotArea", "content": "0,3"}), (2, 0, "0000000", 9, 0, {"type": "auto"}))]
        now = int(time.time())
        self.logs = [{"id": f"{did}-{i}", "ts": now - 86400 * (i + 1) - 3600 * i, "last": 2700 - 300 * i, "area": 48 - 7 * i, "imageUrl": "", "type": "spotArea", "stopReason": 2 if i == 2 else 1} for i in range(5)]

    # -- what a robot answers --

    def run(self, name, data):
        topic = name[3:].removesuffix("_V2")
        if name == "getCachedMapInfo" and self.map_quiet: self.map_quiet -= 1; return 5, "busy", None
        if name in self.cloud.reject:
            self.cloud.reject.remove(name)
            return 5, "busy", None
        if name.startswith("set") and topic in self.settings:
            if topic not in self.ignore:
                self.settings[topic] |= data
                if topic in ("Volume", "BorderSpin"): self.push("on" + topic, self.settings[topic])
            return 0, "ok", None
        if name.startswith("get") and topic in self.settings and topic != "Ota":
            return 0, "ok", self.settings[topic]
        handler = getattr(self, "do_" + name, None)
        return handler(data) if handler else (*UNSUPPORTED, None)

    def ok(self, data=None):
        return 0, "ok", data

    def do_getBattery(self, _): return self.ok({"value": int(self.battery), "isLow": int(self.battery < 15)})
    def do_getChargeState(self, _): return self.ok({"isCharging": int(self.charging), "mode": "slot"})
    def do_getError(self, _): return self.ok({"code": [self.fault]})
    def do_getStats(self, _): return self.ok({"area": int(self.area), "time": int(self.time), "cid": "111", "type": self.kind})
    def do_getTotalStats(self, _): return self.ok(self.totals)
    def do_getNetInfo(self, _): return self.ok({"ip": "192.168.1.60", "ssid": "Home", "rssi": "-52", "mac": "02:00:00:00:00:01"})
    def do_getMultiMapState(self, _): return self.ok({"enable": self.multi})
    def do_setMultiMapState(self, data): self.multi = data["enable"]; return self.ok()

    # ASSUMED, on the unkind side: with multi-floor maps off, a finished quick map replaces what was there.
    # Three maps are kept; a fourth is temporary, at index 3 (official app, multimap_v3).
    def mapped(self):
        new = str(1300000000 + len(self.home.maps) + int(time.time()) % 100000 * 10); old = self.home.maps if self.multi else []
        self.home.maps = old[:3] + [(new, "")]; self.home.map_id = new
        self.push("onCachedMapInfo", self.do_getCachedMapInfo(None)[2])

    def do_setCachedMapInfo(self, data):
        maps, act, mid = self.home.maps, data["act"], data["mid"]
        if mid not in dict(maps): return 1, "no such map", None
        if act == "mod": self.home.maps = [(m, data["name"] if m == mid else n) for m, n in maps]
        elif act == "del":
            self.home.maps = [x for x in maps if x[0] != mid]
            if self.home.map_id == mid: self.home.map_id = self.home.maps[0][0] if self.home.maps else "0"
        elif act == "replace":
            if len(maps) < 4 or maps[3][0] != mid or data["reMid"] == mid: return 1, "not temporary", None
            self.home.maps = [maps[3] if x[0] == data["reMid"] else x for x in maps[:3]]
            if self.home.map_id == data["reMid"]: self.home.map_id = mid
        else: return 1, "fail", None
        return self.ok()
    def do_playSound(self, _): return self.ok()

    # Voices and firmware follow the official app: deebot_voice_v2 and ota_info_v2.
    def do_getVoice(self, _): return self.ok(self.voice) if self.new_sched else (*UNSUPPORTED, None)
    def do_setVoice(self, data):
        if set(data) != {"enable", "md5", "size", "type", "url", "vid"} or not isinstance(data["size"], str) or data["md5"] != hashlib.md5(data["url"].encode()).hexdigest(): return 5, "bad format", None
        self.fetching = [data, 0]; return self.ok()
    def do_getOta(self, _):
        if not self.new_sched: return (*UNSUPPORTED, None)
        return self.ok(self.settings["Ota"] | {"ver": self.version, "status": "idle"} | (self.update or {}))
    def do_ota(self, data):
        if data != {"act": "start"}: return 5, "bad format", None
        if self.update_works: self.update = {"status": "downloading", "progress": 1, "result": 0}; self.push("onOta", self.do_getOta(None)[2])
        return self.ok()
    def background(self):
        """Fetching a voice or firmware, a step a second."""
        if getattr(self, "fetching", None):
            data, n = self.fetching; self.fetching[1] += 25
            done = n >= 75; status = ("dld" if done else "dl") if self.voice_works else "error"
            self.voice = self.voice | {"downloads": [{"status": status, "progress": min(n + 25, 100), "type": data["type"], "vid": data["vid"]}]} | ({"vid": data["vid"], "type": data["type"]} if status == "dld" else {})
            if status != "dl": self.fetching = None
            self.push("onVoice", self.voice)
        if self.update:
            u = self.update
            if u["status"] == "downloading": u["progress"] += 20; u["status"] = "upgrading" if u["progress"] > 100 else "downloading"; u["steps"] = 0
            elif u["status"] == "upgrading": u["steps"] += 1
            if u.get("steps", 0) > 4: self.update, self.version = None, "1.9.2"
            self.push("onOta", self.do_getOta(None)[2])

    def do_getQuickCommand(self, data):
        if not self.t20: return (*UNSUPPORTED, None)
        return self.scenes_told(data)
    def scenes_told(self, data):
        """One list for each saved map, which is how the official app reads the answer. The map in use need not come first."""
        if self.scene_style == "refused": return 5, "bad format", None
        kind = (data or {}).get("type")
        # ASSUMED, all of these: no T20's answer has been seen. Each is a way it could keep a scenario out of sight.
        if self.scene_style == "silent" or self.scene_style in ("quiet-type", "hang-type") and kind != "1,2": return None, "", None  # Says nothing at all. A real T20 did this to type 1,2,4; that it answers 1,2 is assumed.
        if self.scene_style == "older-type" and kind != "1,2": return self.ok([{"mid": self.home.map_id, "sort": "", "array": []}])  # Doesn't know type 4 and says so with an empty list.
        if self.scene_style == "bare": return (5, "bad format", None) if kind else self.ok({"mid": self.home.map_id, "sort": "", "array": [s for s in self.scenes if s["mid"] == self.home.map_id]})  # How the official app's camera page asks.
        if self.scene_style == "flat": return self.ok([s | {"qcid": int(s["qcid"]), "mid": int(s["mid"])} for s in self.scenes])
        if self.scene_style == "home-only": return self.ok({"list": self.scenes}) if kind == "1,2,3" else self.ok([])  # Only for a question this app has never heard of.
        if self.scene_style == "no-content": return self.ok([{"mid": self.home.map_id, "array": [{"name": "Weeknight", "qcid": 5773}]}])
        if self.scene_style == "invalid": return self.ok([{"mid": self.home.map_id, "sort": "", "array": [s for s in self.scenes if s.get("state")]}])
        if self.scene_style == "elsewhere": return self.ok([{"mid": s["mid"], "sort": "", "array": [s]} for s in self.scenes if s["mid"] != self.home.map_id])
        if self.scene_style == "none": return self.ok([])
        if kind not in (("1,2",) if self.scene_style == "old" else ("1,2", "1,2,4")): return 5, "bad format", None
        kinds = kind.split(","); mids = sorted({s["mid"] for s in self.scenes}, key=lambda m: m == self.home.map_id)
        return self.ok([{"mid": m, "sort": "", "array": [s for s in self.scenes if s["mid"] == m and str(s["type"]) in kinds]} for m in mids])
    def do_setRelocationState(self, _): return self.ok()

    def do_getLifeSpan(self, wanted): return self.ok([{"type": t, "left": self.life[t][0], "total": self.life[t][1]} for t in wanted if t in self.life])

    def do_resetLifeSpan(self, data):
        self.life[data["type"]][0] = self.life[data["type"]][1]
        return self.ok()

    # Newer robots answer only the _V2 pair, whose jsonStr nests what to clean one level deeper (official app, SchedV2).
    def do_getSched(self, _): return (*UNSUPPORTED, None) if self.new_sched else self.ok(self.sched_told())
    def do_getSched_V2(self, data):
        if not self.new_sched: return (*UNSUPPORTED, None)
        assert data in ({"type": 1}, {"type": 0}), data  # 0 is what the official app's voice assistant asks.
        if any("jsonStr" not in x["content"] for x in self.sched_told()): return self.ok(self.sched_told())
        return self.ok([x | {"content": {"name": x["content"]["name"], "jsonStr": json.dumps(self.nest(json.loads(x["content"]["jsonStr"])))}} for x in self.sched_told() if data["type"] == 0 or self.sched_style != "typed" or "qcClean" not in x["content"]["jsonStr"]])

    def sched_told(self):
        """ASSUMED ways a real robot may tell a saved schedule back: rooms in its own order, no days for a single run, or late."""
        def told(x):
            what = json.loads(x["content"]["jsonStr"])
            if self.sched_style == "sorted" and "content" in what: what["content"] = ",".join(sorted(what["content"].split(","), key=int))
            x = x | {"content": x["content"] | {"jsonStr": json.dumps(what)}}
            return x | {"repeat": ""} if self.sched_style == "blank-once" and x["repeat"] == "0000000" else x
        if self.sched_style == "late" and self.sched_before and time.time() < self.sched_before[0]: return self.sched_before[1]
        # Seen on a real T20: an entry without instructions is all it lists until that one is deleted.
        broken = [x for x in self.sched if "jsonStr" not in x["content"]]
        return broken or [told(x) for x in self.sched]

    @staticmethod
    def nest(what):
        """As captured from schedules made in ECOVACS HOME on an X8: openhab/openhab-addons issue 19198."""
        if "type" not in what: return what
        return {"content": {"type": what["type"]} | ({"value": what["content"]} if "content" in what else {}) | ({"name": what["name"]} if "name" in what else {}), "router": "plan"}

    def do_setSched_V2(self, data):
        if not self.new_sched: return (*UNSUPPORTED, None)
        if data["act"] == "del": return self.save_sched(data)
        inner = json.loads(data["content"]["jsonStr"]); what = inner["content"]
        if set(inner) - {"content", "router"} or set(what) - {"type", "value", "subtype", "areaName", "name"}: return 5, "bad format", None
        # ASSUMED: every schedule captured from a real robot has this. A T20 said OK to schedules without it and didn't list them.
        if inner.get("router") != "plan": return self.ok()
        flat = {"type": what["type"]} | ({"content": what["value"]} if "value" in what else {}) | ({"name": what["name"]} if "name" in what else {})
        return self.save_sched(data | {"content": {"name": data["content"]["name"], "jsonStr": json.dumps(flat)}})

    def do_setSched(self, data): return (*UNSUPPORTED, None) if self.new_sched else self.save_sched(data)
    def save_sched(self, data):
        data = dict(data); act = data.pop("act"); act == "del" or json.loads(data["content"]["jsonStr"])
        if self.sched_style == "ignored": return self.ok()
        self.sched_before = time.time() + 4, list(self.sched)
        self.sched = [x for x in self.sched if x["sid"] != data["sid"]] + ([] if act == "del" else [data])
        return self.ok()

    def do_setMapSet(self, data):
        if data.get("act") != "merge" or data["type"] != "ar": return 1, "fail", None
        ids = [int(x["mssid"]) for x in data["subsets"]]; rooms = self.home.rooms; parts = [rooms.pop(i) for i in ids]
        rooms[min(ids)] = (parts[0][0], parts[0][1], min(p[2] for p in parts), min(p[3] for p in parts), max(p[4] for p in parts), max(p[5] for p in parts))
        return self.ok()

    def do_setMapSet_V2(self, data):
        if not self.t20: return (*UNSUPPORTED, None)
        for x in data["subsets"]: self.edit_room(x)
        return self.ok()

    def edit_room(self, x):
        i = int(x["mssid"]); name, kind, l, b, r, t = self.home.rooms[i]
        if x["act"] == "mod":
            count, speed, amount = map(int, x["cleanset"].split(",")); assert count in (1, 2) and speed in (1000, 0, 1, 2) and amount in (1, 2, 3, 4), x
            self.care[i] = x["cleanset"]; return
        if x["act"] == "rename": self.home.rooms[i] = (x["name"], kind, l, b, r, t); return
        (x1, y1), (x2, y2) = [tuple(map(int, p.split(","))) for p in x["value"].split(";")]
        new = max(self.home.rooms) + 1
        if abs(x1 - x2) < abs(y1 - y2): m = (x1 + x2) // 2; self.home.rooms[i] = (name, kind, l, b, m, t); self.home.rooms[new] = ("", 0, m, b, r, t)
        else: m = (y1 + y2) // 2; self.home.rooms[i] = (name, kind, l, b, r, m); self.home.rooms[new] = ("", 0, l, m, r, t)

    def info(self):
        if self.state != "clean":
            return {"trigger": "app", "state": self.state}
        return {"trigger": "app", "state": "clean", "cleanState": {"id": "122", "router": "plan", "type": self.kind, "motionState": self.motion}}

    def do_getCleanInfo(self, _): return self.ok(self.info())
    def do_getCleanInfo_V2(self, _): return self.ok(self.info()) if self.t20 else (*UNSUPPORTED, None)

    def where(self):
        dx, dy = getattr(self, "dock", (0, 0))
        return {"deebotPos": {"x": round(self.pos[0]), "y": round(self.pos[1]), "a": round(self.angle), "invalid": 0}, "chargePos": [{"x": dx, "y": dy, "a": 180, "invalid": 0}]}

    def do_getPos(self, _): return self.ok(self.where())

    def do_getMapTrace(self, data):
        start = int(data["traceStart"])
        part = self.trace[start:start + int(data["pointCount"])]
        raw = b"".join(struct.pack("<hhB", round(x / 10), round(y / 10), 0) for x, y in part)
        return self.ok({"tid": "1", "totalCount": len(self.trace), "traceStart": start, "pointCount": len(part), "traceValue": squeeze(raw) if raw else ""})

    def do_getCachedMapInfo(self, _):
        return self.ok({"enable": 1, "info": [{"mid": m, "index": i, "status": 1, "using": int(m == self.home.map_id), "built": int(not (self.unbuilt and m == self.home.map_id)), "name": n, "angle": 0} for i, (m, n) in enumerate(self.home.maps)]})

    def do_getMajorMap(self, _):
        return self.ok({"mid": self.home.map_id, "pieceWidth": 100, "pieceHeight": 100, "cellWidth": 8, "cellHeight": 8, "pixel": 50, "value": ",".join(map(str, self.home.sums)), "type": "ol"})

    def do_setMajorMap(self, data):
        if data["mid"] not in dict(self.home.maps): return 1, "no such map", None
        self.home.map_id = data["mid"]
        return self.ok()

    def do_getMinorMap(self, data):
        return self.ok({"mid": self.home.map_id, "pieceIndex": data["pieceIndex"], "type": "ol", "pieceValue": self.home.pieces[data["pieceIndex"]]})

    def do_getMapSet(self, data):
        ids = self.home.rooms if data["type"] == "ar" else self.home.bounds[data["type"]]
        return self.ok({"type": data["type"], "count": len(ids), "mid": data["mid"], "msid": "8", "subsets": [{"mssid": str(i)} for i in ids]})

    def do_getMapSubSet(self, data):
        i = int(data["mssid"]); base = {"type": data["type"], "mssid": str(i), "mid": data["mid"]}
        if data["type"] != "ar":
            return self.ok(base | {"value": str(self.home.bounds[data["type"]][i])})
        name, kind, l, b, r, t = self.home.rooms[i]
        # The T20 compresses outlines; the 920 sends plain text.
        shape = {"value": squeeze(self.home.outline(i).encode()), "compress": 1} if self.t20 else {"value": self.home.outline(i)}
        return self.ok(base | shape | ({"cleanset": self.care.get(i, "1,0,2")} if self.t20 else {}) | {"name": name, "subtype": str(kind or 15), "seqIndex": 0, "count": 0, "totalCount": 0})

    def do_setMapSubSet(self, data):
        if data["type"] == "ar": self.edit_room(data); return self.ok()
        area = self.home.bounds.get(data["type"])
        if area is None: return 1, "fail", None
        if data["act"] == "add":
            area[max(area, default=-1) + 1] = json.loads(data["value"])
        else:
            area.pop(int(data["mssid"]), None)
        self.push("onMapSet", {"type": data["type"], "mid": self.home.map_id, "msid": "8", "subsets": [{"mssid": str(i)} for i in area]})
        return self.ok()

    def do_charge(self, _):
        if self.charging and self.state == "idle": return 30007, "already charging", None
        self.go_home()
        return self.ok()

    def do_clean(self, data):
        act = data["act"]
        if act == "start":
            if self.fault: return self.fault, "fail", None
            kind = data["type"]
            boxes = [r[2:] for r in self.home.rooms.values()]
            if kind == "spotArea": boxes = [self.home.rooms[int(i)][2:] for i in data["content"].split(",")]
            elif kind == "customArea":
                boxes = [tuple(map(float, z.split(","))) for z in data["content"].split(";") if z]
                if len(boxes) > 1 and self.clazz == "vi829v": return 5, "format error", None
            elif kind != "auto": return 20011, "unknown type", None
            self.leave(kind, self.home.path(boxes * int(data.get("count", 1)), self.settings.get("BorderSpin", {}).get("enable")))
        elif act == "pause" and self.state == "clean": self.motion = "pause"
        elif act == "resume" and self.state == "clean": self.motion = "working"
        elif act == "stop": self.state, self.path = "idle", []
        self.push("onCleanInfo", self.info())
        return self.ok()

    def do_clean_V2(self, data):
        if not self.t20: return (*UNSUPPORTED, None)
        kind, act = data["content"]["type"], data["act"]
        if kind == "washing":  # ASSUMED: the wash appears in station state; neither library shows a T20 capture.
            self.station = 3 if act == "start" else 0
            self.push("onStationState", self.station_state())
        elif kind == "quickBuilding": self.leave(kind, self.home.path([r[2:] for r in self.home.rooms.values()], False)); self.push("onCleanInfo", self.info())
        elif kind == "entrust": self.leave("entrust", self.home.path([r[2:] for r in self.home.rooms.values()], False)); self.push("onCleanInfo", self.info())
        elif kind == "qcClean":
            scene = next((s for s in self.scenes if s["qcid"] == data["content"]["value"]), None)  # a number instead of text matches nothing
            if not scene or data != {"act": "start", "content": {"type": "qcClean", "value": scene["qcid"]}}: return 5, "format error", None
            self.leave("qcClean", self.home.path([self.home.rooms[int(p.split(",")[1])][2:] for p in scene["content"].split(";")], False)); self.push("onCleanInfo", self.info())
        elif kind == "mapPoint":
            self.leave("mapPoint", [tuple(map(float, data["content"]["value"].split(",")))]); self.push("onCleanInfo", self.info())
        else: return 20011, "unknown type", None
        return self.ok()

    def station_state(self):
        return {"content": {"error": [], "type": self.station, "motionState": 1} if self.station else {"error": [], "type": 0}, "state": int(bool(self.station))}

    def do_getStationState(self, _): return self.ok(self.station_state()) if self.t20 else (*UNSUPPORTED, None)

    def do_stationAction(self, data):
        if not self.t20: return (*UNSUPPORTED, None)
        self.station = data["type"] if data["act"] == 1 else 0
        self.push("onStationState", self.station_state())
        if self.station == 1: threading.Timer(6, self.emptied).start()
        return self.ok()

    def emptied(self):
        if self.station == 1: self.station = 0; self.push("onStationState", self.station_state())

    # -- moving about --

    def leave(self, kind, path):
        self.state, self.motion, self.kind, self.path = "clean", "working", kind, path
        self.charging, self.area, self.time, self.station = False, 0.0, 0.0, 0
        self.trace = [self.pos]
        self.push("onChargeState", {"isCharging": 0, "mode": "slot"})

    def go_home(self):
        self.state, self.path = "goCharging", [(0.0, 0.0)]
        self.push("onCleanInfo", self.info())

    def tick(self, seconds):
        if self.charging: self.battery = min(100, self.battery + seconds * .05)
        moving = self.state == "goCharging" or self.state == "clean" and self.motion == "working"
        if not moving: return
        left = 300 * seconds
        while left > 0 and self.path:
            tx, ty = self.path[0]; dx, dy = tx - self.pos[0], ty - self.pos[1]; far = math.hypot(dx, dy)
            if far <= left: self.pos = self.path.pop(0); left -= far
            else: self.pos = (self.pos[0] + dx / far * left, self.pos[1] + dy / far * left); left = 0
            if far > 1: self.angle = math.degrees(math.atan2(dy, dx))
            self.trace.append(self.pos)
        self.battery = max(5, self.battery - seconds * .01)
        if self.state == "clean":
            self.area += .09 * seconds; self.time += seconds
        self.push("onPos", self.where())
        self.push("onStats", self.do_getStats(None)[2])
        self.push("onBattery", self.do_getBattery(None)[2])
        if self.path: return
        if self.state == "clean":
            if self.kind == "quickBuilding": self.mapped()
            self.totals["count"] += 1; self.totals["area"] += int(self.area); self.totals["time"] += int(self.time)
            self.logs.insert(0, {"id": uuid.uuid4().hex, "ts": int(time.time()), "last": int(self.time), "area": int(self.area), "imageUrl": "", "type": self.kind, "stopReason": 1})
            self.go_home()
        else:
            self.state, self.charging = "idle", True
            self.push("onCleanInfo", self.info()); self.push("onChargeState", {"isCharging": 1, "mode": "slot"})

    def header(self): return {"pri": 1, "tzm": 660, "ts": str(int(time.time() * 1000)), "ver": "0.0.1", "fwVer": self.version if self.t20 else "10.0.6" if isinstance(self, Neo) else "1.4.6", "hwVer": "0.1.1"}

    def push(self, name, data):
        if self.online:
            self.cloud.broker.publish(f"iot/atr/{name}/{self.did}/{self.clazz}/{self.res}/j", json.dumps({"header": self.header(), "body": {"data": data}}))


class Neo(Bot):
    """DEEBOT NEO 2.0, following Astute4185's captures: named commands get an empty OK, numbered ones work."""
    def __init__(self, cloud, did, clazz, nick, model, home):
        super().__init__(cloud, did, clazz, nick, model, home)
        self.neo = {"fanMode": "auto", "waterMode": "mid", "childLock": False, "disturbSwitch": False, "breakCleanSwitch": True, "autoBoost": True, "volume": 3, "mopState": "installed"}
        self.parts = {"sideBrush": [4000, 9000], "rollBrush": [12000, 18000], "filter": [800, 9000], "unitCare": [900, 1800]}
        self.run_id = 891820
        self.empty = 1  # the first status question after connecting is often answered with nothing

    def run(self, name, data): return (0, "ok", None)

    def status(self):
        mode = {"clean": "auto_pause" if self.motion == "pause" else "auto", "goCharging": "return_dock"}.get(self.state, "stop")
        return self.neo | {
            "battery": int(self.battery), "chargeStatus": self.charging, "pauseSwitch": self.motion == "pause" and self.state == "clean", "workMode": mode, "cleanArea": int(self.area), "cleanTime": int(self.time / 60),
            "cleanAreaTotal": 170, "cleanCountTotal": 49, "cleanTimeTotal": 202, "error": self.fault, "consumables": [{"type": k, "left": a, "total": b} for k, (a, b) in self.parts.items()],
            "deviceInfo": {"ip": "192.168.1.77", "ssid": "Home", "rssi": "-48", "mac": "02:00:00:00:00:09", "fwVersion": "10.0.6"}}

    def number(self, topic, data):
        if topic == "10001":
            if self.empty: self.empty -= 1; return {}
            all = self.status(); return {k: all[k] for k in data["fields"] if k in all}
        if topic == "30001" and self.map_quiet: self.map_quiet -= 1; return {}
        if topic == "30001":
            if data["fields"] == ["mapInfos"]: return {"mapInfos": [{"angle": 0, "chargePos": {"a": 177, "x": 0, "y": 0}, "index": 1, "mapId": "2", "name": "Downstairs", "saved": 1, "status": 1}]}
            if data["fields"] == ["mapTraceData"]: return {"mapId": "2", "mapTraceData": self.trail(0)}
            return {"mapId": "2", "areas": [{"id": i + 1, "name": r[0]} for i, r in self.home.rooms.items()], "mapData": self.home.neo_map(), "pos": self.here()}
        settings = {"50011": "fanMode", "50013": "waterMode", "50019": "disturbSwitch", "50023": "volume", "50025": "breakCleanSwitch", "50036": "autoBoost", "50038": "childLock"}
        if topic in settings: self.neo[settings[topic]] = data[settings[topic]]; self.event("10000", {settings[topic]: data[settings[topic]]}); return None
        if topic == "50017": self.parts[data["resetConsumable"]][0] = self.parts[data["resetConsumable"]][1]; return None
        if topic == "40001": assert data == {"cleanMode": "smart", "cleanSwitch": True}, data; self.leave("smart", self.home.path([r[2:] for r in self.home.rooms.values()], False))
        elif topic == "40007": assert data["cleanMode"] == "area"; self.leave("area", self.home.path([self.home.rooms[i - 1][2:] for i in data["cleanValues"]], False))
        elif topic == "40009": self.motion = "pause"
        elif topic == "40011": self.motion = "working"
        elif topic == "40013": self.go_home()
        elif topic == "40015": self.state, self.path = "idle", []
        elif topic != "40019": return 1
        self.push("onCleanInfo", None)
        return None

    def here(self): return {"a": round(self.angle), "i": 0, "x": round(self.pos[0] / 10), "y": round(self.pos[1] / 10)}
    def trail(self, start):
        raw = b"".join(struct.pack("<hhB", round(x / 10), round(y / 10), 0) for x, y in self.trace[start:])
        return {"lz4Len": len(raw) + 1, "mapId": 2, "start": start, "totalCount": len(self.trace), "trace": pack(raw), "traceId": str(self.run_id)}

    def leave(self, kind, path): self.run_id += 1; self.told = 0; super().leave(kind, path)
    def missed(self):
        """ASSUMED: the last path stays readable on the dock."""
        self.run_id += 1; self.area, self.time = 14.0, 1260.0
        self.trace = [self.pos] + self.home.path([self.home.rooms[0][2:]], False)

    def push(self, name, data):
        """The same moments as other robots, told the numbered way."""
        if name in ("onCleanInfo", "onChargeState"):
            self.event("10000", {"chargeStatus": self.charging, "pauseSwitch": self.motion == "pause" and self.state == "clean", "status": {"clean": "areaClean" if self.kind == "area" else "smartClean", "goCharging": "goCharge"}.get(self.state, "idle")})
        elif name == "onBattery": self.event("10000", {"battery": int(self.battery)})
        elif name == "onStats": self.event("10000", {"cleanArea": int(self.area), "cleanTime": int(self.time / 60)})
        elif name == "onPos": start = getattr(self, "told", 0); start = 0 if start > len(self.trace) else start; self.event("30000", {"mapId": "2", "mapTraceData": self.trail(start), "pos": self.here()}); self.told = len(self.trace)

    def event(self, topic, data): super().push(topic, data)


class N20(Bot):
    """DEEBOT N20: only the _V2 clean commands, no station. ASSUMED: how it takes "entrust" (Housekeeper); `housekeeper` picks one."""
    housekeeper = "yes"
    def __init__(self, *a):
        super().__init__(*a)
        # As a real T20 does: it also answers for a station, obstacle sensor and voice assistant it doesn't have.
        self.settings = Bot(self.cloud, "x", "p1jij8", "", "", self.home).settings
    def do_getStationState(self, _): return self.ok(self.station_state())
    def do_getQuickCommand(self, data): return self.scenes_told(data)
    def do_clean(self, _): return (*UNSUPPORTED, None)
    def do_getCleanInfo(self, _): return (*UNSUPPORTED, None)
    def do_getCleanInfo_V2(self, _):
        i = self.info()
        if "cleanState" in i: i["cleanState"] = {"id": "122", "motionState": self.motion, "content": {"type": self.kind}}
        return self.ok(i)
    def do_clean_V2(self, data):
        what = data["content"]
        if data["act"] != "start": return super().do_clean({"act": data["act"]})
        if what["type"] in ("entrust", "quickBuilding"):
            if self.housekeeper == "no": return 20011, "unknown type", None
            if self.housekeeper == "ignored": return self.ok()
            super().do_clean({"act": "start", "type": "auto"})
            if self.housekeeper == "yes": self.kind = what["type"]; self.push("onCleanInfo", self.do_getCleanInfo_V2(None)[2])
            return self.ok()
        return super().do_clean({"act": "start", "type": what["type"], "content": what.get("value"), "count": what.get("count", 1)})


class Mute(Neo):
    """Says OK to everything and tells nothing."""
    def number(self, topic, data): return {}
    def push(self, name, data): pass


class Broker:
    def __init__(self): self.clients, self.lock, self.refuse = {}, threading.RLock(), False

    def publish(self, topic, text):
        body = struct.pack(">H", len(topic)) + topic.encode() + text.encode()
        packet = b"\x30" + length(len(body)) + body
        with self.lock: targets = [(c, s) for c, s in self.clients.values()]
        for connection, filters in targets:
            if any(matches(f, topic) for f in filters):
                try: connection.sendall(packet)
                except OSError: pass

    def drop(self):
        with self.lock: old, self.clients = list(self.clients.values()), {}
        for connection, _ in old: shut(connection)


def shut(connection):
    try: connection.shutdown(2)
    except OSError: pass


def matches(pattern, topic):
    a, b = pattern.split("/"), topic.split("/")
    return len(a) == len(b) and all(x in ("+", y) for x, y in zip(a, b))


def length(n):
    out = bytearray()
    while True:
        n, digit = n >> 7, n & 127
        out.append(digit | (128 if n else 0))
        if not n: return bytes(out)


class Mqtt(socketserver.StreamRequestHandler):
    def handle(self):
        broker, me = self.server.cloud.broker, None
        try:
            while head := self.rfile.read(1):
                size = shift = 0
                while True:
                    digit = self.rfile.read(1)[0]; size |= (digit & 127) << shift; shift += 7
                    if digit < 128: break
                body, kind = self.rfile.read(size), head[0] >> 4
                if kind == 1:
                    fields, at = [], 10
                    while at < len(body):
                        n = struct.unpack(">H", body[at:at + 2])[0]; fields.append(body[at + 2:at + 2 + n].decode()); at += 2 + n
                    client, user, token = fields[0], fields[1], fields[2]
                    time.sleep(self.server.cloud.delay[0])
                    if self.server.cloud.owners.get(token) != user or broker.refuse or self.server.cloud.tokens.get(token, 0) < time.time() or not client.startswith(user + "@ecouser/"):
                        self.wfile.write(b"\x20\x02\x00\x05"); return
                    with broker.lock: old, broker.clients[client], me = broker.clients.get(client), (self.connection, []), client
                    if old: self.server.cloud.note("mqtt-takeover", client); shut(old[0])
                    self.server.cloud.note("mqtt-connect", client)
                    self.wfile.write(b"\x20\x02\x00\x00")
                elif kind == 8:
                    at, codes = 2, b""
                    while at < len(body):
                        n = struct.unpack(">H", body[at:at + 2])[0]; broker.clients[me][1].append(body[at + 2:at + 2 + n].decode()); at += 3 + n; codes += b"\1"
                    self.wfile.write(b"\x90" + length(2 + len(codes)) + body[:2] + codes)
                elif kind == 10:
                    at = 2
                    while at < len(body):
                        n = struct.unpack(">H", body[at:at + 2])[0]; name = body[at + 2:at + 2 + n].decode(); at += 2 + n
                        if name in broker.clients[me][1]: broker.clients[me][1].remove(name)
                    self.wfile.write(bytes([0xB0, 2]) + body[:2])
                elif kind == 12: self.wfile.write(b"\xd0\x00")
                elif kind == 14: return
        except (OSError, IndexError, KeyError, struct.error): pass
        finally:
            with broker.lock:
                if me and broker.clients.get(me, (None,))[0] is self.connection: del broker.clients[me]


class Cloud:
    def __init__(self):
        self.broker, self.speed = Broker(), 1
        self.reset()

    def reset(self):
        first, second = homes()
        self.log, self.reject, self.fail, self.verified = [], [], 0, set()
        self.tokens, self.owners, self.codes, self.life = {}, {}, {}, 604800
        # Passwords, and the login token each account currently accepts. A reset changes both.
        self.passwords, self.account_tokens = {EMAIL: PASSWORD, OTHER: PASSWORD}, {EMAIL: "account-1", OTHER: "account-2"}
        self.reset_code, self.tickets = {}, {}
        self.login_error, self.login_style = None, False
        self.broker.refuse, self.speed = False, 1
        self.delay = (0, 0)  # seconds for Ecovacs to answer, and for a robot to
        self.expected, self.arrived, self.wifi_key, self.setup = set(), {}, None, "MQ_APMS"
        self.spare = Bot(self, "ozmo-0002", "yna5xi", "New Ozmo", "DEEBOT OZMO 950", homes()[1])
        self.bots = {b.did: b for b in (Bot(self, "t20-0001", "p1jij8", "T20 Omni", "DEEBOT T20 OMNI", first), Bot(self, "ozmo-0001", "vi829v", "Ozmo 920", "DEEBOT OZMO 920", second), Bot(self, "ozmo-0009", "vi829v", "Beach robot", "DEEBOT OZMO 920", homes()[1]))}
        self.bots["ozmo-0009"].owner = "u0002"

    def note(self, name, data=None, did=None): self.log.append({"at": time.time(), "name": name, "data": data, "did": did})

    def run(self):
        while True:
            time.sleep(1)
            for bot in list(self.bots.values()): bot.tick(self.speed); bot.background()

    def login(self, path, q):
        parts = path.split("/")  # /v1/private/{country}/{lang}/{deviceId}/{appCode}/{appVersion}/{channel}/{deviceType}/...
        meta = dict(zip(("country", "lang", "deviceId", "appCode", "appVersion", "channel", "deviceType"), parts[3:10]))
        if not signed(q, meta, LOGIN): return {"code": "0002", "msg": "bad signature"}
        if parts[1] not in ("v1", "v2"): return {"code": "9999", "msg": "no such version"}
        call = "/".join(parts[10:]); who = unlock(q.get("encryptAccount") or q["encryptEmail"]) if "encryptAccount" in q or "encryptEmail" in q else q.get("account")
        good = {"code": "0000", "data": {"uid": UIDS[who], "accessToken": self.account_tokens.get(who)}} if who in UIDS else None
        trusted = (who, meta["deviceId"]) in self.verified
        self.note(call)
        if call == "common/getConfig": return {"code": "0000", "data": [{"key": "PUBLIC.KEY.CONFIG", "value": json.dumps({"publicKey": public_key()})}]}
        if call == "user/sendEmailVerifyCode" and q["verifyType"] == "EMAIL_RETRIEVE_PASSWORD":
            if not good: return {"code": "1013", "msg": "Incorrect account or password"}  # as the real server says it
            assert (q["supportChar"], q["isForce"]) == ("N", "N"); self.reset_code[who] = RESET_CODE; return {"code": "0000", "data": {}}
        if call == "user/checkEmailVerifyByScene":
            assert q["scene"] == "EMAIL_RETRIEVE_PASSWORD"
            if self.reset_code.get(who) != q["verifyCode"]: return {"code": "1012", "msg": "Incorrect verification code"}
            del self.reset_code[who]; ticket = uuid.uuid4().hex; self.tickets[ticket] = who; return {"code": "0000", "data": {"serialNo": ticket}}
        if call == "user/resetPassword":
            new = unlock(q["encryptPwd"]); owner = self.tickets.get(q["serialNo"])
            if not owner: return {"code": "0001", "msg": "Server not responding. Please try again later."}
            if new == self.passwords[owner]: return {"code": "1016", "msg": "The new password must be different"}
            # ASSUMED: old sessions end, because the official app signs itself out after this.
            del self.tickets[q["serialNo"]]; self.passwords[owner] = new; self.account_tokens[owner] = uuid.uuid4().hex; return {"code": "0000", "data": None}
        if call == "user/sendEmailVerifyCode": return {"code": "0000", "data": {"verifyId": "vid-1"} if q["verifyType"] == "EMAIL_LOGIN_RISK_CHECK" else {}}
        if (parts[1], call) == ("v2", "user/login2"):
            if self.login_error: return {"code": self.login_error, "msg": "service says no"}
            if not good or unlock(q["encryptPwd"]) != self.passwords[who]: return {"code": "0000", "data": {"loginResult": "PASSWORD_ERROR"}} if self.login_style else {"code": "10102", "msg": "Incorrect password. One more login attempt left before lockout."}
            return good if trusted else {"code": "0000", "data": {"loginResult": "HIGH_RISK", "riskTicket": "ticket-1"}}
        if (parts[1], call) == ("v2", "user/loginByRiskVerify"):
            if (q["riskTicket"], q["verifyId"]) != ("ticket-1", "vid-1") or not good: return {"code": "9998", "msg": "bad ticket"}
            if q["verifyCode"] != CODE: return {"code": "1012", "msg": "wrong code"}
            self.verified.add((who, meta["deviceId"])); return good
        if call == "user/login" and "encryptPwd" in q: return {"code": self.login_error or "1005", "msg": "service says no"}
        if call == "user/verifyDevice":
            if q["verifyCode"] != CODE: return {"code": "1012", "msg": "wrong code"}
            self.verified.add((who, meta["deviceId"])); return good
        if not good or q.get("password") != hashlib.md5(self.passwords[who].encode()).hexdigest(): return {"code": "1005", "msg": "wrong password"}
        return good if trusted else {"code": "1013", "msg": "Please update to the latest version to continue"}

    def auth_code(self, q):
        if not signed(q, {"openId": "global"}, AUTH): return {"code": "0002", "msg": "bad signature"}
        if q["accessToken"] not in self.account_tokens.values(): return {"code": "0004", "msg": "token expired"}
        code = uuid.uuid4().hex; self.codes[code] = USERS[q["uid"]]
        return {"code": "0000", "data": {"authCode": code}}

    def portal(self, path, body, query):
        if body.get("todo") == "loginByItToken":
            self.note("loginByItToken")
            if body["token"] not in self.codes: return {"result": "fail", "error": "set token error.", "errno": 1}
            user = self.codes.pop(body["token"]); token = uuid.uuid4().hex; self.owners[token] = user; self.tokens[token] = time.time() + self.life
            return {"result": "ok", "userId": user, "token": token, "last": str(self.life * 1000), "resource": body["resource"]}
        if self.tokens.get(body.get("auth", {}).get("token"), 0) < time.time(): return {"ret": "fail", "result": "fail", "errno": 3, "error": "auth error"}
        user = self.owners[body["auth"]["token"]]
        if "devices" in body.get("todo", "").lower() or "DeviceList" in body.get("todo", ""):
            return {"ret": "ok", "result": "ok", "todo": "result", "devices": [{"did": b.did, "name": b.did, "class": b.clazz, "resource": b.res, "nick": b.nick, "company": "eco-ng", "deviceName": b.model, "icon": "https://portal-ww.ecouser.net/api/pim/file/get/" + ("66e39a439dd37c10de285999" if isinstance(b, Neo) else "6411873116d2f22991fc1bbc" if b.t20 else "606278d3fc527c00087fdb08"), "status": int(b.online)} for b in self.bots.values() if b.owner == user]}
        if body.get("td") == "PreWifiConfig": self.note("PreWifiConfig", body["sck"]); self.expected.add(body["sck"]); return {"ret": "ok"}
        if body.get("td") == "PollSCResult":
            bot = self.arrived.get(body["sck"])
            return {"ret": "ok", "did": bot.did, "name": bot.did, "type": bot.clazz, "resource": bot.res} if bot else {"ret": "fail", "errno": 600}
        if body.get("todo") in ("AddOneDevice", "SetDeviceNick", "DeleteOneDevice"):
            self.note(body["todo"], {k: v for k, v in body.items() if k != "auth"}, body["did"])
            if body["todo"] == "AddOneDevice": self.bots[body["did"]] = self.spare; self.spare.owner = user
            elif body["todo"] == "SetDeviceNick": self.bots[body["did"]].nick = body["nick"]
            else: self.bots.pop(body["did"])
            return {"ret": "ok", "result": "ok"}
        if path == "lg/log.do": self.note("GetCleanLogs", did=body["did"]); return {"ret": "ok", "logs": [] if isinstance(self.bots[body["did"]], Neo) else self.bots[body["did"]].logs}
        if path.startswith("pim/"):
            if self.headers.get("token") != body["auth"]["token"] or self.headers.get("appid") != "ecovacs": return {"code": -1000, "error": "token is empty"}  # as the real server says it
            self.note(path, {k: v for k, v in body.items() if k != "auth"})
            if path == "pim/v2/voice/getLanuages": return {"code": 0, "voices": [{"voiceLang": "EN", "languageName": "English"}, {"voiceLang": "DE", "languageName": "Deutsch"}]}
            def pack(i, name, desc): url = f"https://voices.ecouser.net/{body['voiceLang']}/{i}.tar.gz"; return {"id": i, "name": name, "desc": desc, "voiceLang": body["voiceLang"], "voiceUrl": url, "voiceMd5": hashlib.md5(url.encode()).hexdigest(), "voiceSize": 1843200, "sampleVoiceUrl": f"http://{self.headers['Host']}/pic.png", "isDefault": i == "default"}
            return {"code": 0, "voices": [pack("default", "Standard", ""), pack("v-calm", "Calm", "Quieter and slower"), pack("v-kid", "Playful", "")]}
        if path == "appsvr/ota/firmware":
            bot = self.bots[body["did"]]; self.note("ota/firmware", {k: v for k, v in body.items() if k != "auth"}, bot.did)
            assert (body["mid"], body["sn"], body["module"]) == (bot.clazz, bot.did, "fw0"), body
            if body["ver"] == "1.9.2" or not bot.t20: return {"code": -1}
            return {"version": "1.9.2", "force": False, "fw0": {"changeLog": base64.b64encode("Better obstacle avoidance.\nFixes a map error.".encode()).decode()}}
        if path != "iot/devmanager.do": return {"ret": "fail", "errno": 404}
        bot, name = self.bots[body["toId"]], body["cmdName"]
        data = body["payload"].get("body", {}).get("data")
        self.note(name, data, bot.did)
        if (body["toRes"], body["toType"]) != (bot.res, bot.clazz): return {"ret": "fail", "errno": 500, "error": "wrong address"}
        if not bot.online: return {"ret": "fail", "errno": 4200, "error": "endpoint offline"}
        resp = self.exchange(bot, name, body["payload"], body["auth"]["resource"])
        if not resp and bot.scene_style == "hang-type": time.sleep(20)  # The phone gives up before Ecovacs' server does.
        return {"ret": "ok", "id": "x", "resp": resp} if resp else {"ret": "fail", "errno": 500, "error": "wait for response timed out"}

    def exchange(self, bot, name, payload, phone):
        code, message, answer = bot.run(name, payload.get("body", {}).get("data"))
        reply = {"header": bot.header(), "body": {"code": code, "msg": message} | ({"data": answer} if answer is not None else {})}
        # Everyone signed in sees every exchange, the one who asked included. The sender is Ecovacs' server, never the phone (captures in client.py issues 492 and 1083).
        there = f"{bot.did}/{bot.clazz}/{bot.res}"; rid = uuid.uuid4().hex[:4]; server = "HelperMQClientId-sts-ngiot-mqserver-eco0-4/ecosys/1234"
        self.broker.publish(f"iot/p2p/{name}/{server}/{there}/q/{rid}/j", json.dumps(payload))
        if code is None: return None
        self.broker.publish(f"iot/p2p/{name}/{there}/{server}/p/{rid}/j", json.dumps(reply))
        return reply

    def control(self, path):
        part = path.strip("/").split("/")
        if part[0] == "log": return self.log
        if part[0] == "state": return {b.did: {"state": b.state, "motion": b.motion, "station": b.station, "settings": b.settings, "bounds": b.home.bounds, "map": b.home.map_id, "maps": b.home.maps, "multi": b.multi, "life": b.life, "sched": b.sched, "rooms": b.home.rooms, "nick": b.nick, "care": b.care, "voice": b.voice, "version": b.version, "neo": getattr(b, "neo", None)} for b in self.bots.values()}
        if part[0] == "reset": self.broker.drop(); self.reset()
        elif part[0] == "add-neo": self.bots["neo-0001"] = Neo(self, "neo-0001", part[1], "Neo", "DEEBOT NEO 2.0", homes()[1])
        elif part[0] == "add-n20": self.bots["n20-0001"] = N20(self, "n20-0001", "kr0277", "N20", "DEEBOT N20", homes()[1]); self.bots["n20-0001"].housekeeper = part[1]
        # Like a real T20: sitting on its dock, yet reporting a place on the far side of the wall behind it.
        elif part[0] == "dock-drift": b = self.bots[part[1]]; b.dock, b.pos, b.angle = (300, 350), (300.0, 800.0), 90; b.push("onPos", b.where())
        # A clean already well under way: the robot holds this many points of its path.
        elif part[0] == "long-clean": b, n = self.bots[part[1]], int(part[2]); b.leave("auto", [(500, 500), (4000, 3000)] * 500); b.trace = [((900 if len(part) > 3 else 500) + i % 40 * 50, 500 + i // 40 * 25) for i in range(n)]
        elif part[0] == "missed-clean": self.bots[part[1]].missed()
        elif part[0] == "map-quiet": self.bots[part[1]].map_quiet = int(part[2])
        elif part[0] == "app-release": self.release = part[1]
        elif part[0] == "scene-sched":  # A scenario scheduled in ECOVACS HOME, in the form captured from an X8.
            b = self.bots[part[1]]; b.sched.append({"sid": "9", "enable": 1, "repeat": "0111110", "hour": 20, "minute": 15, "mid": b.home.map_id, "trigger": "app", "content": {"name": "clean", "jsonStr": json.dumps({"type": "qcClean", "content": "5773", "name": "Weeknight"})}})
        elif part[0] == "odd-sched": b = self.bots[part[1]]; b.sched.append({"sid": "8", "enable": 0, "repeat": "0000000", "hour": 18, "minute": 45, "mid": b.home.map_id, "trigger": "app", "content": {"name": "clean", "jsonStr": "{}"}})
        elif part[0] == "broken-sched": b = self.bots[part[1]]; b.sched.append({"enable": 0, "trigger": "app", "sid": "aB3dE6gH", "state": 0, "repeat": "0000000", "hour": 18, "minute": 45, "mid": "999888777", "mapNickName": "", "index": -1, "content": {"name": "clean"}})
        elif part[0] == "sched-state": next(x for x in self.bots[part[1]].sched if x["sid"] == part[2])["state"] = int(part[3])
        elif part[0] == "scene-style": self.bots[part[1]].scene_style = part[2]
        elif part[0] == "sched-style": self.bots[part[1]].sched_style = part[2]
        elif part[0] == "voice-fails": self.bots[part[1]].voice_works = False
        elif part[0] == "update-ignored": self.bots[part[1]].update_works = False
        elif part[0] == "map-unfinished": self.bots[part[1]].unbuilt = True
        elif part[0] == "no-maps": h = self.bots[part[1]].home; h.maps, h.map_id = [], "0"
        elif part[0] == "refuse-multi": self.bots[part[1]].do_setMultiMapState = lambda _: (1, "fail", None)
        elif part[0] == "add-mute": self.bots["mute-001"] = Mute(self, "mute-001", "zzzzz9", "Mystery", "DEEBOT X", homes()[1])
        elif part[0] == "drop-mqtt": self.broker.drop()
        elif part[0] == "refuse-mqtt": self.broker.refuse = part[1] == "on"; self.broker.drop()
        elif part[0] == "http-fail": self.fail = int(part[1])
        elif part[0] == "expire-tokens": self.tokens.clear()
        elif part[0] == "revoke-account": [self.account_tokens.pop(x, None) for x in ([part[1]] if len(part) > 1 else UIDS)]; self.tokens.clear()
        elif part[0] == "reject-next": self.reject.append(part[1])
        elif part[0] == "login-error": self.login_error = part[1] if len(part) > 1 else None
        elif part[0] == "setup": self.setup = part[1]
        elif part[0] == "speed": self.speed = float(part[1])
        elif part[0] == "delay": self.delay = (int(part[1]) / 1000, int(part[2]) / 1000)
        elif part[0] == "robot":
            bot, act = self.bots[part[1]], part[2]
            if act in ("online", "offline"): bot.online = act == "online"
            elif act == "fault": bot.fault = int(part[3]); bot.push("onError", {"code": [bot.fault]})
            elif act == "obey": bot.ignore.clear()
            elif act == "other-phone": self.exchange(bot, part[3], {"body": {"data": json.loads(unquote(part[4]))}}, "other-phone")
            elif act == "ignore": bot.ignore.add(part[3])
            elif act == "battery": bot.battery = float(part[3]); bot.push("onBattery", bot.do_getBattery(None)[2])
        else: return {"error": "unknown"}
        return {"ok": True}


def signed(q, extra, keys):
    fields = extra | {k: v for k, v in q.items() if k not in ("authSign", "authAppkey")}
    want = hashlib.md5((keys[0] + "".join(f"{k}={fields[k]}" for k in sorted(fields)) + keys[1]).encode()).hexdigest()
    return q.get("authAppkey") == keys[0] and q.get("authSign") == want


class Web(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"
    def log_message(self, *_): pass

    def reply(self, data, status=200):
        raw = json.dumps(data).encode()
        self.send_response(status); self.send_header("Content-Type", "application/json"); self.send_header("Content-Length", str(len(raw))); self.end_headers(); self.wfile.write(raw)

    def serve(self):
        cloud, url = self.server.cloud, urlparse(self.path)
        raw = self.rfile.read(int(self.headers.get("Content-Length") or 0))
        if self.server.control: return self.reply(cloud.control(url.path))
        time.sleep(cloud.delay[url.path in ("/api/iot/devmanager.do", "/api/iot/endpoint/control")])
        if cloud.fail: cloud.fail -= 1; return self.reply({"error": "simulated"}, 503)
        q = dict(parse_qsl(url.query, keep_blank_values=True))
        if url.path.startswith(("/v1/private/", "/v2/private/")): return self.reply(cloud.login(url.path, q))
        if url.path == "/v1/global/auth/getAuthCode": return self.reply(cloud.auth_code(q))
        if url.path == "/api/iot/endpoint/control":
            bot, topic, data = cloud.bots[q["eid"]], q["apn"], json.loads(raw)["body"]["data"]
            if cloud.tokens.get(self.headers["Authorization"].removeprefix("Bearer "), 0) < time.time(): return self.reply({"error": "token"}, 401)
            cloud.note(topic, data, bot.did)
            if not isinstance(bot, Neo) or not bot.online: return self.reply(None)
            answer = bot.number(topic, data)
            return self.reply({"body": {"code": 1, "msg": "unknown topic"}} if answer == 1 else {"body": {"code": 0, "msg": "ok"} | ({} if answer is None else {"data": answer})})
        if url.path.startswith("/github/"):
            kind = getattr(cloud, "release", "none"); apk = Path(__file__).parent.parent / "artifacts/update-test.apk"
            if url.path == "/github/app.apk":
                data = apk.read_bytes()
                if kind == "damaged": data = data[:-1] + bytes([data[-1] ^ 1])
                start = int((self.headers.get("Range") or "bytes=0-")[6:-1]); part = data[start:]; cloud.note("app.apk", start)
                self.send_response(206 if start else 200); self.send_header("Content-Length", str(len(part)))
                if start: self.send_header("Content-Range", f"bytes {start}-{len(data) - 1}/{len(data)}")
                self.end_headers()
                if kind in ("slow", "drops"):  # twenty seconds in all; "drops" loses the connection a third of the way each time
                    step = len(data) // 100
                    for i in range(0, len(part), step):
                        if kind == "drops" and i > len(data) // 3: self.close_connection = True; return
                        self.wfile.write(part[i:i + step]); time.sleep(.2)
                else: self.wfile.write(part)
                return
            if kind == "none": return self.reply({"message": "Not Found"}, 404)
            return self.reply({"tag_name": "v99.0.0", "body": "Scenarios and voices.", "assets": [{"name": "Floorplan-99.0.0.apk", "size": apk.stat().st_size, "digest": "sha256:" + hashlib.sha256(apk.read_bytes()).hexdigest(), "browser_download_url": f"http://{self.headers['Host']}/github/app.apk"}]})
        if url.path == "/pic.png":
            if cloud.tokens.get(self.headers["token"], 0) < time.time(): return self.reply({"error": "token"}, 401)
            cloud.note("picture"); png = picture()
            self.send_response(200); self.send_header("Content-Type", "image/png"); self.send_header("Content-Length", str(len(png))); self.end_headers(); self.wfile.write(png); return
        if url.path == "/api/appsvr/service/list":
            return self.reply({"code": 0, "data": {"ngiotLb": "jmq-ngiot-AU.area.ww.ecouser.net", "setApConfig": {"r": "ecouser.net", "v": "ww", "a": q["area"]}}})
        if url.path.endswith("/dln/api/log/clean_result/list"):
            if cloud.tokens.get(json.loads(q["auth"])["token"], 0) < time.time(): return self.reply({"code": 3, "msg": "auth error"})
            cloud.note("clean_result", did=q["did"]); return self.reply({"code": 0, "data": [] if isinstance(cloud.bots[q["did"]], Neo) else [x | {"imageUrl": f"http://{self.headers['Host']}/pic.png" if i == 1 else ""} for i, x in enumerate(cloud.bots[q["did"]].logs)]})
        cloud.headers = self.headers
        self.reply(cloud.portal(url.path.removeprefix("/api/"), json.loads(raw or b"{}"), q))
    do_GET = do_POST = serve


class RobotHotspot(BaseHTTPRequestHandler):
    """What a robot in setup mode serves at 192.168.0.1:8888, following the official 3.18.0 app."""
    def log_message(self, *_): pass
    def do_POST(self):
        cloud = self.server.cloud
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        answer = {"ret": "fail", "errno": 1}
        if self.path == "/req.do" and body["td"] == "SetPb" and cloud.setup != "MQ_AP":
            from cryptography.hazmat.primitives.asymmetric import padding
            from cryptography.hazmat.primitives.serialization import load_pem_public_key
            cloud.wifi_key = uuid.uuid4().hex
            answer = {"ret": "ok", "r": base64.b64encode(load_pem_public_key(base64.b64decode(body["p"])).encrypt(cloud.wifi_key.encode(), padding.PKCS1v15())).decode()}
        elif self.path == "/rcp.do" and body["td"] == "SetApConfig":
            got = {k: self.unseal(cloud, v) for k, v in body.items() if k != "td"}
            cloud.note("SetApConfig", got)
            if got["sck2"] in cloud.expected and hashlib.md5((got["s"] + got["p"] + got["sc"]).encode()).hexdigest() == got["sck2"]:
                answer = {"ret": "ok"}
                if got["p"] != "wrong-password": threading.Timer(3, lambda: cloud.arrived.update({got["sck2"]: cloud.spare})).start()
        raw = json.dumps(answer).encode()
        self.send_response(200); self.send_header("Content-Length", str(len(raw))); self.end_headers(); self.wfile.write(raw)

    def unseal(self, cloud, text):
        if cloud.setup in ("MQ_AP", "silent"): return text
        from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        key, raw = cloud.wifi_key.encode(), base64.b64decode(text)
        if cloud.setup == "MQ_APMG": return base64.b64decode(AESGCM(key).decrypt(raw[:16], raw[16:], None)).decode()
        d = Cipher(algorithms.AES(key), modes.CBC(key[:16])).decryptor(); plain = d.update(raw) + d.finalize()
        return base64.b64decode(plain[:-plain[-1]]).decode()


class RobotInfo(socketserver.BaseRequestHandler):
    def handle(self):
        if b"get_deebot_info" in self.request[0] and self.server.cloud.setup != "silent":
            self.request[1].sendto(json.dumps({"ret": "ok", "ip": "127.0.0.1", "port": 31011, "smartType": self.server.cloud.setup}).encode(), self.client_address)


class MqttServer(socketserver.ThreadingTCPServer): allow_reuse_address = daemon_threads = True


def start(http=8007, mqtt=1883, control=8009, hotspot=8010):
    cloud = Cloud()
    servers = [ThreadingHTTPServer(("127.0.0.1", http), Web), ThreadingHTTPServer(("127.0.0.1", control), Web), MqttServer(("127.0.0.1", mqtt), Mqtt),
               ThreadingHTTPServer(("127.0.0.1", hotspot), RobotHotspot), socketserver.ThreadingUDPServer(("127.0.0.1", hotspot + 1), RobotInfo)]
    for s, is_control in zip(servers, (False, True, False, False, False)):
        s.cloud, s.control = cloud, is_control
        threading.Thread(target=s.serve_forever, daemon=True).start()
    threading.Thread(target=cloud.run, daemon=True).start()
    return cloud, servers


if __name__ == "__main__":
    p = argparse.ArgumentParser()
    for name, port in (("http", 8007), ("mqtt", 1883), ("control", 8009)): p.add_argument("--" + name, type=int, default=port)
    a = p.parse_args(); start(a.http, a.mqtt, a.control); print("fake cloud ready", flush=True); threading.Event().wait()
