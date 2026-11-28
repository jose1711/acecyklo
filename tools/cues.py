#!/usr/bin/env python3
"""
Spoken turn-by-turn cues for a cyclist (or a pedestrian, --walk) from a GPX route + OSM data
(generated in advance on a PC, the phone only plays them back).

The route is mapped onto a sequence of OSM nodes and ways (BRouter takes its points straight from OSM)
and at every junction we compare where the route goes with the other ways leaving the junction.
From that we build the cues: turns with landmarks (school, church, bus stop, traffic lights),
roundabouts (exit number), end of the road (T-junction), crossing a main road,
pedestrian crossings, contraflow with a cycling exception, level crossings, S-bends (two turns
right after each other), long stretches and going back the same way.

Usage: cues.py route.gpx osm.json output_dir [--no-audio] [--walk] [--lang en|sk]
  --walk: cue ~60 m ahead (not 200), footways are full branches, no one-way warnings
  --lang: language of the cues and of the voice (default en)
Output: <route>.cues (TSV for AceCyklo) and <route>_audio/*.ogg (Piper); the cues are printed to stdout.
"""
import bisect, json, math, os, sys
from collections import defaultdict
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import gpxio


def arg(name, default):
    return sys.argv[sys.argv.index(name) + 1] if name in sys.argv[:-1] else default


PRE_M = 200          # cue ahead
MERGE_M = 70         # two changes closer than this = one cue ("left and then right")
LONG_M = 1500        # long stretch - say "then X km straight on"
# --walk: cue closer (walking ~5 km/h), no one-way warnings (they don't apply to pedestrians)
WALK = '--walk' in sys.argv
if WALK:
    PRE_M, LONG_M = 60, 500
PRE_GAP, PRE_MIN = (30, 40) if WALK else (80, 90)   # gap after the previous cue, shortest lead
MAJOR = {'motorway', 'trunk', 'primary', 'secondary', 'tertiary', 'motorway_link', 'trunk_link',
         'primary_link', 'secondary_link', 'tertiary_link'}
RANK = {'motorway': 9, 'trunk': 8, 'primary': 7, 'secondary': 6, 'tertiary': 5, 'unclassified': 4,
        'residential': 3, 'living_street': 3, 'service': 2, 'cycleway': 3, 'track': 2, 'path': 1,
        'footway': 1, 'pedestrian': 1, 'bridleway': 1, 'steps': 0}


def fd(a, b, c, e):
    k = math.cos(math.radians((a + c) / 2))
    return math.hypot((e - b) * k, c - a) * 111195


def bearing(p, q):
    k = math.cos(math.radians(p[0]))
    return math.degrees(math.atan2((q[1] - p[1]) * k, q[0] - p[0])) % 360


def adiff(a, b):
    """a - b in the range -180..180 (positive = to the right)"""
    return (a - b + 180) % 360 - 180


# ------------------------------------------------------------------ languages
#
# Every sentence the cues are made of. Landmarks/prefixes are prepended to the cue text.

