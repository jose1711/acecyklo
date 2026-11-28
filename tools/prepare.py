#!/usr/bin/env python3
"""Prepares a mapping trip for AceCyklo - everything with one script.

Asks for the area, tasks, route safety and map zoom and produces:
  - a GPX route through OSM notes (and optionally fixme) - shortest order + BRouter along roads,
  - small StreetComplete tasks along the route (optional) with spoken prompts,
  - spoken turn-by-turn cues (Piper),
  - an offline OSM Bright map without labels + labels for the app,
  - and optionally uploads everything to the phone via adb.

Map, task and cue data come from a Geofabrik PBF excerpt (osmium) - the OSM API is not loaded
(the only API request = the list of open notes in the area). AI is only used optionally
when looking for an area worth mapping (--suggest, via `claude -p`).

Usage:
  prepare.py                      # asks for everything
  prepare.py --suggest            # first suggests an area (density of notes, fixme, tasks)
  prepare.py --walk               # mapping on foot: walking route (BRouter hiking-mountain), 5 km,
                                  # zoom 18, tasks for pedestrians, cues ~60 m ahead
  prepare.py --name trip --center 48.144,17.108 --radius 5 --km 40 --safety 3 --zoom 16 \\
             --tasks y --fixme n --deploy n -y
Output: data/trips/<name>/ (GPX, .cues, _audio/, .mbtiles, log)
Needs: java (BRouter in data/brouter), podman (tilemaker, tileserver-gl), .venv with Piper.
"""
import argparse, datetime, json, math, os, re, shutil, socket, subprocess, sys, time
import urllib.request, urllib.parse
from xml.sax.saxutils import escape, quoteattr

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, 'data')
PY = os.path.join(HERE, '.venv', 'bin', 'python')
SYSPY = shutil.which('python3') or 'python3'       # PIL for rendering the map
if os.path.exists(PY) and os.path.realpath(sys.prefix) != os.path.realpath(os.path.join(HERE, '.venv')):
    os.execv(PY, [PY] + sys.argv)                   # pyosmium and Piper are in the .venv
BROUTER = os.path.join(DATA, 'brouter')
BR_PORT = 17777
MAP = os.path.join(HERE, 'map')
TILEMAKER = 'ghcr.io/systemed/tilemaker:master'
TILESERVER = 'docker.io/maptiler/tileserver-gl:latest'
LAST = os.path.join(DATA, 'prepare_last.json')
UA = {'User-Agent': 'acecyklo-prepare/1.0'}
PROFILES = {1: ('fastbike', 'fast - main roads too'),
            2: ('trekking', 'balanced - cycle routes, smaller roads'),
            3: ('safety', 'safe - avoids busy roads even at the cost of a detour')}
WALK_PROFILE = 'hiking-mountain'   # BRouter: footways, steps, no one-way restrictions
PHONE = '/sdcard/AceCyklo'


# ------------------------------------------------------------------ helpers

def fd(a, b, c, d):
    k = math.cos(math.radians((a + c) / 2))
    return math.hypot((d - b) * k, c - a) * 111195


def say(*a):
    print('»', *a, flush=True)


def run(cmd, **kw):
    say(' '.join(str(c) for c in cmd))
    return subprocess.run([str(c) for c in cmd], check=True, **kw)


def load_last():
    try:
        return json.load(open(LAST))
    except Exception:
        return {}


try:
    import readline          # Backspace, arrows and history in questions (input() without it only edits in the terminal)
    if 'libedit' in (readline.__doc__ or ''):          # Python from uv (.venv) has editline, not GNU readline
        for cmd in ('bind -e', 'bind "^?" ed-delete-prev-char', 'bind "^H" ed-delete-prev-char'):
            readline.parse_and_bind(cmd)
    else:
        readline.parse_and_bind('set editing-mode emacs')
except ImportError:
    pass


def ask(q, default=None, conv=str, yes=False):
    """A question with a default value (Enter = default); not asked with -y."""
    if yes and default is not None:
        return conv(default)
    while True:
        a = input(f'{q}' + (f' [{default}]' if default is not None else '') + ': ').strip()
        if not a and default is not None:
            a = str(default)
        try:
            return conv(a)
        except Exception as e:
            print('  invalid:', e)


def yn(a):
    a = str(a).strip().lower()
    if a in ('y', 'yes', '1', 'true'): return True
    if a in ('n', 'no', '0', 'false'): return False
    raise ValueError('y/n')


def latlon(a):
    la, lo = [float(x) for x in a.replace(' ', '').split(',')]
    assert -90 <= la <= 90 and -180 <= lo <= 180
    return la, lo


def bbox4(a):
    w, s, e, n = [float(x) for x in a.replace(' ', '').split(',')]
    assert w < e and s < n
    return w, s, e, n


def tiles_estimate(bbox, zmin, zmax):
    """Number of tiles of a bounding box at zooms zmin..zmax."""
    w, s, e, n = bbox
    def t(lon, lat, z):
        k = 2 ** z; r = math.radians(lat)
        return int((lon + 180) / 360 * k), int((1 - math.log(math.tan(r) + 1 / math.cos(r)) / math.pi) / 2 * k)
    tot = 0
    for z in range(zmin, zmax + 1):
        x0, y0 = t(w, n, z); x1, y1 = t(e, s, z)
        tot += (x1 - x0 + 1) * (y1 - y0 + 1)
    return tot


