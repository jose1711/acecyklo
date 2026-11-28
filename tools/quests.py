#!/usr/bin/env python3
"""StreetComplete-style tasks + fixme along a route (from a Geofabrik PBF).

Usage: quests.py data.osm.pbf route.gpx output.gpx [--all] [--buildings] [--walk] [--lang en|sk]
Output: a copy of route.gpx + points <type>task</type> (old tasks are removed from it) and output.json
  (list of {lat, lon, osm, name, q:[questions], d: distance from the route, km}).
  By default without the mass questions (lighting, sidewalk, island, tactile paving, lanes);
  --all adds them, --buildings adds the building type; --walk = --all without the cyclist-only
  questions (cycle lane, smoothness, track quality). --lang: language of the texts (default en).
  - roads you ride along (overlap with the route): missing surface, lighting, ... (point = start of the overlap)
  - points up to POI_M from the route: bus stops, benches, shops without opening hours, crossings, ...
  - anything with fixme up to FIX_M
"""
import json, math, re, sys
import osmium
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
import gpxio

POI_M, FIX_M, ON_M = 25.0, 40.0, 3.0

BUILDINGS = '--buildings' in sys.argv
WALK = '--walk' in sys.argv
ALL = '--all' in sys.argv or WALK
MASS = ('(lit)', '(sidewalk)', '(crossing:island)', '(tactile_paving)', '(lanes)')
LANG = sys.argv[sys.argv.index('--lang') + 1] if '--lang' in sys.argv[:-1] else 'en'
args = [a for i, a in enumerate(sys.argv[1:], 1) if not a.startswith('--') and sys.argv[i - 1] != '--lang']
pbf, gpx, out = args[:3]


def t(en, sk):
    return sk if LANG == 'sk' else en


STOP = t('bus stop', 'zastávka')

R = gpxio.route(gpx)
LAT0 = R[0][0]
KX, KY = 111320 * math.cos(math.radians(LAT0)), 110540
xy = lambda la, lo: ((lo - R[0][1]) * KX, (la - R[0][0]) * KY)
RP = [xy(*p) for p in R]
CUM = [0.0]
for i in range(1, len(RP)):
    CUM.append(CUM[-1] + math.dist(RP[i - 1], RP[i]))
S, W = min(a for a, b in R) - 0.001, min(b for a, b in R) - 0.0015
N, E = max(a for a, b in R) + 0.001, max(b for a, b in R) + 0.0015
inb = lambda la, lo: S <= la <= N and W <= lo <= E

# grid of route segments (200 m cells) for a fast lookup
CELL = 200.0
grid = {}
for i in range(len(RP) - 1):
    (x1, y1), (x2, y2) = RP[i], RP[i + 1]
    for cx in range(int(math.floor(min(x1, x2) / CELL)) - 1, int(math.floor(max(x1, x2) / CELL)) + 2):
        for cy in range(int(math.floor(min(y1, y2) / CELL)) - 1, int(math.floor(max(y1, y2) / CELL)) + 2):
            grid.setdefault((cx, cy), set()).add(i)

def near(la, lo):
    """(distance in m, km along the route) to the nearest place of the route or (inf, 0)."""
    x, y = xy(la, lo)
    best, km = float('inf'), 0.0
    for i in grid.get((int(math.floor(x / CELL)), int(math.floor(y / CELL))), ()):
        (x1, y1), (x2, y2) = RP[i], RP[i + 1]
        dx, dy = x2 - x1, y2 - y1
        L = dx * dx + dy * dy
        u = 0 if L == 0 else max(0, min(1, ((x - x1) * dx + (y - y1) * dy) / L))
        d = math.hypot(x - x1 - u * dx, y - y1 - u * dy)
        if d < best:
            best, km = d, (CUM[i] + u * math.sqrt(L)) / 1000
    return best, km

ROADS = {'primary', 'secondary', 'tertiary', 'unclassified', 'residential', 'living_street', 'service',
         'primary_link', 'secondary_link', 'tertiary_link', 'pedestrian'}
