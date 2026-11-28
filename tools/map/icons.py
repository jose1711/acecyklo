#!/usr/bin/env python3
"""POI icons for AceCyklo: mapping of OpenMapTiles classes to icons of the Material Design Icons font
(https://pictogrammers.com/library/mdi/, font SIL OFL 1.1, icons Apache 2.0) and a subset of the font.

The app draws the icons itself (always upright, like the labels), the font is stored in the mbtiles
(table `icons`), so a new icon does not need a new version of the app. The glyphs are remapped into
the BMP (U+E000 onwards), because Android 2.3 does not reliably draw characters above U+FFFF in Canvas.drawText.

Standalone usage: icons.py output.ttf   (only the font subset, for testing)"""
import io, logging, os, re, sys, urllib.request

MDI_VER = '7.4.47'
MDI_URL = f'https://cdn.jsdelivr.net/npm/@mdi/font@{MDI_VER}/'
CACHE = os.path.join(os.path.dirname(os.path.abspath(__file__)), '..', 'data', 'mdi', MDI_VER)

# groups = icon colour in the app (Labels.ICON_COLOR)
FOOD, SHOP, HEALTH, TRANSPORT, CULTURE, WATER, PUBLIC = range(7)

# OpenMapTiles class -> (MDI icon, group, from zoom); as before in the raster: useful for a cyclist from z15
CLASS = {
    'bicycle': ('bicycle', TRANSPORT, 15), 'bicycle_rental': ('bicycle-basket', TRANSPORT, 15),
    'drinking_water': ('water', WATER, 15), 'toilets': ('toilet', WATER, 15),
    'fuel': ('gas-station', TRANSPORT, 15), 'grocery': ('cart', SHOP, 15), 'bakery': ('baguette', FOOD, 15),
    'cafe': ('coffee', FOOD, 15), 'restaurant': ('silverware-fork-knife', FOOD, 15),
    'fast_food': ('hamburger', FOOD, 15), 'ice_cream': ('ice-cream', FOOD, 15),
    'beer': ('glass-mug-variant', FOOD, 15), 'bar': ('glass-cocktail', FOOD, 15),
    'pharmacy': ('pill', HEALTH, 15), 'hospital': ('hospital-box', HEALTH, 15),
    'place_of_worship': ('church', CULTURE, 15), 'castle': ('castle', CULTURE, 15),
    'monument': ('pillar', CULTURE, 15), 'attraction': ('star', CULTURE, 15),
    'viewpoint': ('binoculars', CULTURE, 15), 'shelter': ('home-roof', PUBLIC, 15),
    'town_hall': ('town-hall', PUBLIC, 15), 'school': ('school', PUBLIC, 15), 'post': ('email', PUBLIC, 15),
    # less important from z16
    'bus': ('bus', TRANSPORT, 16), 'library': ('book-open-variant', PUBLIC, 16),
    'police': ('police-badge', PUBLIC, 16), 'bank': ('bank', PUBLIC, 16), 'doctors': ('doctor', HEALTH, 16),
    'sports_centre': ('dumbbell', CULTURE, 16), 'information': ('information', CULTURE, 16),
    'shop': ('shopping', SHOP, 16), 'lodging': ('bed', CULTURE, 16),
}
# the subclass takes precedence over the class (tilemaker gives e.g. a bakery as class=shop, subclass=bakery)
SUBCLASS = {
    'bakery': ('baguette', FOOD, 15), 'pastry': ('cupcake', FOOD, 15),
    'charging_station': ('ev-station', TRANSPORT, 16), 'bicycle': ('bicycle', TRANSPORT, 15),
    'muslim': ('mosque', CULTURE, 15), 'jewish': ('synagogue', CULTURE, 15),
    'buddhist': ('temple-buddhist', CULTURE, 15),
}
# special layers
STATION = ('train', TRANSPORT, 13)       # poi class=railway subclass=station (with a name)
AIRPORT = ('airplane', TRANSPORT, 10)    # aerodrome_label with an IATA code


def icon_of(cls, sub):
    """(icon, group, minz) or None."""
    if cls == 'railway':
        return STATION if sub == 'station' else None
    return SUBCLASS.get(sub) if sub in SUBCLASS and (cls in CLASS or cls == 'shop') else CLASS.get(cls)


def names():
    """All used icons in a fixed order (index = U+E000 + i)."""
    out = []
    for v in list(CLASS.values()) + list(SUBCLASS.values()) + [STATION, AIRPORT]:
        if v[0] not in out: out.append(v[0])
    return out


def code(name):
    return 0xE000 + names().index(name)


def _get(f):
    p = os.path.join(CACHE, f.replace('/', '_'))
    if not os.path.exists(p):
        os.makedirs(CACHE, exist_ok=True)
        req = urllib.request.Request(MDI_URL + f, headers={'User-Agent': 'acecyklo-map/1.0'})
        data = urllib.request.urlopen(req, timeout=60).read()
        with open(p + '.tmp', 'wb') as fo: fo.write(data)
        os.replace(p + '.tmp', p)
    return p


def font_bytes():
    """MDI subset with the glyphs at U+E000.. in the order of names(); TTF (glyf) for Android 2.3."""
    logging.getLogger('fontTools').setLevel(logging.ERROR)
    from fontTools.ttLib import TTFont
    from fontTools.subset import Subsetter, Options
    from fontTools.ttLib.tables._c_m_a_p import cmap_format_4
    cps = dict(re.findall(r'"([a-z0-9-]+)": ([0-9A-F]+),', open(_get('scss/_variables.scss')).read()))
    want = names()
    miss = [n for n in want if n not in cps]
    if miss: sys.exit(f'icons missing in MDI {MDI_VER}: {", ".join(miss)}')
    f = TTFont(_get('fonts/materialdesignicons-webfont.ttf'))
    best = f.getBestCmap()
    gnames = [best[int(cps[n], 16)] for n in want]
    opt = Options(); opt.hinting = False; opt.notdef_outline = True; opt.name_IDs = ['*']
    opt.glyph_names = True; opt.layout_features = []
    sub = Subsetter(opt); sub.populate(glyphs=gnames); sub.subset(f)
    tables = []
    for pid, eid in ((0, 3), (3, 1)):
        t = cmap_format_4(4); t.platformID, t.platEncID, t.language = pid, eid, 0
        t.cmap = {0xE000 + i: g for i, g in enumerate(gnames)}
        tables.append(t)
    f['cmap'].tables = tables
    if 'GSUB' in f: del f['GSUB']
    f['OS/2'].usFirstCharIndex, f['OS/2'].usLastCharIndex = 0xE000, 0xE000 + len(gnames) - 1
    buf = io.BytesIO(); f.save(buf)
    return buf.getvalue()


if __name__ == '__main__':
    b = font_bytes()
    open(sys.argv[1], 'wb').write(b)
    print(len(names()), 'icons,', len(b), 'B')
