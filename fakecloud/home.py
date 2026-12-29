"""Two made-up floor plans, encoded the way Ecovacs robots send them."""
import base64, lzma, struct, zlib

EMPTY = 1295764014


def squeeze(raw: bytes) -> str:
    """LZMA-alone with the high four bytes of the size field missing, as the robots send it."""
    packed = bytearray(lzma.compress(raw, format=lzma.FORMAT_ALONE, filters=[{"id": lzma.FILTER_LZMA1, "dict_size": 1 << 16}]))
    packed[5:13] = struct.pack("<Q", len(raw))
    return base64.b64encode(bytes(packed[:8]) + bytes(packed[12:])).decode()


def pack(raw: bytes) -> str:
    """A bare LZ4 block, as the NEO 2.0 sends it."""
    import lz4.block
    return base64.b64encode(lz4.block.compress(raw, store_size=False)).decode() if raw else ""


# Rooms are (name, subtype, left, bottom, right, top) in millimetres. The dock is at 0,0.
T20_ROOMS = [
    ("Kitchen", 5, 1500, -1000, 5200, 2600), ("Dining", 2, 1500, 2700, 5200, 5600), ("Lounge", 8, 5300, -1000, 10000, 5600),
    ("Hallway", 12, -5400, 700, 1400, 1900), ("Main bedroom", 3, -5400, 2000, -1600, 5600), ("Study", 4, -1500, 2000, 1400, 5600),
    ("Bathroom", 6, -5400, -2200, -2900, 600), ("Laundry", 7, -2800, -2200, -800, 600), ("Entry", 0, -700, -1000, 1400, 600),
]
OZMO_ROOMS = [
    ("Rumpus", 1, -600, -3000, 5400, 1500), ("Hallway", 12, -600, 1600, 7600, 2800), ("Bedroom 2", 3, -600, 2900, 2900, 6400),
    ("Bedroom 3", 3, 3000, 2900, 6400, 6400), ("Bathroom", 6, 6500, 2900, 9000, 5200), ("Sunroom", 11, 5500, -3000, 9200, 1500),
    ("Storeroom", 9, 7700, 1600, 9200, 2800), ("Nook", 0, 6500, 5300, 9000, 6400),
]
T20_FURNITURE = [(3000, 400, 4300, 1300), (2600, 3600, 4200, 4700), (7000, 1200, 9200, 2200), (-4600, 3600, -2800, 5500), (-600, 4700, 900, 5500)]
OZMO_FURNITURE = [(1200, -1800, 3300, -900), (300, 4600, 1800, 6300), (4000, 4600, 5500, 6300)]


