#!/usr/bin/env python3
"""Extracts labels (places, streets, water, POI, house numbers) from OpenMapTiles vector tiles
and stores them in the raster mbtiles as the table `labels` - AceCyklo draws them itself, always upright.

Usage: labels.py vector.mbtiles raster.mbtiles

Table: labels(lz, tx, ty, kind, minz, prio, name, pts, icon)
  lz/tx/ty  - tile (XYZ) the label belongs to; lz = min(minz, 14), at least 10
  kind      - 0 place/suburb, 1 water (point), 2 main road, 3 street, 4 footway/track, 5 POI,
              6 house number, 7 waterway (line)
  minz      - from which zoom to show it
  prio      - smaller = more important (drawn first, wins on overlap)
  pts       - points as int32 little-endian (x, y) * 2^30 in Web Mercator coordinates 0..1
  icon      - POI icon: (group << 16) | character in the font from the table icons (0 = no icon);
              a POI with an icon has the minz of the icon, the name is shown only from z17
Table: icons(font) - subset of the Material Design Icons font (see icons.py)
Needs ogr2ogr (GDAL with the MVT driver)."""
import json, math, os, sqlite3, struct, subprocess, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import icons

SRC, DST = sys.argv[1], sys.argv[2]
S30 = 1 << 30

def layer(name, z):
    out = subprocess.run(['ogr2ogr', '-f', 'GeoJSON', '/vsistdout/', SRC, name, '-oo', f'ZOOM_LEVEL={z}'],
                         capture_output=True, check=True).stdout
    return json.loads(out)['features'] if out.strip() else []

R = 20037508.342789244

def merc(mx, my):
    """EPSG:3857 (metres, as GDAL returns from MVT) -> Web Mercator 0..1"""
    return (mx / R + 1) / 2, (1 - my / R) / 2

def tile(x, y, z):
    n = 1 << z
    return min(n - 1, int(x * n)), min(n - 1, int(y * n))

def pack(pts):
    return b''.join(struct.pack('<ii', int(x * S30), int(y * S30)) for x, y in pts)

rows = []