class EN:
    voice = 'en_US-lessac-medium'
    POI = [  # (key, value, "at ...") by priority
        ('amenity', 'school', 'at the school'), ('amenity', 'kindergarten', 'at the kindergarten'),
        ('amenity', 'place_of_worship', 'at the church'), ('amenity', 'townhall', 'at the town hall'),
        ('amenity', 'fuel', 'at the petrol station'), ('amenity', 'pharmacy', 'at the pharmacy'),
        ('amenity', 'post_office', 'at the post office'), ('amenity', 'fire_station', 'at the fire station'),
        ('shop', 'supermarket', 'at the supermarket'), ('shop', 'convenience', 'at the grocery'),
        ('amenity', 'pub', 'at the pub'), ('amenity', 'restaurant', 'at the restaurant'),
        ('amenity', 'cafe', 'at the café'), ('railway', 'station', 'at the station'),
        ('railway', 'halt', 'at the train stop'), ('leisure', 'playground', 'at the playground'),
        ('amenity', 'bank', 'at the bank'), ('shop', 'bakery', 'at the bakery'),
    ]
    ORD = ['first', 'second', 'third', 'fourth', 'fifth', 'sixth', 'seventh', 'eighth']

    def km(self, m):
        k = m / 1000
        if k >= 2.75:
            return f'{int(round(k))} kilometres'
        n = round(k * 2) / 2
        if n == 1: return '1 kilometre'
        return f'{n:g} kilometres'

    def m(self, m):
        return f'{m} metres'

    def side(self, a):
        return 'right' if a > 0 else 'left'

    def turn(self, a):
        x = abs(a)
        if x >= 115: return 'turn sharp ' + self.side(a)
        if x >= 55: return 'turn ' + self.side(a)
        return 'bear ' + self.side(a)

    def road(self, tags):
        """Where you turn to: 'onto Main Street', 'onto the dirt track', 'onto the cycle path'."""
        hw = tags.get('highway', '')
        name = tags.get('name')
        if hw == 'track': return 'onto the dirt track'
        if hw == 'cycleway' or (hw in ('path', 'footway') and tags.get('bicycle') == 'designated'):
            return 'onto the cycle path' + (f' {name}' if name else '')
        if hw in ('footway', 'path', 'pedestrian', 'steps'): return 'onto the footpath'
        if name: return 'onto ' + name
        if hw in MAJOR: return 'onto the main road'
        if hw == 'service': return 'onto the narrow road'
        return self.unnamed

    unnamed = 'into the street'

    def bus_stop(self, name): return 'at the bus stop ' + name
    def roundabout(self, n): return f'at the roundabout take the {self.ORD[n - 1] if n <= len(self.ORD) else str(n) + "th"} exit'
    signals = 'at the traffic lights'
    end_of_road = 'at the end of the road'
    crossing = ' and use the pedestrian crossing'
    uturn = 'turn around'
    def sbend(self, first): return f'turn {self.side(first)} and then {self.side(-first)}'
    def cross(self, major, crossing):
        return 'go straight across the ' + ('main road' if major else 'road') + (' at the crossing' if crossing else '')
    def fork(self, t): return 'keep ' + self.side(t)
    def contra(self, ok):
        return ('entering a contraflow lane, bicycles allowed, watch for cars' if ok
                else 'careful, you are going the wrong way down a one-way street')
    rail = 'careful, level crossing'
    def back_then(self, m): return f'then {self.km(m)} back the same way you came'
    def back_now(self, m): return f'now you will go {self.km(m)} back the same way you came'
    end = 'you have reached the end of the route'
    join_contra, join_back, join_next = ', ', ' and ', ' and then '
    def no_change(self, m): return f' Then {self.km(m)} straight on.'
    def ahead(self, m, text): return f'In {self.m(m)} {text}.'