class Home:
    def __init__(self, rooms, furniture, no_go, no_mop, map_id, others):
        self.rooms = {i: r for i, r in enumerate(rooms)}
        self.furniture = furniture
        self.map_id = map_id
        self.maps = [(map_id, "Ground floor")] + others
        self.bounds = {"vw": {0: no_go}, "mw": {0: no_mop}}
        self.pieces, self.sums = self._draw()

    def _draw(self):
        grid = bytearray(800 * 800)  # indexed [x][y], which is also the robots' fast axis
        def fill(l, b, r, t, value):
            for x in range(int(l / 50) + 400, int(r / 50) + 400):
                grid[x * 800 + int(b / 50) + 400: x * 800 + int(t / 50) + 400] = bytes([value]) * (int(t / 50) - int(b / 50))
        for name, _, l, b, r, t in self.rooms.values():
            fill(l - 100, b - 100, r + 100, t + 100, 2)
        for name, _, l, b, r, t in self.rooms.values():
            fill(l, b, r, t, 3 if "edroom" in name else 1)
        self._doors(fill)
        for f in self.furniture:
            fill(*f, 2)
            fill(f[0] + 100, f[1] + 100, f[2] - 100, f[3] - 100, 0)
        pieces, sums = {}, []
        for n in range(64):
            px, py = n // 8 * 100, n % 8 * 100
            raw = b"".join(bytes(grid[(px + i) * 800 + py: (px + i) * 800 + py + 100]) for i in range(100))
            if any(raw):
                pieces[n] = squeeze(raw)
                sums.append(zlib.crc32(raw))
            else:
                sums.append(EMPTY)
        return pieces, sums

    def neo_map(self):
        """Cells hold room numbers, 127 is outside, top row first (direction -1). Five centimetres a cell."""
        l, b = (min(r[i] for r in self.rooms.values()) // 50 for i in (2, 3)); r, t = (max(x[i] for x in self.rooms.values()) // 50 for i in (4, 5))
        w, h = r - l, t - b; cells = bytearray([127]) * (w * h)
        for i, (_, _, x0, y0, x1, y1) in self.rooms.items():
            for y in range(y0 // 50 - b, y1 // 50 - b): cells[y * w + x0 // 50 - l: y * w + x1 // 50 - l] = bytes([i + 1]) * (x1 // 50 - x0 // 50)
        for x0, y0, x1, y1 in self.furniture:
            for y in range(y0 // 50 - b, y1 // 50 - b): cells[y * w + x0 // 50 - l: y * w + x1 // 50 - l] = b"\xff" * (x1 // 50 - x0 // 50)
        rows = b"".join(bytes(cells[y * w:(y + 1) * w]) for y in reversed(range(h)))
        return {"chargePos": {"a": 184, "x": 0, "y": 0}, "direction": -1, "height": h, "width": w, "lz4Len": len(rows), "map": pack(rows), "mapId": "2", "resolution": 5, "total": 1, "totalHeight": 800, "totalWidth": 800, "xMin": 400 + l, "yMax": 400 - b}

    def _doors(self, fill):
        rooms = list(self.rooms.values())
        for i, a in enumerate(rooms):
            for b in rooms[i + 1:]:
                lo, hi = max(a[3], b[3]), min(a[5], b[5])
                if hi - lo > 900 and (abs(a[4] - b[2]) == 100 or abs(b[4] - a[2]) == 100):
                    x = min(a[4], b[4]); m = (lo + hi) / 2
                    fill(x - 50, m - 400, x + 150, m + 400, 1)
                lo, hi = max(a[2], b[2]), min(a[4], b[4])
                if hi - lo > 900 and (abs(a[5] - b[3]) == 100 or abs(b[5] - a[3]) == 100):
                    y = min(a[5], b[5]); m = (lo + hi) / 2
                    fill(m - 400, y - 50, m + 400, y + 150, 1)

    def outline(self, room):
        _, _, l, b, r, t = self.rooms[room]
        return f"{l},{b};{l},{t};{r},{t};{r},{b}"

    def path(self, boxes, edges):
        """Back-and-forth strokes, with a lap of the walls first when edge cleaning is on."""
        points = []
        for l, b, r, t in boxes:
            l, r = min(l, r) + 170, max(l, r) - 170
            b, t = min(b, t) + 170, max(b, t) - 170
            if edges:
                points += [(l, b), (l, t), (r, t), (r, b), (l, b)]
            y, flip = b, False
            while y <= t:
                points += [(r, y), (l, y)] if flip else [(l, y), (r, y)]
                flip, y = not flip, y + 300
        return points


def homes():
    return (
        Home(T20_ROOMS, T20_FURNITURE, [6900, 1100, 6900, 2300, 9300, 2300, 9300, 1100], [-5300, 2100, -5300, 3400, -1700, 3400, -1700, 2100], "1298761989", [("1298761990", "Upstairs")]),
        Home(OZMO_ROOMS, OZMO_FURNITURE, [1100, -1900, 1100, -800, 3400, -800, 3400, -1900], [-500, 3000, -500, 4400, 2800, 4400, 2800, 3000], "724561031", []),
    )