PATHS = {'cycleway', 'footway', 'path', 'track', 'bridleway'}
MAJOR = {'primary', 'secondary', 'tertiary', 'primary_link', 'secondary_link', 'tertiary_link'}
PAVED = {'asphalt', 'paved', 'concrete', 'paving_stones', 'sett', 'concrete:plates', 'concrete:lanes'}

def way_quests(tg):
    hw = tg.get('highway')
    q = []
    if hw not in ROADS | PATHS: return q
    if 'surface' not in tg: q.append(t('surface', 'povrch') + ' (surface)')
    if hw == 'track' and 'tracktype' not in tg and not WALK: q.append(t('track quality', 'kvalita poľnej cesty') + ' (tracktype)')
    if (hw in ('cycleway', 'path', 'track') or tg.get('bicycle') == 'designated') and not WALK:
        if 'smoothness' not in tg: q.append(t('smoothness', 'zjazdnosť') + ' (smoothness)')
    if hw in {'residential', 'living_street', 'pedestrian', 'footway', 'cycleway', 'path'} | MAJOR and \
            tg.get('surface', 'asphalt') in PAVED and 'lit' not in tg and hw != 'track':
        q.append(t('lighting', 'osvetlenie') + ' (lit)')
    if hw in MAJOR | {'unclassified', 'residential'} and 'maxspeed' not in tg and 'maxspeed:type' not in tg:
        q.append(t('max. speed', 'max. rýchlosť') + ' (maxspeed)')
    if hw in MAJOR | {'residential'} and not any(k.startswith('sidewalk') for k in tg):
        q.append(t('sidewalk', 'chodník') + ' (sidewalk)')
    if hw in MAJOR and not any(k.startswith('cycleway') for k in tg) and not WALK:
        q.append(t('cycle lane', 'cyklopruh') + ' (cycleway)')
    if hw in MAJOR and 'lanes' not in tg:
        q.append(t('number of lanes', 'počet pruhov') + ' (lanes)')
    if hw in ('residential', 'living_street') and 'name' not in tg and 'noname' not in tg:
        q.append(t('street name', 'názov ulice') + ' (name)')
    if hw in ('cycleway', 'path', 'footway') and tg.get('bicycle') in ('designated', 'yes') \
            and tg.get('foot') in ('designated', 'yes') and 'segregated' not in tg:
        q.append(t('separate foot and cycle path', 'oddelený chodník a cyklo') + ' (segregated)')
    return q

SHOPLIKE = {'restaurant', 'cafe', 'pub', 'bar', 'fast_food', 'pharmacy', 'bank', 'post_office', 'ice_cream',
            'dentist', 'doctors', 'veterinary', 'library', 'car_wash', 'fuel', 'bicycle_rental'}