class SK:
    voice = 'sk_SK-lili-medium'
    POI = [
        ('amenity', 'school', 'pri škole'), ('amenity', 'kindergarten', 'pri škôlke'),
        ('amenity', 'place_of_worship', 'pri kostole'), ('amenity', 'townhall', 'pri obecnom úrade'),
        ('amenity', 'fuel', 'pri pumpe'), ('amenity', 'pharmacy', 'pri lekárni'),
        ('amenity', 'post_office', 'pri pošte'), ('amenity', 'fire_station', 'pri hasičskej zbrojnici'),
        ('shop', 'supermarket', 'pri supermarkete'), ('shop', 'convenience', 'pri potravinách'),
        ('amenity', 'pub', 'pri krčme'), ('amenity', 'restaurant', 'pri reštaurácii'),
        ('amenity', 'cafe', 'pri kaviarni'), ('railway', 'station', 'pri stanici'),
        ('railway', 'halt', 'pri zastávke vlaku'), ('leisure', 'playground', 'pri ihrisku'),
        ('amenity', 'bank', 'pri banke'), ('shop', 'bakery', 'pri pekárni'),
    ]
    ORD = ['prvým', 'druhým', 'tretím', 'štvrtým', 'piatym', 'šiestym', 'siedmym', 'ôsmym']
    PREP = ('na', 'do', 'pri', 'k', 'ku', 'za', 'pod', 'nad', 'v', 'vo', 'od', 'z', 'medzi')

    @classmethod
    def acc(cls, name):
        """Street name in the accusative after 'na' (Rybničná -> Rybničnú, Bratislavská cesta ->
        Bratislavskú cestu, Cesta na Senec -> Cestu na Senec, Ulica Jána X -> Ulicu Jána X)."""
        w = name.split(' ')
        def a(x):
            if len(x) > 2 and x[0].isalpha():
                if x.endswith('á'): return x[:-1] + 'ú'
                if x.endswith('a'): return x[:-1] + 'u'
            return x
        if w[0].lower() in cls.PREP:
            return name
        # Ulica/Cesta/Trieda + genitive (Ulica Jána Smreka) - only the first word changes
        if len(w) >= 2 and w[0] in ('Ulica', 'Cesta', 'Trieda'):
            return w[0][:-1] + 'u ' + ' '.join(w[1:])
        # a street named after a person is in the genitive (Antona Bernoláka, Dr. Kautza) - unchanged
        if len(w) >= 2 and all(x[:1].isupper() for x in w) and not w[0].endswith('á') \
                and w[-1].endswith(('a', 'ho', 'ého', 'ej', 'ova', 'eho', 'ího')):
            return name
        first = w[0]
        w[0] = a(first)
        # adjective + noun (Bratislavská cesta) - the second word too
        if first.endswith('á') and len(w) > 1 and w[1].lower() not in ('na', 'do', 'pri', 'k', 'za'):
            w[1] = a(w[1])
        return ' '.join(w)

    def km(self, m):
        k = m / 1000
        if k >= 2.75:
            n = int(round(k))
            return f'{n} ' + ('kilometre' if 2 <= n <= 4 else 'kilometrov')
        n = round(k * 2) / 2
        if n == 1: return '1 kilometer'
        s = f'{n:.1f}'.replace('.', ',').replace(',0', '')
        return s + (' kilometra' if ',' in s else (' kilometre' if 2 <= n <= 4 else ' kilometrov'))

    def m(self, m):
        return f'{m} metrov'

    def side(self, a):
        return 'vpravo' if a > 0 else 'vľavo'

    def turn(self, a):
        x = abs(a)
        if x >= 115: return 'odboč ostro ' + self.side(a)
        if x >= 55: return 'odboč ' + self.side(a)
        return 'odboč mierne ' + self.side(a)

    def road(self, tags):
        hw = tags.get('highway', '')
        name = tags.get('name')
        if hw == 'track': return 'na poľnú cestu'
        if hw == 'cycleway' or (hw in ('path', 'footway') and tags.get('bicycle') == 'designated'):
            return 'na cyklochodník' + (f' {name}' if name else '')
        if hw in ('footway', 'path', 'pedestrian', 'steps'): return 'na chodník'
        if name:
            if name.split(' ')[0].lower() in self.PREP:
                return 'do ulice ' + name
            return 'na ' + self.acc(name)
        if hw in MAJOR: return 'na hlavnú cestu'
        if hw == 'service': return 'na úzku cestu'
        return self.unnamed

    unnamed = 'do ulice'

    def bus_stop(self, name): return 'pri zastávke ' + name
    def roundabout(self, n):
        return f'na kruhovom objazde choď {self.ORD[n - 1] if n <= len(self.ORD) else str(n) + "."} výjazdom'
    signals = 'na semaforoch'
    end_of_road = 'na konci cesty'
    crossing = ' a prejdi cez priechod'
    uturn = 'otoč sa'
    def sbend(self, first): return f'odboč {self.side(first)} a hneď {self.side(-first)}'
    def cross(self, major, crossing):
        return 'prejdi rovno cez ' + ('hlavnú cestu' if major else 'cestu') + (' po priechode' if crossing else '')
    def fork(self, t): return 'drž sa ' + self.side(t)
    def contra(self, ok):
        return 'vojdeš do protismeru, cyklisti môžu, pozor na autá' if ok else 'pozor, ideš jednosmerkou v protismere'
    rail = 'pozor, železničné priecestie'
    def back_then(self, m): return f'potom {self.km(m)} späť tou istou cestou, ktorou si prišiel'
    def back_now(self, m): return f'teraz pôjdeš {self.km(m)} späť tou istou cestou, ktorou si prišiel'
    end = 'si v cieli trasy'
    join_contra, join_back, join_next = ', ', ' a ', ' a hneď '
    def no_change(self, m): return f' Potom {self.km(m)} bez zmeny.'
    def ahead(self, m, text): return f'O {self.m(m)} {text}.'


LANG = arg('--lang', 'en')
T = {'en': EN, 'sk': SK}[LANG]()


# ------------------------------------------------------------------ data

def load(gpx, osmjson):
    R = gpxio.route(gpx)
    d = json.load(open(osmjson))
    node, ntag, ways, pois = {}, {}, {}, []
    for e in d['elements']:
        if e['type'] == 'node' and 'lat' in e:
            node[e['id']] = (e['lat'], e['lon'])
            if e.get('tags'): ntag[e['id']] = e['tags']
        if e['type'] == 'way' and 'nodes' in e and 'highway' in e.get('tags', {}):
            ways[e['id']] = e
        if 'tags' in e and (e['type'] != 'way' or 'highway' not in e['tags']):
            c = e.get('center') or ({'lat': e['lat'], 'lon': e['lon']} if 'lat' in e else None)
            if c: pois.append((c['lat'], c['lon'], e['tags']))
    return R, node, ntag, ways, pois


