#!/usr/bin/env python3
"""Makes a style without labels and without POI icons from OSM Bright (style-local.json).
AceCyklo draws the labels and POI icons itself, always upright (labels.py, icons.py); only the
one-way arrows stay in the raster, as they should rotate with the map.
Usage: style.py style-local.json output/style.json"""
import json, sys
s = json.load(open(sys.argv[1]))
s['sprite'] = '{styleJsonFolder}/sprite'
out = []
for l in s['layers']:
    lay = l.get('layout', {})
    if l['type'] == 'symbol':
        if 'icon-image' not in lay or 'shield' in l['id'] or l['id'] == 'place-city-capital':
            continue
        if l.get('source-layer') in ('poi', 'aerodrome_label'):
            continue
        for k in [k for k in lay if k.startswith('text-')]: del lay[k]
        for k in [k for k in l.get('paint', {}) if k.startswith('text-')]: del l['paint'][k]
    out.append(l)
s['layers'] = out
json.dump(s, open(sys.argv[2], 'w'))
print(len(out), 'layers')