def poi_quests(tg):
    q = []
    a, hw = tg.get('amenity'), tg.get('highway')
    if hw == 'bus_stop' or tg.get('public_transport') == 'platform':
        for k, s in (('shelter', t('shelter', 'prístrešok')), ('bench', t('bench', 'lavička')), ('bin', t('bin', 'kôš')),
                     ('lit', t('lighting', 'osvetlenie')), ('tactile_paving', t('tactile paving', 'hmatová dlažba')),
                     ('name', t('name', 'názov'))):
            if k not in tg: q.append(f"{STOP}: {s} ({k})")
    elif hw == 'crossing':
        if 'crossing' not in tg: q.append(t('crossing type', 'typ priechodu') + ' (crossing)')
        if 'tactile_paving' not in tg: q.append(t('tactile paving', 'hmatová dlažba') + ' (tactile_paving)')
        if 'crossing:island' not in tg: q.append(t('traffic island', 'ostrovček') + ' (crossing:island)')
    elif tg.get('railway') == 'level_crossing':
        if 'crossing:barrier' not in tg: q.append(t('barriers', 'závory') + ' (crossing:barrier)')
    elif hw == 'street_lamp':
        pass
    if a == 'bench' and 'backrest' not in tg: q.append(t('bench: backrest', 'lavička: operadlo') + ' (backrest)')
    if a == 'bicycle_parking':
        for k, s in (('capacity', t('capacity', 'počet miest')), ('covered', t('covered', 'zastrešené')),
                     ('bicycle_parking', t('stand type', 'typ stojana'))):
            if k not in tg: q.append(t('bike parking', 'stojan') + f': {s} ({k})')
    if a == 'recycling' and not any(k.startswith('recycling:') for k in tg):
        q.append(t('recycling: what is collected', 'kontajner: čo sa zbiera') + ' (recycling:*)')
    if a == 'post_box' and 'collection_times' not in tg: q.append(t('post box: collection times', 'schránka: výber') + ' (collection_times)')
    if a == 'toilets' and 'fee' not in tg: q.append(t('toilets: fee', 'WC: poplatok') + ' (fee)')
    if a == 'atm' and 'operator' not in tg: q.append(t('ATM: bank', 'bankomat: banka') + ' (operator)')
    if a == 'drinking_water' and 'bottle' not in tg: q.append(t('drinking water: can you fill a bottle', 'pitná voda: dá sa natočiť do fľaše') + ' (bottle)')
    if tg.get('tourism') == 'information' and tg.get('information') == 'board' and 'board_type' not in tg:
        q.append(t('board: type', 'tabuľa: typ') + ' (board_type)')
    if tg.get('emergency') == 'fire_hydrant' and 'fire_hydrant:type' not in tg:
        q.append(t('hydrant: type', 'hydrant: typ') + ' (fire_hydrant:type)')
    if 'shop' in tg and tg['shop'] not in ('vacant', 'no') or a in SHOPLIKE:
        if 'opening_hours' not in tg: q.append(t('opening hours', 'otváracie hodiny') + ' (opening_hours)')
        if 'name' not in tg and 'brand' not in tg: q.append(t('name', 'názov') + ' (name)')
    if tg.get('building') == 'yes' and len(tg) <= 2 and BUILDINGS:
        q.append(t('building type', 'typ budovy') + ' (building)')
    return q

def label(tg):
    for k in ('name', 'shop', 'amenity', 'highway', 'railway', 'tourism', 'emergency', 'building', 'leisure'):
        if k in tg: return tg[k] if k == 'name' else f'{k}={tg[k]}'
    return ''

found = []

def add(kind, oid, la, lo, d, km, tg, q):
    if not ALL: q = [x for x in q if not x.endswith(MASS)]
    fx = tg.get('fixme') or tg.get('FIXME') or ''
    if not q and not fx: return
    found.append({'osm': f'{kind}/{oid}', 'lat': round(la, 7), 'lon': round(lo, 7), 'd': round(d, 1), 'km': round(km, 2),
                  'name': label(tg), 'q': q, 'fixme': tg.get('fixme') or tg.get('FIXME') or '',
                  'tags': {k: v for k, v in tg.items() if k in ('highway', 'name', 'surface', 'amenity', 'shop')}})