def build(node, ways):
    nb = defaultdict(set)          # node -> neighbouring nodes (edges)
    ewy = {}                       # (a,b) -> way id
    for wid, w in ways.items():
        hw = w['tags'].get('highway')
        if hw in ('proposed', 'construction', 'platform', 'corridor', 'elevator', 'raceway', 'abandoned'):
            continue
        ns = [n for n in w['nodes'] if n in node]
        for a, b in zip(ns, ns[1:]):
            nb[a].add(b); nb[b].add(a)
            ewy[(a, b)] = wid; ewy[(b, a)] = wid
    return nb, ewy


def match_path(R, node, nb, ewy, ways):
    """Route points -> OSM nodes; fills in the nodes along the way in between (the route is simplified)."""
    grid = defaultdict(list)
    for i, (la, lo) in node.items():
        if i in nb: grid[(round(la * 500), round(lo * 500))].append(i)
    def nearest(la, lo):
        best, bi = 3.0, None
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for i in grid.get((round(la * 500) + dx, round(lo * 500) + dy), []):
                    d = fd(la, lo, *node[i])
                    if d < best: best, bi = d, i
        return bi
    vs = [nearest(la, lo) for la, lo in R]
    path = []
    for k, v in enumerate(vs):
        if v is None: continue
        if path and path[-1] == v: continue
        if path:
            seg = connect(path[-1], v, node, nb, ways, ewy)
            path.extend(seg[1:] if seg else [v])
        else:
            path.append(v)
    return path


def connect(a, b, node, nb, ways, ewy):
    """Shortest path in the graph between a and b (A*, short stretches)."""
    import heapq
    if b in nb[a]: return [a, b]
    goal = node[b]
    lim = fd(*node[a], *goal) * 1.6 + 50
    pq = [(0, 0, a)]
    prev, dist = {a: None}, {a: 0}
    while pq:
        _, g, u = heapq.heappop(pq)
        if u == b: break
        if g > lim or g > dist.get(u, 1e18): continue
        for v in nb[u]:
            ng = g + fd(*node[u], *node[v])
            if ng < dist.get(v, 1e18):
                dist[v], prev[v] = ng, u
                heapq.heappush(pq, (ng + fd(*node[v], *goal), ng, v))
    if b not in prev: return None
    out, u = [], b
    while u is not None:
        out.append(u); u = prev[u]
    return out[::-1]


# ------------------------------------------------------------------ analysis

