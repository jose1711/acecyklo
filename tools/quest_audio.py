#!/usr/bin/env python3
"""Spoken prompts for the tasks from quests.py: <route>_audio/t_<type>_<id>.ogg ("Task: bus stop. Bin, shelter.").
Usage: quest_audio.py output.gpx [--lang en|sk]   (reads output.json next to it; use the same --lang as quests.py)"""
import json, os, re, sys
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import speak

LANG = sys.argv[sys.argv.index('--lang') + 1] if '--lang' in sys.argv[:-1] else 'en'
def t(en, sk): return sk if LANG == 'sk' else en

gpx = sys.argv[1]
base = re.sub(r'\.gpx$', '', gpx)
found = json.load(open(base + '.json', encoding='utf-8'))
d = base + '_audio'
STOP = t('bus stop', 'zastávka')
HW = {'primary': t('main road', 'hlavná cesta'), 'secondary': t('secondary road', 'cesta druhej triedy'),
      'tertiary': t('tertiary road', 'cesta tretej triedy'), 'residential': t('street', 'ulica'),
      'living_street': t('living street', 'obytná zóna'), 'service': t('service road', 'účelová cesta'),
      'unclassified': t('road', 'cesta'), 'cycleway': t('cycle path', 'cyklochodník'), 'footway': t('footway', 'chodník'),
      'path': t('path', 'cestička'), 'track': t('track', 'poľná cesta'), 'pedestrian': t('pedestrian zone', 'pešia zóna'),
      'bus_stop': STOP, 'crossing': t('crossing', 'priechod'), 'primary_link': t('slip road', 'privádzač'),
      'secondary_link': t('slip road', 'privádzač'), 'tertiary_link': t('slip road', 'privádzač')}
AMENITY = {'bench': t('bench', 'lavička'), 'bicycle_parking': t('bike parking', 'stojan na bicykle'),
           'post_box': t('post box', 'poštová schránka'), 'recycling': t('recycling container', 'kontajner')}
OBJECT = t('object', 'objekt')
items = []
for f in found:
    tg = f['tags']
    what = HW.get(tg.get('highway'))
    if not what:
        what = t('shop', 'obchod') if 'shop' in tg else AMENITY.get(tg.get('amenity'),
               t('business', 'prevádzka') if tg.get('amenity') else OBJECT)
        if what == OBJECT and any(x.startswith(STOP) for x in f['q']): what = STOP
    if f['osm'].startswith('way') and tg.get('highway'): what = t('this section, ', 'tento úsek, ') + what
    # "bus stop: bench (bench)" -> "bench"
    q = [re.sub(r'^[^:]*: ', '', re.sub(r'\s*\(.*\)$', '', x)) for x in f['q']]
    q = [x.replace('max. ', t('maximum ', 'maximálna ')) for x in q]
    q = list(dict.fromkeys(q))
    text = t('Task: ', 'Úloha: ') + what + '.'
    if q: text += ' ' + ', '.join(q[:4]).capitalize() + '.'
    if f['fixme']: text += t(' See fixme.', ' Pozri fixme.')
    items.append((text, os.path.join(d, 't_' + f['osm'].replace('/', '_') + '.ogg')))
print('rendered', speak.render(items, speak.VOICES[LANG]), 'of', len(items))
