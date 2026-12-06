"""Fills land the original North America layer left out in the far north (the Arctic islands),
with their coastlines and territorial lines.

Usage: python arctic_fill.py <natural-earth-dir> <assets-dir>
Compares Natural Earth 50m land with the land already in land.bin and appends only what is
missing, so running it again adds nothing.
"""
import math, struct, sys
import shapefile, mapbox_earcut as earcut, numpy as np
from shapely.geometry import shape, box, Polygon, MultiPolygon, GeometryCollection
from shapely.ops import unary_union

NE, OUT = sys.argv[1], sys.argv[2]
REGION = box(-170, 50, -10, 84)

def mx(lon): return (lon + 180.0) / 360.0
def my(lat):
    l = math.radians(max(-85.0, min(85.0, lat)))
    return (1.0 - math.log(math.tan(l) + 1.0 / math.cos(l)) / math.pi) / 2.0
def lon(x): return x * 360.0 - 180.0
def lat(y): return math.degrees(math.atan(math.sinh(math.pi * (1 - 2 * y))))

def polys(g):
    if isinstance(g, Polygon): yield g
    elif isinstance(g, (MultiPolygon, GeometryCollection)):
        for p in g.geoms: yield from polys(p)

b = open(f"{OUT}/land.bin", "rb").read()
n = struct.unpack_from("<i", b)[0]
tri = np.frombuffer(b, dtype="<f4", offset=4, count=n * 2).reshape(-1, 3, 2)
have = []
for t in tri:
    pts = [(lon(x), lat(y)) for x, y in t]
    xs = [p[0] for p in pts]; ys = [p[1] for p in pts]
    if max(xs) < -170 or min(xs) > -10 or max(ys) < 50: continue
    p = Polygon(pts)
    if p.area > 0: have.append(p)
existing = unary_union(have).buffer(0.03)
print("existing triangles in region:", len(have))

land = unary_union([shape(s.__geo_interface__).buffer(0) for s in shapefile.Reader(f"{NE}/ne_50m_land/ne_50m_land").shapes()])
missing = land.intersection(REGION).difference(existing)
# Slivers along existing edges aren't real gaps.
gaps = [p for p in polys(missing) if p.area >= 0.05]
out = []
for p in gaps:
    p = p.simplify(0.01, preserve_topology=True)
    pts, ends = [], []
    for r in [p.exterior] + list(p.interiors):
        c = list(r.coords)[:-1]
        if len(c) < 3: continue
        pts += [(mx(x), my(y)) for x, y in c]
        ends.append(len(pts))
    if not ends: continue
    arr = np.array(pts, dtype=np.float64)
    idx = earcut.triangulate_float64(arr, np.array(ends, dtype=np.uint32))
    out.extend(arr[idx].ravel().tolist())
open(f"{OUT}/land.bin", "wb").write(struct.pack("<i", n + len(out) // 2) + b[4:4 + n * 8] + struct.pack(f"<{len(out)}f", *out))
print("land.bin +", len(out) // 2, "verts")

# Coastlines and territorial lines for the filled areas only.
from shapely.geometry import LineString, MultiLineString
area = unary_union(gaps).buffer(0.1)

def lines(g):
    if isinstance(g, LineString): yield g
    elif isinstance(g, (MultiLineString, GeometryCollection)):
        for x in g.geoms: yield from lines(x)

def append_lines(fn, name, keep=lambda r: True):
    ls = []
    for sr in shapefile.Reader(f"{NE}/{name}/{name}").iterShapeRecords():
        if sr.shape.shapeType == 0 or not keep(sr.record): continue
        g = shape(sr.shape.__geo_interface__)
        if not g.intersects(area): continue
        for l in lines(g.intersection(area).simplify(0.01, preserve_topology=False)):
            c = list(l.coords)
            if len(c) >= 2: ls.append([(mx(x), my(y)) for x, y in c])
    b = open(f"{OUT}/{fn}", "rb").read()
    n = struct.unpack_from("<i", b)[0]
    extra = b"".join(struct.pack("<i", len(l)) + struct.pack(f"<{len(l) * 2}f", *[v for p in l for v in p]) for l in ls)
    open(f"{OUT}/{fn}", "wb").write(struct.pack("<i", n + len(ls)) + b[4:] + extra)
    print(fn, "+", len(ls), "lines")

if gaps:
    append_lines("coast.bin", "ne_50m_coastline")
    append_lines("states.bin", "ne_50m_admin_1_states_provinces_lines", lambda r: r["ADM0_A3"] == "CAN")