class H(osmium.SimpleHandler):
    def node(s, n):
        if not len(n.tags) or not n.location.valid(): return
        la, lo = n.location.lat, n.location.lon
        if not inb(la, lo): return
        tg = dict(n.tags)
        fx = 'fixme' in tg or 'FIXME' in tg
        q = poi_quests(tg)
        if not q and not fx: return
        d, km = near(la, lo)
        if fx and d <= FIX_M or q and d <= POI_M:
            add('node', n.id, la, lo, d, km, tg, q)

    def way(s, w):
        tg = dict(w.tags)
        if not tg: return
        try:
            locs = [(n.location.lat, n.location.lon) for n in w.nodes]
        except osmium.InvalidLocationError:
            return
        if not any(inb(*p) for p in locs): return
        fx = 'fixme' in tg or 'FIXME' in tg
        if 'highway' in tg:
            q = way_quests(tg)
            if not q and not fx: return
            # the part of the way on the route: densely sampled points within ON_M
            on = []
            for i in range(len(locs) - 1):
                (a1, o1), (a2, o2) = locs[i], locs[i + 1]
                L = math.dist(xy(a1, o1), xy(a2, o2))
                for k in range(int(L // 10) + 1):
                    u = k * 10 / L if L else 0
                    la, lo = a1 + (a2 - a1) * u, o1 + (o2 - o1) * u
                    d, km = near(la, lo)
                    if d <= ON_M: on.append((km, la, lo, d))
            if len(on) * 10 >= 60 or fx and on:   # you ride at least ~60 m along it
                km, la, lo, d = min(on)
                add('way', w.id, la, lo, d, km, tg, q)
            elif fx:
                d, km, la, lo = min((near(*p) + p) for p in locs)
                if d <= FIX_M: add('way', w.id, la, lo, d, km, tg, [])
            return
        q = poi_quests(tg)
        if not q and not fx: return
        la, lo = sum(p[0] for p in locs) / len(locs), sum(p[1] for p in locs) / len(locs)
        d, km, la2, lo2 = min((near(*p) + p) for p in locs + [(la, lo)])
        if fx and d <= FIX_M or q and d <= POI_M:
            add('way', w.id, la, lo, d, km, tg, q)

H().apply_file(pbf, locations=True, idx='flex_mem')
found.sort(key=lambda f: f['km'])
json.dump(found, open(re.sub(r'\.gpx$', '', out) + '.json', 'w'), ensure_ascii=False, indent=1)

from xml.sax.saxutils import escape
HW = {'primary': t('primary road', 'cesta I. triedy'), 'secondary': t('secondary road', 'cesta II. triedy'),
      'tertiary': t('tertiary road', 'cesta III. triedy'), 'residential': t('street', 'ulica'),
      'living_street': t('living street', 'obytná zóna'), 'service': t('service road', 'účelová cesta'),
      'unclassified': t('road', 'cesta'), 'cycleway': t('cycle path', 'cyklochodník'), 'footway': t('footway', 'chodník'),
      'path': t('path', 'cestička'), 'track': t('track', 'poľná cesta'), 'pedestrian': t('pedestrian zone', 'pešia zóna'),
      'bus_stop': STOP, 'crossing': t('crossing', 'priechod'), 'primary_link': t('slip road', 'privádzač'),
      'secondary_link': t('slip road', 'privádzač'), 'tertiary_link': t('slip road', 'privádzač')}
def title(f):
    tg = f['tags']
    hw = HW.get(tg.get('highway'))
    if f['osm'].startswith('way') and hw and 'name' in tg: return f"{hw[0].upper() + hw[1:]} {tg['name']}"
    if hw and 'name' in tg: return f"{hw[0].upper() + hw[1:]} {tg['name']}"
    if hw: return hw[0].upper() + hw[1:]
    return f['name'] or f['osm']
src = open(gpx, encoding='utf-8').read()
src = re.sub(r'<wpt\b(?:(?!</wpt>).)*?<type>(?:task|uloha)</type>.*?</wpt>\s*', '', src, flags=re.S)
wx = []
for f in found:
    cmt = (t('Add: ', 'Doplň: ') + ', '.join(f['q'])) if f['q'] else ''
    if f['fixme']: cmt += ('\n' if cmt else '') + 'FIXME: ' + f['fixme']
    url = 'https://www.openstreetmap.org/' + f['osm']
    desc = f"{f['osm']}, {f['d']:.0f} m " + t('from the route', 'od trasy') + f", km {f['km']:.1f}"
    wx.append(f'<wpt lat="{f["lat"]}" lon="{f["lon"]}"><name>{escape(title(f))}</name><cmt>{escape(cmt)}</cmt>'
              f'<desc>{escape(desc)}</desc><link href="{url}"/><type>task</type></wpt>\n')
i = src.find('<trk')
if i < 0: i = src.find('<rte')
src = src[:i] + ''.join(wx) + src[i:]
open(out, 'w', encoding='utf-8').write(src)
from collections import Counter
c = Counter()
for f in found:
    for q in f['q']: c[q] += 1
    if f['fixme']: c['FIXME'] += 1
print(len(found), 'objects')
for k, v in c.most_common(): print(f'{v:5d}  {k}')