def analyze(R, node, ntag, ways, pois, nb, ewy):
    P = match_path(R, node, nb, ewy, ways)
    pts = [node[n] for n in P]
    cum = [0.0]
    for i in range(1, len(P)): cum.append(cum[-1] + fd(*pts[i - 1], *pts[i]))
    L = cum[-1]
    wy = [ewy.get((P[i], P[i + 1])) for i in range(len(P) - 1)]

    def dir_at(i, back):
        """route direction 20-35 m before/after node i"""
        j = i
        if back:
            while j > 0 and cum[i] - cum[j] < 20: j -= 1
            return bearing(pts[j], pts[i]) if j != i else None
        while j < len(P) - 1 and cum[j] - cum[i] < 20: j += 1
        return bearing(pts[i], pts[j]) if j != i else None

    def branch_dir(i, nbr):
        """direction of the branch from node i through neighbour nbr (~20 m)"""
        a, b, d = P[i], nbr, 0
        prevn = a
        while d < 20:
            d += fd(*node[prevn], *node[b])
            nxt = [x for x in nb[b] if x != prevn]
            if d >= 20 or len(nxt) != 1: break
            prevn, b = b, nxt[0]
        return bearing(node[a], node[b])

    poi_grid = defaultdict(list)
    for la, lo, tg in pois:
        poi_grid[(round(la * 300), round(lo * 300))].append((la, lo, tg))
    def landmark(la, lo, r=40):
        best = None
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for pla, plo, tg in poi_grid.get((round(la * 300) + dx, round(lo * 300) + dy), []):
                    if fd(la, lo, pla, plo) > r: continue
                    for pr, (k, v, txt) in enumerate(T.POI):
                        if tg.get(k) == v and (best is None or pr < best[0]):
                            best = (pr, txt)
                    if tg.get('highway') == 'bus_stop' and tg.get('name') and (best is None or best[0] > 5):
                        best = (5.5, T.bus_stop(tg['name']))
        return best[1] if best else None

    def relevant(wid):
        """A branch the cyclist (with --walk the pedestrian) could continue on (not a sidewalk along
        the road, a crossing or a driveway)."""
        w = ways.get(wid)
        if not w: return False
        tg = w['tags']; hw = tg.get('highway')
        if tg.get('footway') in ('sidewalk', 'crossing') or tg.get('path') in ('sidewalk', 'crossing') \
                or tg.get('cycleway') == 'crossing' or tg.get('crossing'):
            return False
        if hw == 'service' and tg.get('service') in ('driveway', 'parking_aisle', 'drive-through', 'emergency_access'):
            return False
        mode = 'foot' if WALK else 'bicycle'
        if hw in ('footway', 'path', 'pedestrian', 'steps', 'bridleway', 'corridor', 'platform'):
            return WALK and hw not in ('corridor', 'platform') and tg.get('foot') not in ('no', 'private') \
                or tg.get('bicycle') in ('yes', 'designated') and not WALK
        if tg.get('access') in ('private', 'no') and tg.get(mode) not in ('yes', 'designated', 'permissive'):
            return False
        return hw is not None

    def is_road(wid):
        hw = ways.get(wid, {}).get('tags', {}).get('highway')
        return hw in MAJOR or hw in ('unclassified', 'residential', 'living_street', 'service')

    def crossing_at(j):
        tg = ntag.get(P[j], {})
        if tg.get('highway') == 'crossing' or tg.get('crossing') and tg.get('railway') is None: return True
        w = ways.get(wy[j]) if j < len(wy) else None
        return bool(w and (w['tags'].get('footway') == 'crossing' or w['tags'].get('cycleway') == 'crossing'
                           or w['tags'].get('path') == 'crossing'))

    def idx_at(pos):
        j = 0
        while j < len(P) - 1 and cum[j] < pos: j += 1
        return j

    def heading(a, b):
        return bearing(pts[a], pts[b]) if a != b else None

    # 1) raw events at nodes with relevant branches
    raw = []
    for i in range(1, len(P) - 1):
        n = P[i]
        din, dout = dir_at(i, True), dir_at(i, False)
        if din is None or dout is None: continue
        turn = adiff(dout, din)
        opts = []
        for x in nb[n]:
            if x in (P[i - 1], P[i + 1]): continue
            wid = ewy.get((n, x))
            if not relevant(wid): continue
            a = adiff(branch_dir(i, x), din)
            if abs(a) < 165: opts.append((a, wid))
        if not opts: continue
        # a road passing through the junction to both sides (not a side street of a T)
        sides = defaultdict(list)
        for a, w in opts:
            if is_road(w) and w not in (wy[i - 1], wy[i]):
                tg = ways[w]['tags']
                sides[tg.get('name') or tg.get('ref') or ('#' + tg.get('highway', ''))].append((a, w))
        crossed = [lst for lst in sides.values() if any(a < -25 for a, _ in lst) and any(a > 25 for a, _ in lst)]
        cr_rank = max((RANK.get(ways[w]['tags'].get('highway'), 0) for lst in crossed for _, w in lst), default=-1)
        own = max(RANK.get(ways.get(wy[i - 1], {}).get('tags', {}).get('highway'), 0),
                  RANK.get(ways.get(wy[i], {}).get('tags', {}).get('highway'), 0))
        major = any(ways[w]['tags'].get('highway') in MAJOR for lst in crossed for _, w in lst)
        straightest = abs(turn) <= min(abs(a) for a, _ in opts) + 10
        # T-junction: a turn where no way continues straight on (not even a footway, private road, driveway)
        tee = False
        if abs(turn) >= 55:
            tee = True
            for x in nb[n]:
                if x in (P[i - 1], P[i + 1]): continue
                tg = ways.get(ewy.get((n, x)), {}).get('tags', {})
                if tg.get('footway') in ('sidewalk', 'crossing') or tg.get('cycleway') == 'crossing' \
                        or tg.get('path') in ('sidewalk', 'crossing'):
                    continue
                if abs(adiff(branch_dir(i, x), din)) < 40:
                    tee = False
                    break
        if abs(turn) >= 25 or crossed or not straightest:
            raw.append(dict(i=i, pos=cum[i], turn=turn, fork=not straightest and abs(turn) < 25,
                            major=major, crossed=bool(crossed) and abs(turn) < 45,
                            cross_up=bool(crossed) and cr_rank > own, tee=tee))

    # roundabouts on the route: continuous stretches along junction=roundabout/circular ways
    def is_rb(wid):
        return ways.get(wid, {}).get('tags', {}).get('junction') in ('roundabout', 'circular')
    rbs, k = [], 0
    while k < len(wy):
        if is_rb(wy[k]):
            k0 = k
            while k < len(wy) and is_rb(wy[k]): k += 1
            rbs.append((k0, k))          # entry P[k0], exit P[k]
        else:
            k += 1

    def can_leave(n, x):
        """Can you leave the roundabout at node n via the branch to neighbour x (not a one-way into it)?"""
        w = ways.get(ewy.get((n, x)))
        if not w or is_rb(w['id']) or not relevant(w['id']): return False
        ow = w['tags'].get('oneway')
        if ow in ('yes', '1', 'true', '-1'):
            ns = w['nodes']
            for j in range(len(ns) - 1):
                if (ns[j], ns[j + 1]) == (x, n): return ow == '-1'     # direction x -> n = into the roundabout
                if (ns[j], ns[j + 1]) == (n, x): return ow != '-1'
        return True

    rb_events, rb_spans = [], []
    for k0, k1 in rbs:
        exits, dbg = 0, []
        for j in range(k0 + 1, k1 + 1):
            n = P[j]
            out = [x for x in nb[n] if x not in (P[j - 1], P[j + 1] if j + 1 < len(P) else None)]
            if j == k1:
                exits += 1                     # our exit
                dbg.append('*' + str(ways.get(wy[k1], {}).get('tags', {}).get('name') or ways.get(wy[k1], {}).get('tags', {}).get('highway')))
            else:
                lv = [x for x in out if can_leave(n, x)]
                exits += len(lv) > 0
                dbg += [str(ways[ewy[(n, x)]]['tags'].get('name') or ways[ewy[(n, x)]]['tags'].get('highway')) for x in lv]
        if k1 >= len(P) - 1 or exits < 1:
            continue
        # road after the exit
        road, q = None, k1
        while q < len(wy) and cum[q] - cum[k1] < 80:
            if wy[q] in ways and relevant(wy[q]):
                road = T.road(ways[wy[q]]['tags'])
                if road == T.unnamed: road = None      # unnamed street: say nothing
                break
            q += 1
        lm = landmark(*pts[k0])
        rb_events.append(dict(pos=cum[k0], kind='turn',
                              txt=(lm + ' ' if lm else '') + T.roundabout(exits) + (' ' + road if road else '')))
        rb_spans.append((cum[k0] - 30, cum[k1] + 30))
        if os.environ.get('CUES_DEBUG'):
            print(f'roundabout {cum[k0] / 1000:.2f} km {pts[k0]}: exits {dbg}', file=sys.stderr)

    def in_rb(pos):
        return any(a <= pos <= b for a, b in rb_spans)

    raw = [r for r in raw if not in_rb(r['pos'])]

    # 2) clusters (a junction with footways and crossings = one manoeuvre)
    groups = []
    for r in raw:
        if groups and r['pos'] - groups[-1][-1]['pos'] < 60: groups[-1].append(r)
        else: groups.append([r])

    events = []
    for g in groups:
        s_, e_ = g[0]['i'], g[-1]['i']
        a = idx_at(cum[s_] - 30); b = idx_at(cum[e_] + 30)
        hin, hout = heading(a, s_), heading(e_, b)
        if hin is None or hout is None: continue
        net = adiff(hout, hin)
        big = [r['turn'] for r in g if abs(r['turn']) >= 40]
        # U-turn: the route really goes back (30 m before and 30 m after the cluster are close together)
        uturn = abs(net) >= 150 and fd(*pts[a], *pts[b]) < 30 and 100 < cum[s_] < L - 100
        sbend = (not uturn and abs(net) < 35 and any(t > 0 for t in big) and any(t < 0 for t in big)
                 and cum[e_] - cum[s_] >= 12)
        lo, hi = idx_at(cum[s_] - 12), idx_at(cum[e_] + 25)
        crossing = any(crossing_at(j) for j in range(lo, min(hi + 1, len(P) - 1)))
        signals = any(ntag.get(P[j], {}).get('highway') == 'traffic_signals' for j in range(lo, min(hi + 1, len(P))))
        major = any(r['major'] for r in g)
        crossed = any(r['crossed'] and (r['major'] or r['cross_up']) for r in g) or (crossing and any(r['crossed'] for r in g))
        fork = any(r['fork'] for r in g)
        # road after the manoeuvre (skip a footway/crossing)
        k, road = e_, None
        while k < len(wy) and cum[k] - cum[e_] < 80:
            if relevant(wy[k]) or ways.get(wy[k], {}).get('tags', {}).get('highway') in ('footway', 'path'):
                road = T.road(ways[wy[k]]['tags']) if wy[k] in ways else None
                if relevant(wy[k]): break
            k += 1
        # a bend along the same street is not announced
        nb_in = ways.get(wy[a] if a < len(wy) else None, {}).get('tags', {}).get('name')
        nb_out = ways.get(wy[k] if k < len(wy) else None, {}).get('tags', {}).get('name')
        if nb_in and nb_in == nb_out and abs(net) < 60 and not uturn and not crossed:
            continue
        lm = landmark(*pts[s_])
        tee = any(r.get('tee') for r in g) and abs(net) >= 55
        pref = T.signals + ' ' if signals else (lm + ' ' if lm else (T.end_of_road + ' ' if tee else ''))
        cr = T.crossing if crossing else ''
        if uturn:
            txt, kind = T.uturn, 'uturn'
        elif abs(net) >= 30:
            txt, kind = pref + T.turn(net) + (' ' + road if road else '') + cr, 'turn'
        elif sbend:
            first = next(t for t in big)
            txt = pref + T.sbend(first) + (' ' + road if road else '') + cr
            kind = 'turn'
        elif crossed:
            txt = pref + T.cross(major, crossing)
            kind = 'cross'
        elif fork:
            t = next(r['turn'] for r in g if r['fork'])
            txt, kind = T.fork(t) + (' ' + road if road else ''), 'turn'
        else:
            continue
        events.append(dict(pos=cum[s_], kind=kind, txt=txt))

    events.extend(rb_events)

    # contraflow (one-way against its direction) - when entering such a road
    for k in range(len(wy)):
        wid = wy[k]
        w = ways.get(wid)
        if not w or (k > 0 and wy[k - 1] == wid): continue
        tg = w['tags']
        ow = tg.get('oneway')
        if ow not in ('yes', '1', 'true', '-1') or tg.get('highway') in ('footway', 'cycleway', 'path'): continue
        ns = w['nodes']
        fwd = None
        for j in range(len(ns) - 1):          # direction by segment (a closed way has a node twice)
            if (ns[j], ns[j + 1]) == (P[k], P[k + 1]): fwd = True; break
            if (ns[j], ns[j + 1]) == (P[k + 1], P[k]): fwd = False; break
        if fwd is None: continue
        if ow == '-1': fwd = not fwd
        if fwd or WALK: continue
        ok = tg.get('oneway:bicycle') == 'no' or str(tg.get('cycleway', '')).startswith('opposite') \
            or 'opposite' in str(tg.get('cycleway:left', '')) + str(tg.get('cycleway:right', ''))
        events.append(dict(pos=cum[k], kind='contra', txt=T.contra(ok)))

    # level crossings (one announcement per 150 m)
    last = -1e9
    for i, n in enumerate(P):
        if ntag.get(n, {}).get('railway') in ('level_crossing', 'crossing') and cum[i] - last > 150:
            events.append(dict(pos=cum[i], kind='rail', txt=T.rail))
            last = cum[i]

    # going back the same way
    grid = defaultdict(list)
    for i in range(len(P) - 1):
        grid[(round(pts[i][0] * 1000), round(pts[i][1] * 1000))].append(i)
    rev = [False] * len(P)
    for i in range(1, len(P) - 1):
        bi = bearing(pts[i], pts[i + 1])
        la, lo_ = pts[i]
        for dx in (-1, 0, 1):
            for dy in (-1, 0, 1):
                for j in grid.get((round(la * 1000) + dx, round(lo_ * 1000) + dy), []):
                    if cum[j] < cum[i] - 200 and fd(la, lo_, *pts[j]) < 15 and abs(adiff(bearing(pts[j], pts[j + 1]), bi)) > 150:
                        rev[i] = True
    i = 0
    while i < len(P):
        if rev[i]:
            j = i
            while j < len(P) - 1 and (rev[j] or rev[min(j + 1, len(P) - 1)] or rev[min(j + 2, len(P) - 1)]): j += 1
            length = cum[j] - cum[i]
            if length >= 700:
                events.append(dict(pos=cum[i], kind='back', len=length, txt=T.back_then(length)))
            i = j
        i += 1

    events.append(dict(pos=L, kind='end', txt=T.end))
    events.sort(key=lambda e: e['pos'])
    return events, L, P, pts, cum


