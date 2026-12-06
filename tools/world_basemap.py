"""Fills in the rest of the world in Squall's bundled base map from Natural Earth 50m data.

Usage: python world_basemap.py <natural-earth-dir> <assets-dir>
Run after europe_basemap.py, once. Each layer only gets features outside the area it already
covers: the original North America extent of that layer (from the Census / Natural Earth 10m
build) and the European box added by europe_basemap.py.
"""
import math, struct, sys
import shapefile, mapbox_earcut as earcut, numpy as np
from shapely.geometry import shape, box, Point, Polygon, MultiPolygon, LineString, MultiLineString, GeometryCollection

NE, OUT = sys.argv[1], sys.argv[2]
WORLD = box(-180, -85, 180, 85)
EUROPE = box(-11.37, 33.0, 46.0, 73.0)
# Extent each original layer already covered (its data bounds before Europe was added).
COVERED = {
    "land.bin": box(-180, -53.886, -11.376, 83.634),
    "lakes.bin": box(-165.966, 11.029, -56.454, 71.195),
    "coast.bin": box(-180, 3.492, -35.989, 82.798),
    "countries.bin": box(-141.006, 9.165, -63.018, 69.651),
    "states.bin": box(-139.061, 16.057, -57.101, 75.545),
    "cities.csv": box(-174.2005, 14.9, -52.681, 74.6833),
}

def mx(lon): return (lon + 180.0) / 360.0
def my(lat):
    l = math.radians(max(-85.0, min(85.0, lat)))
    return (1.0 - math.log(math.tan(l) + 1.0 / math.cos(l)) / math.pi) / 2.0

# Countries whose provinces europe_basemap.py already drew from the finer 10m data.
EUROPE_STATES = {"DEU", "FIN", "SWE", "DNK", "CZE", "NOR"}

def region(fn):
    r = WORLD.difference(COVERED[fn])
    # europe_basemap.py only added provinces for a few countries, so the rest of Europe still needs them.
    return r if fn == "states.bin" else r.difference(EUROPE)

def reader(name): return shapefile.Reader(f"{NE}/{name}/{name}")

def polys(g):
    if isinstance(g, Polygon): yield g
    elif isinstance(g, (MultiPolygon, GeometryCollection)):
        for p in g.geoms: yield from polys(p)

def lines(g):
    if isinstance(g, LineString): yield g
    elif isinstance(g, (MultiLineString, GeometryCollection)):
        for p in g.geoms: yield from lines(p)

def triangulate(fn, names, tol):
    reg, out = region(fn), []
    for n in names:
        for sr in reader(n).iterShapeRecords():
            g = shape(sr.shape.__geo_interface__).buffer(0)
            if not g.intersects(reg): continue
            for p in polys(g.intersection(reg).simplify(tol, preserve_topology=True)):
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
    return out

def polylines(fn, name, tol, keep=lambda r: True):
    reg, out = region(fn), []
    for sr in reader(name).iterShapeRecords():
        if not keep(sr.record) or sr.shape.shapeType == 0: continue
        g = shape(sr.shape.__geo_interface__)
        if not g.intersects(reg): continue
        for l in lines(g.intersection(reg).simplify(tol, preserve_topology=False)):
            c = list(l.coords)
            if len(c) >= 2: out.append([(mx(x), my(y)) for x, y in c])
    return out

def append_fill(fn, verts):
    b = open(f"{OUT}/{fn}", "rb").read()
    n = struct.unpack_from("<i", b)[0]
    open(f"{OUT}/{fn}", "wb").write(struct.pack("<i", n + len(verts) // 2) + b[4:4 + n * 8] + struct.pack(f"<{len(verts)}f", *verts))
    print(fn, "+", len(verts) // 2, "verts")

def append_lines(fn, ls):
    b = open(f"{OUT}/{fn}", "rb").read()
    n = struct.unpack_from("<i", b)[0]
    extra = b"".join(struct.pack("<i", len(l)) + struct.pack(f"<{len(l) * 2}f", *[v for p in l for v in p]) for l in ls)
    open(f"{OUT}/{fn}", "wb").write(struct.pack("<i", n + len(ls)) + b[4:] + extra)
    print(fn, "+", len(ls), "lines", sum(len(l) for l in ls), "points")

append_fill("land.bin", triangulate("land.bin", ["ne_50m_land"], 0.01))
append_fill("lakes.bin", triangulate("lakes.bin", ["ne_50m_lakes"], 0.01))
append_lines("coast.bin", polylines("coast.bin", "ne_50m_coastline", 0.01))
append_lines("countries.bin", polylines("countries.bin", "ne_50m_admin_0_boundary_lines_land", 0.01))
append_lines("states.bin", polylines("states.bin", "ne_50m_admin_1_states_provinces_lines", 0.01,
    lambda r: r["ADM0_A3"] not in EUROPE_STATES and r["ADM0_A3"] not in ("USA", "CAN", "MEX")))

reg = region("cities.csv")
rows = [l.rstrip("\n") for l in open(f"{OUT}/cities.csv", encoding="utf-8") if l.strip()]
added = 0
for r in reader("ne_10m_populated_places_simple").iterRecords():
    lon, lat = r["longitude"], r["latitude"]
    if r["pop_max"] < 50000 or not reg.contains(Point(lon, lat)): continue
    rows.append(f"{r['name'].replace(',', ' ')},{lat:.4f},{lon:.4f},{int(r['pop_max'])}")
    added += 1
rows.sort(key=lambda l: -int(float(l.rsplit(",", 1)[1])))
open(f"{OUT}/cities.csv", "w", encoding="utf-8").write("\n".join(rows) + "\n")
print("cities +", added, "=", len(rows))