def add(kind, minz, prio, name, pts, icon=0):
    lz = max(10, min(14, minz))
    # tile by the centre (the middle point for lines)
    mx, my = pts[len(pts) // 2]
    tx, ty = tile(mx, my, lz)
    rows.append((lz, tx, ty, kind, minz, prio, name, pack(pts), icon))

def points(f):
    """Points of a feature; tilemaker merges equal points into a MultiPoint (e.g. both platforms of a stop)."""
    g = f['geometry']
    return [g['coordinates']] if g['type'] == 'Point' else g['coordinates'] if g['type'] == 'MultiPoint' else []

def name_of(p):
    return p.get('name:latin') or p.get('name') or ''

# --- places and suburbs: minz = the lowest zoom at which OpenMapTiles has them
PLACE = {'city': 0, 'town': 1, 'village': 2, 'suburb': 3, 'quarter': 4, 'hamlet': 5,
         'neighbourhood': 6, 'isolated_dwelling': 7, 'locality': 8}
seen = {}
for z in range(14, 7, -1):
    for f in layer('place', z):
        p = f['properties']; n = name_of(p)
        if not n or p.get('class') not in PLACE:
            continue
        for lon, lat in points(f):
            k = (n, round(lon / 1000), round(lat / 1000))   # metres, ~1 km
            if k not in seen or z < seen[k][0]:
                seen[k] = (z, p.get('class'), p.get('rank') or 30, (lon, lat) if k not in seen else seen[k][3])
for (n, _, _), (z, cls, rank, ll) in seen.items():
    minz = max(z, {'neighbourhood': 15, 'hamlet': 13, 'isolated_dwelling': 15, 'locality': 15,
                   'quarter': 13}.get(cls, 0))
    add(0, minz, PLACE[cls] * 100 + int(rank), n, [merc(*ll)])

# --- streets and roads (z14 - every tile has its own piece, so the label repeats)
ROAD = {'motorway': (2, 12), 'trunk': (2, 12), 'primary': (2, 13), 'secondary': (2, 13), 'tertiary': (2, 14),
        'minor': (3, 15), 'service': (3, 16), 'track': (4, 15), 'path': (4, 16)}
for f in layer('transportation_name', 14):
    p = f['properties']; n = name_of(p); cls = p.get('class')
    if not n or cls not in ROAD:
        continue
    kind, minz = ROAD[cls]
    g = f['geometry']
    parts = [g['coordinates']] if g['type'] == 'LineString' else g['coordinates'] if g['type'] == 'MultiLineString' else []
    for part in parts:
        if len(part) >= 2:
            add(kind, minz, 1000 + list(ROAD).index(cls) * 100, n, [merc(*c) for c in part])

# --- waterways
for f in layer('waterway', 14):
    p = f['properties']; n = name_of(p)
    g = f['geometry']
    if not n:
        continue
    parts = [g['coordinates']] if g['type'] == 'LineString' else g['coordinates'] if g['type'] == 'MultiLineString' else []
    for part in parts:
        if len(part) >= 2:
            add(7, 13 if p.get('class') == 'river' else 15, 1500, n, [merc(*c) for c in part])

# --- lakes and other water areas
for f in layer('water_name', 14):
    p = f['properties']; n = name_of(p)
    for c in points(f) if n else []:
        add(1, 14, 1400, n, [merc(*c)])

def icon(ic):
    name, grp, minz = ic
    return (grp << 16) | icons.code(name), minz

# --- POI: an icon (from z15/z16) with the name from z17, or just the name from z17
# priority: useful icons (z15) before streets, the rest after them
POI_SKIP = {'parking', 'gate', 'waste_basket', 'bollard', 'lift_gate', 'recycling', 'bicycle_parking',
            'bench', 'entrance', 'atm', 'vending'}
for f in layer('poi', 14):
    p = f['properties']; n = name_of(p)
    rank = min(99, int(p.get('rank') or 50))
    # icons only on the ground floor (as before in the raster), otherwise shopping centres would flood the map
    ic = icons.icon_of(p.get('class'), p.get('subclass')) if p.get('level') in (None, 0) else None
    for c in points(f):
        if ic and (p.get('class') != 'railway' or n):
            code, minz = icon(ic)
            add(5, minz, (900 if minz <= 15 else 2000) + rank, n, [merc(*c)], code)
        elif n and p.get('class') not in POI_SKIP:
            add(5, 17, 3000 + rank, n, [merc(*c)])

# --- airports (with an IATA code)
for f in layer('aerodrome_label', 10):
    p = f['properties']
    for c in points(f) if p.get('iata') else []:
        code, minz = icon(icons.AIRPORT)
        add(5, minz, 900, name_of(p), [merc(*c)], code)

# --- house numbers (for mapping)
for f in layer('housenumber', 14):
    p = f['properties']; hn = p.get('housenumber')
    for c in points(f) if hn else []:
        add(6, 18, 5000, hn, [merc(*c)])

db = sqlite3.connect(DST)
# popisy/ikony = table names used before AceCyklo 1.16
db.executescript('DROP TABLE IF EXISTS labels; DROP TABLE IF EXISTS icons;'
                 'DROP TABLE IF EXISTS popisy; DROP TABLE IF EXISTS ikony;'
                 'CREATE TABLE labels(lz INT, tx INT, ty INT, kind INT, minz INT, prio INT, name TEXT, pts BLOB,'
                 ' icon INT);'
                 'CREATE TABLE icons(font BLOB);')
db.executemany('INSERT INTO labels VALUES(?,?,?,?,?,?,?,?,?)', rows)
db.execute('INSERT INTO icons VALUES(?)', (icons.font_bytes(),))
db.execute('CREATE INDEX labels_t ON labels(lz, tx, ty)')
db.commit()
from collections import Counter
print(len(rows), 'labels', sorted(Counter(r[3] for r in rows).items()), 'icons', sum(1 for r in rows if r[8]))
