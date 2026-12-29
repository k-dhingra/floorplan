"""Writes the test fixture: a map from home.py, with answers worked out by danielhelmstedt/ha-deebot-ngiot's own decoder.

Needs https://github.com/danielhelmstedt/ha-deebot-ngiot cloned into reference/."""
import importlib.util, json, sys, types
from pathlib import Path
from home import homes
ROOT = Path(__file__).parent.parent
for n in ("deebot_client", "deebot_client.events", "deebot_client.events.base"): sys.modules[n] = types.ModuleType(n)
sys.modules["deebot_client.events.base"].Event = object
spec = importlib.util.spec_from_file_location("ref", ROOT / "reference/ha-deebot-ngiot/custom_components/deebot_ngiot/map.py")
ref = importlib.util.module_from_spec(spec); sys.modules["ref"] = ref; spec.loader.exec_module(ref)
data = homes()[1].neo_map(); raster = ref.decode_map_raster(data)
spots = [(x, y) for x in range(-50, 930, 35) for y in range(-290, 640, 35)]
rooms = [[x, y, ref.room_id_at(raster, ref.RobotPositionEvent("2", x, y, 0))] for x, y in spots]
seen = {"lz4Len": 16, "mapId": 4, "start": 83, "totalCount": 86, "trace": "oJMAs/8AnACv/wA=", "traceId": "891820"}  # captured from a real robot
points = [[p.x, p.y] for p in ref.decode_map_trace_data(seen, "4").points]
out = ROOT / "core/src/test/resources/neo.json"; out.parent.mkdir(parents=True, exist_ok=True)
out.write_text(json.dumps({"mapData": data, "rooms": rooms, "trace": seen, "points": points})); print(len(rooms), "spots", points)