def bbox_circle(la, lo, r_km):
    dla = r_km / 111.195
    dlo = r_km / (111.195 * math.cos(math.radians(la)))
    return lo - dlo, la - dla, lo + dlo, la + dla


# ------------------------------------------------------------------ OSM data (PBF excerpt)

PBF = PBF_URL = None


def set_region(region):
    """region = Geofabrik path, e.g. europe/slovakia -> data/slovakia-latest.osm.pbf"""
    global PBF, PBF_URL
    PBF = os.path.join(DATA, region.rsplit('/', 1)[-1] + '-latest.osm.pbf')
    PBF_URL = f'https://download.geofabrik.de/{region}-latest.osm.pbf'


def ensure_pbf(yes):
    if os.path.exists(PBF):
        age = (time.time() - os.path.getmtime(PBF)) / 86400
        say(f'PBF {os.path.basename(PBF)} is {age:.0f} days old')
        if age > 7 and ask('Download a fresh extract from Geofabrik? (y/n)', 'n', yn, yes):
            download_pbf()
    else:
        say('PBF missing, downloading from Geofabrik')
        download_pbf()


def download_pbf():
    tmp = PBF + '.part'
    run(['curl', '-fL', '-A', UA['User-Agent'], '-o', tmp, PBF_URL])
    os.replace(tmp, PBF)


def excerpt(bbox, out, margin=0.01):
    """Excerpt of a bounding box from the PBF (pyosmium; like `osmium extract` with the complete_ways strategy):
    nodes in the box, ways with at least one such node (whole) and relations with such members (whole)."""
    import osmium
    w, s, e, n = bbox
    w, s, e, n = w - margin, s - margin, e + margin, n + margin
    say(f'excerpt {w:.4f},{s:.4f},{e:.4f},{n:.4f} from {os.path.basename(PBF)}')
    inb = lambda l: l.valid() and s <= l.lat <= n and w <= l.lon <= e
    nodes, ways = set(), set()
    if os.path.exists(out): os.remove(out)
    with osmium.BackReferenceWriter(out, ref_src=PBF, overwrite=True) as wr:
        for o in osmium.FileProcessor(PBF).with_locations():
            if o.is_node():
                if inb(o.location):
                    nodes.add(o.id); wr.add_node(o)
            elif o.is_way():
                if any(inb(nd.location) for nd in o.nodes):
                    ways.add(o.id); wr.add_way(o)
            elif o.is_relation():
                if any((m.type == 'w' and m.ref in ways) or (m.type == 'n' and m.ref in nodes) for m in o.members):
                    wr.add_relation(o)
    say(f'excerpt: nodes {len(nodes)}, ways {len(ways)} → {os.path.getsize(out) / 1e6:.1f} MB')


def fixme_points(pbf):
    """Objects with fixme in the excerpt: [(lat, lon, osm, text, description)]"""
    sys.path.insert(0, HERE)
    import osmium

    class H(osmium.SimpleHandler):
        def __init__(self):
            super().__init__()
            self.out = []

        def add(self, kind, oid, la, lo, tags):
            tg = {t.k: t.v for t in tags}
            fx = tg.get('fixme') or tg.get('FIXME')
            if not fx: return
            nm = tg.get('name') or next((f'{k}={tg[k]}' for k in ('amenity', 'shop', 'highway', 'building',
                                                                   'leisure', 'landuse', 'natural') if k in tg),
                                                     'point' if kind == 'node' else 'object')
            self.out.append((la, lo, f'{kind}/{oid}', fx, nm, tg))

        def node(self, n):
            if n.location.valid():
                self.add('node', n.id, n.location.lat, n.location.lon, n.tags)

        def way(self, w):
            try:
                nd = w.nodes[len(w.nodes) // 2]
                self.add('way', w.id, nd.lat, nd.lon, w.tags)
            except Exception:
                pass

    h = H()
    h.apply_file(pbf, locations=True)
    return h.out


def notes_in(bbox):
    """Open OSM notes in a bounding box - one API request."""
    w, s, e, n = bbox
    url = (f'https://api.openstreetmap.org/api/0.6/notes.json?bbox={w:.5f},{s:.5f},{e:.5f},{n:.5f}'
           f'&closed=0&limit=10000')
    say('OSM notes: 1 API request')
    d = json.load(urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=60))
    out = []
    for f in d.get('features', []):
        p = f['properties']
        if p.get('status') != 'open': continue
        lo, la = f['geometry']['coordinates']
        cm = p.get('comments') or []
        first = ' '.join((cm[0].get('text') or '').split()) if cm else ''
        desc = [f"OSM note #{p['id']}"] + [
            f"{c['date'][:10]} {c.get('user', 'anonymous')} ({c['action']}): {' / '.join(l.strip() for l in (c.get('text') or '').splitlines() if l.strip())}"
            for c in cm]
        out.append(dict(lat=la, lon=lo, kind='note', id=p['id'], short=first[:60] or 'note',
                        desc='\n'.join(desc), link=f"https://www.openstreetmap.org/note/{p['id']}"))
    return out