def cap(s):
    return s[:1].upper() + s[1:]


def make_cues(events, L):
    # contraflow / going back right after a manoeuvre is joined to it, otherwise it is a cue of its own
    cues = []
    for e in events:
        if cues and e['kind'] in ('contra', 'back') and e['pos'] - cues[-1]['pos'] < 90:
            cues[-1]['text'] += (T.join_contra if e['kind'] == 'contra' else T.join_back) + e['txt']
            cues[-1]['kinds'].append(e['kind'])
            continue
        if cues and e['kind'] not in ('end', 'rail') and e['pos'] - cues[-1]['pos'] < 45 and cues[-1]['kinds'][-1] != 'rail':
            cues[-1]['text'] += T.join_next + e['txt']
            cues[-1]['kinds'].append(e['kind'])
            continue
        t = T.back_now(e['len']) if e['kind'] == 'back' else e['txt']
        cues.append(dict(pos=e['pos'], text=t, kinds=[e['kind']]))
    out = []
    for k, c in enumerate(cues):
        prev = cues[k - 1]['pos'] if k else -1e9
        nxt = cues[k + 1]['pos'] if k + 1 < len(cues) else L
        gap_prev, gap_next = c['pos'] - prev, nxt - c['pos']
        now = cap(c['text']) + '.'
        if gap_next >= LONG_M and 'end' not in c['kinds'] and 'back' not in c['kinds']:
            now += T.no_change(gap_next)
        if c['kinds'] == ['rail']:
            pre_d = 0
        else:
            pre_d = min(PRE_M, gap_prev - PRE_GAP)
        if pre_d >= PRE_MIN and c['pos'] >= PRE_MIN + 30:
            pre_d = int(pre_d // 50 * 50) if pre_d >= 150 else int(pre_d // 10 * 10)
            pre = T.ahead(pre_d, c['text'])
        else:
            pre_d, pre = 0, ''
        out.append(dict(pos=c['pos'], pre_d=pre_d, pre=pre, now=now))
    return out


def main():
    gpx, osmjson, outdir = sys.argv[1:4]
    audio = '--no-audio' not in sys.argv
    R, node, ntag, ways, pois = load(gpx, osmjson)
    nb, ewy = build(node, ways)
    events, L, P, pts, cum = analyze(R, node, ntag, ways, pois, nb, ewy)
    cues = make_cues(events, L)
    base = os.path.splitext(os.path.basename(gpx))[0]
    adir = base + '_audio'
    os.makedirs(os.path.join(outdir, adir), exist_ok=True)

    # point names (wpt in GPX order, without the small tasks - the same indexes as in the app)
    wnames = [w['name'] for w in gpxio.main_wpts(gpx)]

    # cue positions are along OSM nodes; the app compares them with the distance along the GPX route -> remap
    pos_gpx, Lg = gpxio.project_positions(R, pts)
    def remap(p):
        i = bisect.bisect_left(cum, p)
        if i <= 0: return pos_gpx[0]
        if i >= len(cum): return Lg
        u = (p - cum[i - 1]) / (cum[i] - cum[i - 1]) if cum[i] > cum[i - 1] else 0
        return pos_gpx[i - 1] + (pos_gpx[i] - pos_gpx[i - 1]) * u
    for c in cues:
        c['pos'] = Lg if c is cues[-1] and c['pos'] >= L - 1 else remap(c['pos'])

    items, lines = [], ['# AceCyklo spoken cues: position_m\tlead_m\ttext_ahead\ttext_now\taudio_ahead\taudio_now',
                        f'# route {base}, length {L:.0f} m, nodes {len(P)}, language {LANG}']
    for k, c in enumerate(cues):
        a_pre = f'{adir}/p{k:03d}a.ogg' if c['pre'] else ''
        a_now = f'{adir}/p{k:03d}b.ogg'
        if c['pre']: items.append((c['pre'], os.path.join(outdir, a_pre)))
        items.append((c['now'], os.path.join(outdir, a_now)))
        lines.append(f"{c['pos']:.0f}\t{c['pre_d']}\t{c['pre']}\t{c['now']}\t{a_pre}\t{a_now}")
        print(f"{c['pos'] / 1000:6.2f} km  {'[' + str(c['pre_d']) + ' m] ' if c['pre'] else ''}{c['now']}")
    for i, nm in enumerate(wnames):
        nm = nm.replace(':', ',')
        a = f'{adir}/point{i:02d}.ogg'
        items.append((nm + '.', os.path.join(outdir, a)))
        lines.append(f'point\t{i}\t{a}')
    open(os.path.join(outdir, base + '.cues'), 'w', encoding='utf-8').write('\n'.join(lines) + '\n')
    print(f'cues {len(cues)}, sounds {len(items)}', file=sys.stderr)
    if audio:
        import speak
        print('rendered', speak.render(items, T.voice), file=sys.stderr)


if __name__ == '__main__':
    main()
