"""GPX reading for the tools (same as the app: route = trkpt, otherwise rtept; points in file order)."""
import math, sys
import xml.etree.ElementTree as ET


def _local(tag):
    return tag.rsplit('}', 1)[-1]


def _child_text(el, name):
    for c in el:
        if _local(c.tag) == name: return (c.text or '').strip()
    return ''


def route(path, need=2):
    """[(lat, lon)] of the route points; exits with an error with fewer than `need` points."""
    root = ET.parse(path).getroot()
    trk = [(float(e.get('lat')), float(e.get('lon'))) for e in root.iter() if _local(e.tag) == 'trkpt']
    pts = trk or [(float(e.get('lat')), float(e.get('lon'))) for e in root.iter() if _local(e.tag) == 'rtept']
    if len(pts) < need:
        sys.exit(f'{path}: the route has only {len(pts)} points (trkpt/rtept)')
    return pts


def wpts(path):
    """Points (wpt) in file order: dict lat, lon, name, cmt, desc, type, link."""
    out = []
    for e in ET.parse(path).getroot():
        if _local(e.tag) != 'wpt': continue
        link = ''
        for c in e:
            if _local(c.tag) == 'link': link = c.get('href', '')
        out.append({'lat': float(e.get('lat')), 'lon': float(e.get('lon')), 'name': _child_text(e, 'name'),
                    'cmt': _child_text(e, 'cmt'), 'desc': _child_text(e, 'desc'),
                    'type': _child_text(e, 'type'), 'link': link})
    return out


def main_wpts(path):
    """Points the app navigates to (without the small tasks, type=task) - indexes match the app."""
    return [w for w in wpts(path) if w['type'].lower() not in TASK_TYPES]


TASK_TYPES = ('task', 'uloha')   # 'uloha' = files from older versions


def fast_dist(a, b):
    """The same formula as the app (Geo.fastDist): scale by the middle of the segment."""
    k = math.cos(math.radians((a[0] + b[0]) * 0.5))
    return math.hypot((b[1] - a[1]) * k, b[0] - a[0]) * 111195.0


def project_positions(R, pts):
    """For points pts (in route order, e.g. OSM nodes) returns the distance along polyline R in metres
    as the app measures it (Geo.fastDist), and the length of R.

    A point is only searched for around its expected position (previous + step between points): the route
    sometimes goes there and back along the same road or overlaps itself, so the nearest segment need not
    be the right one.
    """
    cum = [0.0]
    for i in range(1, len(R)): cum.append(cum[-1] + fast_dist(R[i - 1], R[i]))

    def proj(i, p):
        a, b = R[i], R[i + 1]
        k = math.cos(math.radians((a[0] + b[0]) * 0.5)) * 111195.0
        m = 111195.0
        bx, by = (b[1] - a[1]) * k, (b[0] - a[0]) * m
        px, py = (p[1] - a[1]) * k, (p[0] - a[0]) * m
        L2 = bx * bx + by * by
        u = 0.0 if L2 == 0 else max(0.0, min(1.0, (px * bx + py * by) / L2))
        return math.hypot(px - u * bx, py - u * by), cum[i] + u * (cum[i + 1] - cum[i])

    out, seg = [], 0
    for j, p in enumerate(pts):
        if j == 0:
            # first point: the nearest segment, the earlier one on a tie
            cand = [proj(i, p) + (i,) for i in range(len(R) - 1)]
            dmin = min(c[0] for c in cand)
            d, pos, seg = next(c for c in cand if c[0] <= dmin + 5)
            out.append(pos)
            continue
        prev = out[-1]
        step = fast_dist(pts[j - 1], p)
        exp = prev + step
        best = None
        i = seg
        while i < len(R) - 1 and cum[i] <= exp + 1.5 * step + 150:
            d, pos = proj(i, p)
            if pos >= prev - 30:
                score = d + 0.3 * abs(pos - exp)
                if best is None or score < best[0]: best = (score, pos, i)
            i += 1
        if best is None:                       # end of the route
            out.append(prev)
            continue
        out.append(max(prev, best[1]))
        seg = best[2]
    return out, cum[-1]