# ------------------------------------------------------------------ BRouter and the order optimization

class BRouter:
    def __enter__(self):
        jar = os.path.join(BROUTER, 'brouter.jar')
        if not os.path.exists(jar):
            sys.exit(f'missing {jar} - download BRouter (see README.md)')
        self.p = subprocess.Popen(['java', '-Xmx800M', '-cp', jar, 'btools.server.RouteServer', 'segments4',
                                   'profiles2', 'custom', str(BR_PORT), '2', '127.0.0.1'],
                                  cwd=BROUTER, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        for _ in range(60):
            try:
                socket.create_connection(('127.0.0.1', BR_PORT), 1).close()
                return self
            except OSError:
                time.sleep(0.5)
        self.p.kill()
        sys.exit('BRouter did not start')

    def __exit__(self, *a):
        self.p.terminate()
        try: self.p.wait(10)
        except Exception: self.p.kill()

    def leg(self, pts, profile):
        """Route through points [(lat, lon)] -> (route points, length m) or an exception."""
        ll = '|'.join(f'{lo:.6f},{la:.6f}' for la, lo in pts)
        url = f'http://127.0.0.1:{BR_PORT}/brouter?lonlats={urllib.parse.quote(ll, safe=",|.")}' \
              f'&profile={profile}&alternativeidx=0&format=geojson'
        r = urllib.request.urlopen(url, timeout=300).read()
        try:
            d = json.loads(r)
        except Exception:
            raise RuntimeError(r.decode('utf-8', 'replace')[:300])
        f = d['features'][0]
        return [(c[1], c[0]) for c in f['geometry']['coordinates']], float(f['properties']['track-length'])

    def route(self, pts, profile, chunk=12):
        """A long route in pieces (BRouter has a point limit). Returns (points, length, skipped indexes)."""
        out, total, bad = [], 0.0, set()
        i = 0
        while i < len(pts) - 1:
            j = min(len(pts) - 1, i + chunk)
            seg = [pts[k] for k in range(i, j + 1) if k not in bad or k in (i, j)]
            try:
                g, L = self.leg(seg, profile)
            except Exception:
                # find a point that cannot be reached (e.g. inside a compound) and skip it
                found = False
                for k in range(i + 1, j):
                    if k in bad: continue
                    try:
                        self.leg([pts[k - 1] if k - 1 not in bad else pts[i], pts[k]], profile)
                    except Exception:
                        bad.add(k); found = True; break
                if not found:
                    raise
                continue
            out.extend(g if not out else g[1:])
            total += L
            i = j
        return out, total, bad


def tour(pts, start):
    """Closed tour from the start through the points (nearest neighbour + 2-opt, straight-line distances)."""
    P = [start] + [(p['lat'], p['lon']) for p in pts]
    n = len(P)
    D = [[fd(*P[i], *P[j]) for j in range(n)] for i in range(n)]
    left = set(range(1, n)); t = [0]
    while left:
        nx = min(left, key=lambda j: D[t[-1]][j]); t.append(nx); left.remove(nx)
    t.append(0)
    improved = True
    while improved:
        improved = False
        for i in range(1, len(t) - 2):
            for j in range(i + 1, len(t) - 1):
                if D[t[i - 1]][t[i]] + D[t[j]][t[j + 1]] > D[t[i - 1]][t[j]] + D[t[i]][t[j + 1]] + 0.1:
                    t[i:j + 1] = t[i:j + 1][::-1]; improved = True
    length = sum(D[t[k]][t[k + 1]] for k in range(len(t) - 1))
    return [k - 1 for k in t[1:-1]], length, D


def _prune(pts, start, max_air):
    """Drops the points with the largest saving per value until the tour fits into max_air."""
    pts = list(pts)
    while pts:
        order, L, D = tour(pts, start)
        if L <= max_air: return [pts[i] for i in order], L
        seq = [0] + [i + 1 for i in order] + [0]
        sv = []
        for k in range(1, len(seq) - 1):
            a, b, c = seq[k - 1], seq[k], seq[k + 1]
            sv.append(((D[a][b] + D[b][c] - D[a][c]) / _weight(pts[b - 1]), b - 1))
        sv.sort(reverse=True)
        # with a large excess drop more points at once (otherwise hundreds of points would take minutes)
        nrm = max(1, min(len(pts) // 10, int(len(pts) * (1 - max_air / L) / 2)))
        for _, i in sorted(sv[:nrm], key=lambda x: -x[1]):
            pts.pop(i)
    return [], 0.0


# value of a note relative to one fixme when choosing targets (notes take precedence)
NOTE_W = 10.0


def _weight(p):
    return NOTE_W if p['kind'] == 'note' else 1.0


def _fill(chosen, rest, start, max_air):
    """Cheapest insertion (cost / value) adds points while the tour fits into max_air."""
    t = [start] + [(p['lat'], p['lon']) for p in chosen] + [start]
    tour_pts = list(chosen)
    L = sum(fd(*t[k], *t[k + 1]) for k in range(len(t) - 1))
    rest = list(rest)
    while rest:
        best = None
        for r, p in enumerate(rest):
            q = (p['lat'], p['lon'])
            for k in range(len(t) - 1):
                c = fd(*t[k], *q) + fd(*q, *t[k + 1]) - fd(*t[k], *t[k + 1])
                if L + c <= max_air and (best is None or c / _weight(p) < best[0]):
                    best = (c / _weight(p), c, r, k)
        if best is None: break
        _, c, r, k = best
        p = rest.pop(r)
        t.insert(k + 1, (p['lat'], p['lon'])); tour_pts.insert(k, p); L += c
    return tour_pts, L


def prune(pts, start, max_air):
    """Choice of targets within the straight-line budget: pruning all points and the notes alone, then
    filling up by cheapest insertion; the choice with the larger value wins (a note = NOTE_W fixme)."""
    # a point you cannot even go to and back never fits; after the filter at least one point
    # always fits, so the result is not empty if there is anything to choose from
    pts = [p for p in pts if 2 * fd(*start, p['lat'], p['lon']) <= max_air]
    best = ([], 0.0)
    for base in (pts, [p for p in pts if p['kind'] == 'note']):
        ch, _ = _prune(base, start, max_air)
        ids = {id(p) for p in ch}
        # only nearby points for the insertion, otherwise hundreds of points would take long
        rest = sorted((p for p in pts if id(p) not in ids), key=lambda p: fd(*start, p['lat'], p['lon']))[:150]
        ch, _ = _fill(ch, rest, start, max_air)
        if not ch: continue
        order, L, _ = tour(ch, start)
        ch = [ch[i] for i in order]
        sc = (sum(map(_weight, ch)), -L)
        if not best[0] or sc > (sum(map(_weight, best[0])), -best[1]):
            best = (ch, L)
    return best


# ------------------------------------------------------------------ GPX

def write_gpx(path, name, track, wpts):
    o = ['<?xml version="1.0" encoding="UTF-8"?>',
         '<gpx version="1.1" creator="AceCyklo prepare.py" xmlns="http://www.topografix.com/GPX/1/1">']
    for k, w in enumerate(wpts, 1):
        label = ('Note: ' if w['kind'] == 'note' else 'Fixme: ') + w['short']
        o.append(f'<wpt lat="{w["lat"]:.7f}" lon="{w["lon"]:.7f}"><name>{escape(label)}</name>'
                 f'<cmt>{escape(w["short"])}</cmt><desc>{escape(w["desc"])}</desc>'
                 f'<link href={quoteattr(w["link"])}/><type>osm-{w["kind"]}</type></wpt>')
    o.append(f'<trk><name>{escape(name)}</name><trkseg>')
    o += [f'<trkpt lat="{la:.6f}" lon="{lo:.6f}"/>' for la, lo in track]
    o += ['</trkseg></trk>', '</gpx>']
    open(path, 'w', encoding='utf-8').write('\n'.join(o) + '\n')


def drop_dup_quests(gpx):
    """Removes tasks from quests.py that are also a target of the route (the same link)."""
    s = open(gpx, encoding='utf-8').read()
    main = set(re.findall(r'<link href="([^"]+)"/><type>osm-', s))
    def keep(m):
        lk = re.search(r'<link href="([^"]+)"', m.group(0))
        return '' if lk and lk.group(1) in main else m.group(0)
    s2 = re.sub(r'<wpt\b(?:(?!</wpt>).)*?<type>task</type>.*?</wpt>\s*', keep, s, flags=re.S)
    open(gpx, 'w', encoding='utf-8').write(s2)


# ------------------------------------------------------------------ map

PODMAN = ['podman']


def podman_ok():
    """Does podman work? If not because of overlay (kernel updated without a reboot), use temporary
    vfs storage in data/podman-vfs (slower and takes a few GB, but works without the overlay module)."""
    global PODMAN
    try:
        subprocess.run(PODMAN + ['info'], check=True, capture_output=True, timeout=60)
        return True
    except Exception as e:
        err = getattr(e, 'stderr', b'') or b''
        if b'overlay' not in err:
            say('podman does not work:', err.decode('utf-8', 'replace').strip().splitlines()[-1:] or e)
            return False
    say('podman: overlay does not work (kernel updated without a reboot) - using temporary vfs storage')
    PODMAN = ['podman', '--storage-driver', 'vfs', '--root', os.path.join(DATA, 'podman-vfs'),
              '--runroot', f'/run/user/{os.getuid()}/acecyklo-podman']
    try:
        subprocess.run(PODMAN + ['info'], check=True, capture_output=True, timeout=60)
        return True
    except Exception as e:
        say('vfs does not work either:', e)
        return False


def ensure_sprites():
    need = ['sprite.json', 'sprite.png', 'sprite@2x.json', 'sprite@2x.png']
    if all(os.path.exists(os.path.join(MAP, f)) for f in need): return
    base = 'https://raw.githubusercontent.com/openmaptiles/osm-bright-gl-style/gh-pages/'
    for f in need:
        run(['curl', '-fsSL', '-o', os.path.join(MAP, f), base + f])


def make_map(work, pbf, bbox, zmax, out, fmt='p4z'):
    if not podman_ok():
        say('No map will be made (no podman). The rest continues.')
        return False
    ensure_sprites()
    srv = os.path.join(work, 'srv')
    os.makedirs(os.path.join(srv, 'styles', 'bright'), exist_ok=True)
    os.makedirs(os.path.join(srv, 'data'), exist_ok=True)
    os.makedirs(os.path.join(srv, 'fonts'), exist_ok=True)
    vec = os.path.join(srv, 'data', 'vec.mbtiles')
    if os.path.exists(vec): os.remove(vec)
    shutil.copy(pbf, os.path.join(srv, 'data', 'area.osm.pbf'))
    run(PODMAN + ['run', '--rm', '--userns=keep-id', '-v', f'{srv}/data:/data:Z', TILEMAKER,
         '--input', '/data/area.osm.pbf', '--output', '/data/vec.mbtiles',
         '--bbox', ','.join(f'{x:.5f}' for x in bbox)])
    os.remove(os.path.join(srv, 'data', 'area.osm.pbf'))
    shutil.copy(os.path.join(MAP, 'style-bright-no-labels.json'), os.path.join(srv, 'styles', 'bright', 'style.json'))
    for f in os.listdir(MAP):
        if f.startswith('sprite'): shutil.copy(os.path.join(MAP, f), os.path.join(srv, 'styles', 'bright', f))
    json.dump({'options': {'paths': {'root': '/data', 'styles': 'styles', 'fonts': 'fonts', 'mbtiles': 'data'}},
               'styles': {'bright': {'style': 'bright/style.json'}},
               'data': {'v3': {'mbtiles': 'vec.mbtiles'}}}, open(os.path.join(srv, 'config.json'), 'w'))
    name = 'acecyklo-tsgl'
    subprocess.run(PODMAN + ['rm', '-f', name], capture_output=True)
    run(PODMAN + ['run', '-d', '--rm', '--userns=keep-id', '--name', name, '-v', f'{srv}:/data:Z',
         '-p', '127.0.0.1:8089:8080', TILESERVER, '-c', '/data/config.json'], stdout=subprocess.DEVNULL)
    try:
        for _ in range(60):
            try:
                urllib.request.urlopen('http://127.0.0.1:8089/', timeout=2); break
            except Exception:
                time.sleep(1)
        if os.path.exists(out): os.remove(out)
        w, s, e, n = bbox
        run([SYSPY, '-I', os.path.join(MAP, 'render.py'), out, f'{w},{s},{e},{n}', f'12-{zmax}', fmt])
    finally:
        subprocess.run(PODMAN + ['stop', name], capture_output=True)
    run([SYSPY, '-I', os.path.join(MAP, 'labels.py'), vec, out])
    return True


# ------------------------------------------------------------------ area suggestion (AI optional)

def suggest(args, last):
    home = ask('Where do you start from (lat,lon)', last.get('center'), latlon, args.y)
    r = ask('Search within (km)', last.get('suggest_r', 12), float, args.y)
    cell = 2.0
    bbox = bbox_circle(*home, r)
    ensure_pbf(args.y)
    work = os.path.join(DATA, 'trips', '_suggest')
    os.makedirs(work, exist_ok=True)
    pbf = os.path.join(work, 'area.osm.pbf')
    excerpt(bbox, pbf, margin=0)
    notes = notes_in(bbox)
    fx = fixme_points(pbf)
    sys.path.insert(0, HERE)
    import osmium

    class Q(osmium.SimpleHandler):
        """Rough estimates of StreetComplete tasks: missing road surface, shop opening hours, ..."""
        def __init__(self):
            super().__init__(); self.pts = []
        def way(self, w):
            tg = w.tags
            hw = tg.get('highway')
            if hw in ('residential', 'unclassified', 'service', 'track', 'cycleway', 'path') and 'surface' not in tg:
                try:
                    nd = w.nodes[len(w.nodes) // 2]; self.pts.append((nd.lat, nd.lon))
                except Exception: pass
        def node(self, n):
            tg = n.tags
            if (('shop' in tg or tg.get('amenity') in ('cafe', 'restaurant', 'pharmacy', 'pub', 'fast_food'))
                    and 'opening_hours' not in tg) or (tg.get('highway') == 'bus_stop' and 'shelter' not in tg):
                self.pts.append((n.location.lat, n.location.lon))
    q = Q(); q.apply_file(pbf, locations=True)

    k = math.cos(math.radians(home[0]))
    def key(la, lo):
        return (int(math.floor((la - home[0]) * 111.195 / cell)), int(math.floor((lo - home[1]) * 111.195 * k / cell)))
    cells = {}
    def c(kk):
        return cells.setdefault(kk, dict(notes=0, fixme=0, quests=0))
    for p in notes: c(key(p['lat'], p['lon']))['notes'] += 1
    for p in fx: c(key(p[0], p[1]))['fixme'] += 1
    for la, lo in q.pts: c(key(la, lo))['quests'] += 1
    rows = []
    for (i, j), v in cells.items():
        la = home[0] + (i + 0.5) * cell / 111.195
        lo = home[1] + (j + 0.5) * cell / (111.195 * k)
        dist = fd(*home, la, lo) / 1000
        if dist > r: continue
        score = 3 * v['notes'] + 2 * v['fixme'] + 0.1 * v['quests']
        rows.append(dict(center=f'{la:.4f},{lo:.4f}', distance_km=round(dist, 1), **v, score=round(score, 1)))
    rows.sort(key=lambda x: -x['score'])
    print(f'\nBest cells {cell:.0f}×{cell:.0f} km (notes×3 + fixme×2 + estimated tasks×0.1):')
    for k_, x in enumerate(rows[:8], 1):
        print(f" {k_}. {x['center']}  {x['distance_km']:4} km  notes {x['notes']:3}  fixme {x['fixme']:3}"
              f"  tasks~{x['quests']:4}  score {x['score']}")
    pick = None
    if shutil.which('claude') and ask('Ask AI (claude -p) for a recommendation? (y/n)', 'n', yn, args.y):
        prompt = ('You are helping an OSM mapper on a bicycle. From these 2x2 km cells (center lat,lon, distance from '
                  'the start, counts of open OSM notes, fixme and estimated small StreetComplete tasks) choose '
                  'an area ideal for one mapping trip (lots of work, reasonable distance, you may join neighbouring '
                  'cells). Answer in 3-5 sentences and on the last line give exactly '
                  '"AREA: lat,lon,radius_km".\n' + json.dumps(rows[:30], ensure_ascii=False))
        try:
            out = subprocess.run(['claude', '-p', prompt], capture_output=True, text=True, timeout=300).stdout
            print('\nAI:', out.strip())
            m = re.search(r'AREA:\s*([-\d.]+)\s*,\s*([-\d.]+)\s*,\s*([\d.]+)', out)
            if m: pick = (f'{m.group(1)},{m.group(2)}', float(m.group(3)))
        except Exception as e:
            say('AI failed:', e)
    if pick is None and rows:
        n = ask('Number of the cell for the trip', 1, int, args.y)
        pick = (rows[n - 1]['center'], cell * 0.8)
    return home, pick


# ------------------------------------------------------------------ main flow

def only_map(args, last):
    name = args.map_only
    work = os.path.join(DATA, 'trips', name)
    pbf = os.path.join(work, 'area.osm.pbf')
    if not os.path.exists(pbf): sys.exit(f'missing {pbf} - prepare the trip first')
    try:
        v = json.load(open(os.path.join(work, 'trip.json')))
        bbox, zmax = tuple(v['bbox']), v['zoom']
    except Exception:
        bbox = ask('Map box W,S,E,N', last.get('bbox'), bbox4, args.y)
        zmax = ask('Highest zoom', last.get('zoom', 16), int, args.y)
    if args.zoom: zmax = args.zoom
    mb = os.path.join(work, name + '.mbtiles')
    if not make_map(work, pbf, bbox, zmax, mb, args.format): sys.exit(1)
    print(f'map {mb} ({os.path.getsize(mb) / 1e6:.1f} MB)')
    if yn(args.deploy) if args.deploy else ask('Upload the map to the phone? (y/n)', 'y', yn, args.y):
        run(['adb', 'push', mb, f'{PHONE}/maps/'])


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument('--name'); ap.add_argument('--center'); ap.add_argument('--radius', type=float)
    ap.add_argument('--bbox', help='W,S,E,N'); ap.add_argument('--start', help='lat,lon (default: center)')
    ap.add_argument('--km', type=float); ap.add_argument('--safety', type=int, choices=[1, 2, 3])
    ap.add_argument('--zoom', type=int); ap.add_argument('--tasks'); ap.add_argument('--fixme')
    ap.add_argument('--deploy'); ap.add_argument('--suggest', action='store_true')
    ap.add_argument('--walk', action='store_true', help='mapping on foot (walking route, tasks for pedestrians, zoom 18)')
    ap.add_argument('--map-only', metavar='NAME', help='only (re)make the map for an existing trip')
    ap.add_argument('--format', choices=['jpg', '565z', 'p4z'], default='p4z',
                    help='tiles: p4z = 16 colours, ~2.3× smaller than 565z and not slower (AceCyklo 1.15+ only), '
                         '565z = exact colours (1.14+), jpg = for other viewers')
    ap.add_argument('--lang', choices=['en', 'sk'], default='en', help='language of the spoken cues and tasks')
    ap.add_argument('--region', default='europe/slovakia',
                    help='Geofabrik extract to use (path on download.geofabrik.de, default europe/slovakia)')
    ap.add_argument('-y', action='store_true', help='do not ask, take the default/last values')
    args = ap.parse_args()
    set_region(args.region)
    last = load_last()
    Y = args.y
    if args.map_only:
        return only_map(args, last)

    start_hint = None
    if args.suggest:
        home, pick = suggest(args, last)
        if pick:
            args.center, args.radius = pick
            start_hint = f'{home[0]},{home[1]}'

    name = args.name or ask('Trip name (files)', datetime.date.today().strftime('trip_%Y-%m-%d'),
                            lambda s: re.sub(r'[^\w-]+', '_', s).strip('_') or 'trip', Y)
    if args.bbox:
        bbox = bbox4(args.bbox); center = ((bbox[1] + bbox[3]) / 2, (bbox[0] + bbox[2]) / 2)
    elif args.center:
        center = latlon(args.center)
        bbox = bbox_circle(*center, args.radius or ask('Radius (km)', last.get('radius', 5), float, Y))
    else:
        kind = ask('Area: (1) center + radius, (2) box W,S,E,N', 1, int, Y)
        if kind == 2:
            bbox = ask('Box W,S,E,N', last.get('bbox'), bbox4, Y)
            center = ((bbox[1] + bbox[3]) / 2, (bbox[0] + bbox[2]) / 2)
        else:
            center = ask('Center (lat,lon)', last.get('center'), latlon, Y)
            bbox = bbox_circle(*center, ask('Radius (km)', last.get('radius', 5), float, Y))
    start = latlon(args.start) if args.start else ask(
        'Start and end of the route (lat,lon)', start_hint or f'{center[0]:.5f},{center[1]:.5f}', latlon, Y)
    walk = args.walk or ask('Mode: (1) bicycle, (2) on foot', last.get('mode', 1), int, Y) == 2
    km = args.km or ask('Max km of the route', last.get('km_walk', 5) if walk else last.get('km', 40), float, Y)
    if walk:
        safety = last.get('safety', 3)
    else:
        print('Route safety (BRouter):')
        for k, (p, t) in PROFILES.items(): print(f'  {k} = {p}: {t}')
        safety = args.safety or ask('Safety 1-3', last.get('safety', 3), int, Y)
    profile = WALK_PROFILE if walk else PROFILES[safety][0]
    use_fixme = yn(args.fixme) if args.fixme else ask('Route through objects with fixme too? (y/n)', last.get('fixme', 'y'), yn, Y)
    use_q = yn(args.tasks) if args.tasks else ask('Add small StreetComplete tasks along the route? (y/n)', last.get('tasks', 'y'), yn, Y)
    if not args.zoom:
        print('Highest zoom of the map (the app can zoom in 3 more levels by scaling; labels and house numbers')
        print('  are vector, so they stay sharp). Estimate for this area (without extending it for the route):')
        for z, why in ((15, 'overview, fields and forests'), (16, 'recommended - streets and footways in a village'),
                       (17, 'individual buildings, entrances; 4× more tiles and time'),
                       (18, 'on foot - benches, poles, entrances (icons and house numbers from 18)')):
            if z == 18 and not walk: continue
            nt = tiles_estimate(bbox, 12, z)
            print(f'  {z}: {why:50} ~{nt} tiles, ~{nt * 7 / 1024:.0f} MB')
    zmax = args.zoom or ask('Highest zoom of the map', 18 if walk else 16, int, Y)
    zmax = max(13, min(18, zmax))
    json.dump(dict(center=f'{center[0]:.5f},{center[1]:.5f}', radius=args.radius or last.get('radius', 5),
                   bbox=','.join(f'{x:.5f}' for x in bbox), safety=safety, zoom=zmax,
                   km=last.get('km', 40) if walk else km, km_walk=km if walk else last.get('km_walk', 5),
                   mode=2 if walk else 1,
                   fixme='y' if use_fixme else 'n', tasks='y' if use_q else 'n',
                   suggest_r=last.get('suggest_r', 12)), open(LAST, 'w'), ensure_ascii=False, indent=1)

    work = os.path.join(DATA, 'trips', name)
    os.makedirs(work, exist_ok=True)
    say(f'Output: {work}')
    json.dump(dict(bbox=bbox, zoom=zmax, km=km, profile=profile, start=start, walk=walk),
              open(os.path.join(work, 'trip.json'), 'w'))
    ensure_pbf(Y)
    pbf = os.path.join(work, 'area.osm.pbf')
    excerpt(bbox, pbf)

    # route targets
    w, s, e, n = bbox
    inb = lambda la, lo: s <= la <= n and w <= lo <= e
    targets = [p for p in notes_in(bbox) if inb(p['lat'], p['lon'])]
    say(f'open notes: {len(targets)}')
    if use_fixme:
        fx = [dict(lat=la, lon=lo, kind='fixme', short=f'{nm}: {t}'[:60], link=f'https://www.openstreetmap.org/{osm}',
                   desc=f'{osm}\nfixme={t}\n' + ', '.join(f'{k}={v}' for k, v in tg.items()))
              for la, lo, osm, t, nm, tg in fixme_points(pbf) if inb(la, lo)]
        say(f'objects with fixme: {len(fx)}')
        targets += fx
    if not targets:
        sys.exit('There is no target (note/fixme) in the area - make the area larger.')

    gpx = os.path.join(work, name + '.gpx')
    with BRouter() as br:
        # the length along roads is not known in advance: bisect the straight-line budget of the tour
        # (lo = a budget that fitted, hi = one that did not), first estimate = km / 1.35
        best, lo, hi, budget = None, None, None, km * 1000 / 1.35
        d0 = fd(*start, *center) / 1000
        if d0 > km / 3:
            say(f'careful: the start is {d0:.1f} km from the center of the area - few km will be left for work')
        for it in range(7):
            chosen, air = prune(targets, start, budget)
            if not chosen:
                if best: break
                sys.exit(f'No target is closer than {budget / 2000:.1f} km straight-line from the start - increase km.')
            pts = [start] + [(p['lat'], p['lon']) for p in chosen] + [start]
            track, L, bad = br.route(pts, profile)
            if bad:
                say(f'unreachable points skipped: {len(bad)}')
                drop = {id(chosen[k - 1]) for k in bad}
                targets = [t for t in targets if id(t) not in drop]
                chosen = [c for c in chosen if id(c) not in drop]
            say(f'attempt {it + 1}: targets {len(chosen)}, straight-line {air / 1000:.1f} km, along roads {L / 1000:.1f} km')
            ok = L <= km * 1000 * 1.05
            if ok and (best is None or sum(map(_weight, chosen)) > sum(map(_weight, best[0]))):
                best = (chosen, track, L)
            if ok and (L >= km * 1000 * 0.85 or len(chosen) == len(targets)):
                break
            if ok: lo = budget
            else: hi = budget
            if lo is not None and hi is not None:
                if hi - lo < 300: break
                budget = (lo + hi) / 2
            else:
                budget = budget * km * 1000 / max(L, 1)
        if best is None:
            sys.exit('The route did not fit into the given length - increase km or make the area smaller.')
        chosen, track, L = best
    write_gpx(gpx, name, track, chosen)

    # the route may leave the area (start at home) - the excerpt and the map must cover the whole route
    m = 0.005
    rb = (min(lo for la, lo in track) - m, min(la for la, lo in track) - m,
          max(lo for la, lo in track) + m, max(la for la, lo in track) + m)
    if rb[0] < bbox[0] or rb[1] < bbox[1] or rb[2] > bbox[2] or rb[3] > bbox[3]:
        bbox = (min(bbox[0], rb[0]), min(bbox[1], rb[1]), max(bbox[2], rb[2]), max(bbox[3], rb[3]))
        say('the route leaves the area - extending the excerpt and the map')
        excerpt(bbox, pbf)
        json.dump(dict(bbox=bbox, zoom=zmax, km=km, profile=profile, start=start, walk=walk),
                  open(os.path.join(work, 'trip.json'), 'w'))
    say(f'route {L / 1000:.1f} km through {len(chosen)} targets ({sum(c["kind"] == "note" for c in chosen)} notes) → {gpx}')

    lang = ['--lang', args.lang]
    # small tasks along the route
    if use_q:
        run([PY, os.path.join(HERE, 'quests.py'), pbf, gpx, gpx] + (['--walk'] if walk else []) + lang)
        drop_dup_quests(gpx)
        run([PY, os.path.join(HERE, 'quest_audio.py'), gpx] + lang)

    # spoken cues (OSM from the excerpt, not Overpass)
    osmj = os.path.join(work, 'osm.json')
    run([PY, os.path.join(HERE, 'osm_from_pbf.py'), pbf, gpx, osmj])
    with open(os.path.join(work, 'cues.txt'), 'w') as fo:
        run([PY, os.path.join(HERE, 'cues.py'), gpx, osmj, work] + (['--walk'] if walk else []) + lang, stdout=fo)

    # map
    mb = os.path.join(work, name + '.mbtiles')
    have_map = make_map(work, pbf, bbox, zmax, mb, args.format)

    print('\nDone:')
    print(f'  route   {gpx}  ({L / 1000:.1f} km, profile {profile})')
    print(f'  cues    {os.path.join(work, name + ".cues")}  (listing: cues.txt)')
    if have_map: print(f'  map     {mb}  ({os.path.getsize(mb) / 1e6:.1f} MB)')

    # deployment
    dep = yn(args.deploy) if args.deploy else ask('Upload to the phone via adb? (y/n)', 'y', yn, Y)
    if dep:
        run(['adb', 'push', gpx, f'{PHONE}/navigation/'])
        run(['adb', 'push', os.path.join(work, name + '.cues'), f'{PHONE}/navigation/'])
        a = os.path.join(work, name + '_audio')
        # Android 2.3 has no mkdir -p; the navigation folder already exists, ignore the error when repeating
        subprocess.run(['adb', 'shell', f'mkdir {PHONE}/navigation/{name}_audio'], stdin=subprocess.DEVNULL,
                       capture_output=True)
        run(['adb', 'push', a + '/.', f'{PHONE}/navigation/{name}_audio/'])
        if have_map: run(['adb', 'push', mb, f'{PHONE}/maps/'])
        say('On the phone: MENU → Route (GPX) and MENU → Choose map.')


if __name__ == '__main__':
    main()
