#!/usr/bin/env python3
"""Cuts ways and landmarks in a bounding box out of a PBF (Geofabrik) into JSON in the Overpass format.
Usage: osm_from_pbf.py input.osm.pbf route.gpx output.json"""
import json, re, sys
import osmium
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
import gpxio

pbf, gpx, out = sys.argv[1:4]
R = gpxio.route(gpx)
S, W = min(a for a, b in R) - 0.004, min(b for a, b in R) - 0.005
N, E = max(a for a, b in R) + 0.004, max(b for a, b in R) + 0.005
inb = lambda la, lo: S <= la <= N and W <= lo <= E

POI = {
    'amenity': {'school', 'kindergarten', 'place_of_worship', 'pharmacy', 'fuel', 'post_office', 'townhall',
                'bus_station', 'restaurant', 'pub', 'cafe', 'bank', 'hospital', 'fire_station', 'police',
                'library', 'community_centre'},
    'shop': {'supermarket', 'convenience', 'bakery', 'bicycle'},
    'railway': {'station', 'halt', 'level_crossing', 'crossing'},
    'highway': {'bus_stop', 'traffic_signals', 'crossing', 'stop', 'give_way'},
    'leisure': {'playground', 'pitch', 'park'},
    'waterway': {'river', 'stream', 'canal'},
}
def is_poi(tags):
    return any(tags.get(k) in v for k, v in POI.items())

class H(osmium.SimpleHandler):
    def __init__(s):
        super().__init__()
        s.ways, s.nodes, s.pois, s.need = [], {}, [], set()
    def node(s, n):
        if not n.location.valid() or not inb(n.location.lat, n.location.lon): return
        tags = dict(n.tags)
        if tags and is_poi(tags):
            s.pois.append({'type': 'node', 'id': n.id, 'lat': n.location.lat, 'lon': n.location.lon, 'tags': tags})
    def way(s, w):
        tags = dict(w.tags)
        hw, ww, poi = 'highway' in tags, tags.get('waterway') in POI['waterway'], is_poi(tags)
        if not (hw or ww or poi): return
        try:
            locs = [(n.ref, n.location.lat, n.location.lon) for n in w.nodes]
        except osmium.InvalidLocationError:
            return
        if not any(inb(la, lo) for _, la, lo in locs): return
        if hw:
            s.ways.append({'type': 'way', 'id': w.id, 'nodes': [r for r, _, _ in locs], 'tags': tags})
            for r, la, lo in locs: s.nodes.setdefault(r, (la, lo))
        if ww or (poi and not hw):
            # waterway: the whole geometry (for "across the stream/bridge"), areas: the centre
            if ww:
                s.pois.append({'type': 'way', 'id': w.id, 'tags': tags, 'geometry': [{'lat': la, 'lon': lo} for _, la, lo in locs]})
            else:
                s.pois.append({'type': 'way', 'id': w.id, 'tags': tags,
                               'center': {'lat': sum(l[1] for l in locs) / len(locs), 'lon': sum(l[2] for l in locs) / len(locs)}})

h = H()
h.apply_file(pbf, locations=True, idx='flex_mem')
# tags of the way nodes (crossings, traffic lights) - second pass only for the needed nodes
need = set(h.nodes)
class T(osmium.SimpleHandler):
    def __init__(s):
        super().__init__(); s.tags = {}
    def node(s, n):
        if n.id in need and len(n.tags): s.tags[n.id] = dict(n.tags)
tt = T(); tt.apply_file(pbf)
els = h.ways + [{'type': 'node', 'id': r, 'lat': la, 'lon': lo, **({'tags': tt.tags[r]} if r in tt.tags else {})}
                for r, (la, lo) in h.nodes.items()] + h.pois
json.dump({'elements': els, 'bbox': [S, W, N, E]}, open(out, 'w'))
print('ways', len(h.ways), 'nodes', len(h.nodes), 'landmarks', len(h.pois))
