"""Appends a European region to Squall's bundled base map from Natural Earth 10m data.

Usage: python europe_basemap.py <natural-earth-dir> <assets-dir>
The Natural Earth directory holds the unzipped ne_10m_* shapefile folders. Run it once on the
original (Americas-only) assets; running it twice would add Europe twice.
"""
import math, struct, sys
import shapefile, mapbox_earcut as earcut, numpy as np
from shapely.geometry import shape, box, Polygon, MultiPolygon, LineString, MultiLineString, GeometryCollection

NE, OUT = sys.argv[1], sys.argv[2]
# West edge stops where the existing Americas land layer ends (it already covers Iceland).
REGION = box(-11.37, 33.0, 46.0, 73.0)
STATES = {"DEU", "FIN", "SWE", "DNK", "CZE", "NOR"}

def mx(lon): return (lon + 180.0) / 360.0
def my(lat):
    l = math.radians(max(-85.0, min(85.0, lat)))
    return (1.0 - math.log(math.tan(l) + 1.0 / math.cos(l)) / math.pi) / 2.0

def reader(name): return shapefile.Reader(f"{NE}/{name}/{name}")

def polys(g):
    if isinstance(g, Polygon): yield g
    elif isinstance(g, (MultiPolygon, GeometryCollection)):
        for p in g.geoms: yield from polys(p)

def lines(g):
    if isinstance(g, LineString): yield g
    elif isinstance(g, (MultiLineString, GeometryCollection)):
        for p in g.geoms: yield from lines(p)

def triangulate(names, tol):
    out = []
    for n in names:
        for sr in reader(n).iterShapeRecords():
            g = shape(sr.shape.__geo_interface__)
            if not g.intersects(REGION): continue
            for p in polys(g.intersection(REGION).simplify(tol, preserve_topology=True)):
                rings = [p.exterior] + list(p.interiors)
                pts, ends = [], []
                for r in rings:
                    c = list(r.coords)[:-1]
                    if len(c) < 3: continue
                    pts += [(mx(x), my(y)) for x, y in c]
                    ends.append(len(pts))
                if not ends: continue
                arr = np.array(pts, dtype=np.float64)
                idx = earcut.triangulate_float64(arr, np.array(ends, dtype=np.uint32))
                out.extend(arr[idx].ravel().tolist())
    return out

def polylines(name, tol, keep=lambda r: True):
    out = []
    for sr in reader(name).iterShapeRecords():
        if not keep(sr.record): continue
        g = shape(sr.shape.__geo_interface__)
        if not g.intersects(REGION): continue
        for l in lines(g.intersection(REGION).simplify(tol, preserve_topology=False)):
            c = list(l.coords)
            if len(c) >= 2: out.append([(mx(x), my(y)) for x, y in c])
    return out

def append_fill(fn, verts):
    b = open(f"{OUT}/{fn}", "rb").read()
    n = struct.unpack_from("<i", b)[0]
    body = b[4:4 + n * 8]
    open(f"{OUT}/{fn}", "wb").write(struct.pack("<i", n + len(verts) // 2) + body + struct.pack(f"<{len(verts)}f", *verts))
    print(fn, "+", len(verts) // 2, "verts")

def append_lines(fn, ls):
    b = open(f"{OUT}/{fn}", "rb").read()
    n = struct.unpack_from("<i", b)[0]
    extra = b"".join(struct.pack("<i", len(l)) + struct.pack(f"<{len(l) * 2}f", *[v for p in l for v in p]) for l in ls)
    open(f"{OUT}/{fn}", "wb").write(struct.pack("<i", n + len(ls)) + b[4:] + extra)
    print(fn, "+", len(ls), "lines", sum(len(l) for l in ls), "points")

append_fill("land.bin", triangulate(["ne_10m_land"], 0.004))
append_fill("lakes.bin", triangulate(["ne_10m_lakes", "ne_10m_lakes_europe"], 0.003))
append_lines("coast.bin", polylines("ne_10m_coastline", 0.004))
append_lines("countries.bin", polylines("ne_10m_admin_0_boundary_lines_land", 0.003))
append_lines("states.bin", polylines("ne_10m_admin_1_states_provinces_lines", 0.003, lambda r: r["ADM0_A3"] in STATES))

# Cities: offline labels, kept sorted largest first.
rows = [l.rstrip("\n") for l in open(f"{OUT}/cities.csv", encoding="utf-8") if l.strip()]
seen = set(rows)
for r in reader("ne_10m_populated_places_simple").iterRecords():
    lon, lat = r["longitude"], r["latitude"]
    if not REGION.contains(shape({"type": "Point", "coordinates": (lon, lat)})) or r["pop_max"] < 20000: continue
    rows.append(f"{r['name'].replace(',', ' ')},{lat:.4f},{lon:.4f},{int(r['pop_max'])}")
rows.sort(key=lambda l: -int(float(l.rsplit(",", 1)[1])))
open(f"{OUT}/cities.csv", "w", encoding="utf-8").write("\n".join(rows) + "\n")
print("cities", len(rows))
