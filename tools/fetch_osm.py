#!/usr/bin/env python3
"""Downloads OSM data along a GPX route from Overpass (ways + nodes + landmarks).
Usage: fetch_osm.py route.gpx output.json"""
import re, json, sys, urllib.request, urllib.parse, time
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
import gpxio
R = gpxio.route(sys.argv[1])
line = ','.join(f'{a:.5f},{b:.5f}' for a, b in R)
q = f'''[out:json][timeout:180];
way(around:25,{line})[highway]->.w;
(.w;>;)->.wn;
.w; out body;
node.wn; out body;
(
 nwr(around:60,{line})[amenity~"^(school|kindergarten|place_of_worship|pharmacy|fuel|post_office|townhall|bus_station|restaurant|pub|cafe|bank|hospital|fire_station|police|library|community_centre)$"];
 nwr(around:60,{line})[shop~"^(supermarket|convenience|bakery|bicycle)$"];
 nwr(around:60,{line})[railway~"^(station|halt|level_crossing|crossing)$"];
 nwr(around:60,{line})[highway~"^(bus_stop|traffic_signals|crossing)$"];
 nwr(around:60,{line})[leisure~"^(playground|pitch|park)$"][name];
 nwr(around:80,{line})[waterway~"^(river|stream|canal)$"];
);
out center tags;'''
for url in ('https://overpass.kumi.systems/api/interpreter', 'https://overpass-api.de/api/interpreter',
            'https://overpass.private.coffee/api/interpreter'):
    try:
        req = urllib.request.Request(url, data=urllib.parse.urlencode({'data': q}).encode(),
                                     headers={'User-Agent': 'acecyklo-cues/1.0'})
        d = json.load(urllib.request.urlopen(req, timeout=300))
        break
    except Exception as e:
        print(url, e, file=sys.stderr)
        time.sleep(5)
else:
    sys.exit('Overpass unavailable')
json.dump(d, open(sys.argv[2], 'w'))
from collections import Counter
print(len(d['elements']), Counter(e['type'] for e in d['elements']))
