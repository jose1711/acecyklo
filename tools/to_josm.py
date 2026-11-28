#!/usr/bin/env python3
"""Turns AceCyklo field data (points.txt, voice notes and photos, rides) into a work list for JOSM.

Usage:
  to_josm.py output/ [--adb] [--from YYYY-MM-DD] [--to YYYY-MM-DD] [--tz Europe/Bratislava]
    --adb  first pulls AceCyklo/{points.txt,notes,tracks,navigation/*.gpx} from the phone into output/phone/
    --from/--to  only records from these days (default: everything)
    --no-api  do not download OSM notes into the session (otherwise 1 API request)
    --tz  time zone of the phone (default: the time zone of this computer)

Output in output/:
  review.html  - list by time: what was done, the task, the recording (player), links
                 "JOSM" (remote control: loads the surroundings and selects the object) and "OSM";
                 for quick marks (walking mode) also "JOSM: add node" with the tags
  review.gpx   - points for JOSM as a layer; notes linking to audio/*.wav = audio markers
                 (JOSM plays the WAV right in the map)
  audio/*.wav  - recordings converted for JOSM (the .m4a originals stay in phone/notes)
  review.joz   - JOSM session (File → Open): layers photos (viewer with arrows), recordings
                 (Audio → Next/Previous Marker), route targets, tasks, OSM notes (can be
                 commented/closed), ridden and planned routes; files are referenced by
                 absolute path, the session belongs to this folder
"""
import glob, html, json, math, os, re, subprocess, sys, urllib.parse
from datetime import datetime, timezone
from xml.sax.saxutils import escape

args = [a for a in sys.argv[1:] if not a.startswith('--')]
opts = sys.argv[1:]
if not args: sys.exit(__doc__)
OUT = args[0]
TEL = os.path.join(OUT, 'phone')
def opt(name):
    return opts[opts.index(name) + 1] if name in opts and opts.index(name) + 1 < len(opts) else None
FROM, TO = opt('--from'), opt('--to')

if '--adb' in opts:
    os.makedirs(TEL, exist_ok=True)
    for src in ('points.txt', 'notes', 'tracks'):
        r = subprocess.run(['adb', 'pull', '/sdcard/AceCyklo/' + src, TEL], capture_output=True, text=True)
        if r.returncode: print('adb pull', src, ':', (r.stderr or r.stdout).strip()[-200:])
    # only GPX from navigation (the cue sounds are big)
    os.makedirs(os.path.join(TEL, 'navigation'), exist_ok=True)
    ls = subprocess.run(['adb', 'shell', 'ls', '/sdcard/AceCyklo/navigation'], capture_output=True, text=True).stdout
    for f in ls.split():
        if f.lower().endswith('.gpx'):
            subprocess.run(['adb', 'pull', '/sdcard/AceCyklo/navigation/' + f, os.path.join(TEL, 'navigation')], capture_output=True)


def tel(new, old):
    """Path in the phone folder; data pulled from AceCyklo before 1.16 has Slovak names."""
    p = os.path.join(TEL, new)
    return p if os.path.exists(p) or not os.path.exists(os.path.join(TEL, old)) else os.path.join(TEL, old)


NOTES_DIR = tel('notes', 'poznamky')
from zoneinfo import ZoneInfo
TZ = ZoneInfo(opt('--tz')) if opt('--tz') else datetime.now().astimezone().tzinfo   # time zone of the phone

def local(s):
    """'YYYY-MM-DD HH:MM:SS' (local time of the phone) -> datetime with a time zone."""
    return datetime.strptime(s, '%Y-%m-%d %H:%M:%S').replace(tzinfo=TZ)

def in_range(dt):
    d = dt.strftime('%Y-%m-%d')
    return (not FROM or d >= FROM) and (not TO or d <= TO)

# --- tasks from the navigation GPX (by the OSM link) ---
TASK = {}
NAV = {}          # navigation GPX -> {'trk': [(lat, lon)], 'wpt': [{lat, lon, name, cmt, desc, link, type}]}
for g in sorted(glob.glob(os.path.join(tel('navigation', 'navigacia'), '*.gpx'))):
    t = open(g, encoding='utf-8', errors='replace').read()
    nav = NAV[g] = {'trk': [(float(a), float(b)) for a, b in
                            re.findall(r'<(?:trk|rte)pt lat="([-\d.]+)" lon="([-\d.]+)"', t)], 'wpt': []}
    for w in re.findall(r'<wpt\b.*?</wpt>', t, flags=re.S):
        def f(tag):
            m = re.search(rf'<{tag}>(.*?)</{tag}>', w, flags=re.S)
            return html.unescape(m.group(1)).strip() if m else ''
        ll = re.search(r'lat="([-\d.]+)" lon="([-\d.]+)"', w)
        link = re.search(r'<link href="([^"]+)"', w)
        if ll:
            nav['wpt'].append({'lat': float(ll.group(1)), 'lon': float(ll.group(2)), 'name': f('name'), 'cmt': f('cmt'),
                               'desc': f('desc'), 'type': f('type'), 'link': html.unescape(link.group(1)) if link else ''})
        if not link: continue
        TASK[html.unescape(link.group(1))] = {'cmt': f('cmt'), 'desc': f('desc'), 'type': f('type')}

# --- track from the rides (time -> position) to fill in the position of recordings ---
TRK = []
RIDES = []        # rides within --from/--to (files for the session)
for g in sorted(glob.glob(os.path.join(tel('tracks', 'trasy'), '*.gpx'))):
    m = re.match(r'(\d{4}-\d{2}-\d{2})', os.path.basename(g))
    if m and (not FROM or m.group(1) >= FROM) and (not TO or m.group(1) <= TO) and '<trkpt' in open(g, errors='replace').read():
        RIDES.append(g)
    for la, lo, tm in re.findall(r'<trkpt lat="([-\d.]+)" lon="([-\d.]+)"[^>]*>.*?<time>([^<]+)</time>',
                                 open(g, encoding='utf-8', errors='replace').read(), flags=re.S):
        try:
            TRK.append((datetime.fromisoformat(tm.replace('Z', '+00:00')).timestamp(), float(la), float(lo)))
        except ValueError:
            pass
TRK.sort()

def pos_at(ts):
    """Position from the track at time ts (within 2 min of a track point), otherwise None."""
    import bisect
    i = bisect.bisect_left(TRK, (ts,))
    best = None
    for j in (i - 1, i):
        if 0 <= j < len(TRK) and abs(TRK[j][0] - ts) <= 120 and (best is None or abs(TRK[j][0] - ts) < abs(best[0] - ts)):
            best = TRK[j]
    if best is None: return None
    if 0 < i < len(TRK) and TRK[i - 1][0] <= ts <= TRK[i][0] and TRK[i][0] - TRK[i - 1][0] <= 30:
        a, b = TRK[i - 1], TRK[i]
        u = (ts - a[0]) / (b[0] - a[0]) if b[0] > a[0] else 0
        return a[1] + (b[1] - a[1]) * u, a[2] + (b[2] - a[2]) * u
    return best[1], best[2]

def dist(a, b, c, d):
    k = math.cos(math.radians(a))
    return math.hypot((d - b) * k, c - a) * 111195

# --- records ---
# kinds written by the app; AceCyklo before 1.16 wrote them in Slovak
OLD_KIND = {'hotovo': 'done', 'zrusene': 'undone', 'uloha hotovo': 'task done', 'uloha zrusene': 'task undone',
            'uloha poznamka': 'task note', 'znacka': 'mark'}
items = []
bt = tel('points.txt', 'body.txt')
if os.path.exists(bt):
    for line in open(bt, encoding='utf-8'):
        p = line.rstrip('\n').split('\t')
        if len(p) < 6: continue
        try:
            dt = local(p[0]); la, lo = map(float, p[5].split(','))
        except ValueError:
            continue
        if not in_range(dt): continue
        kind = OLD_KIND.get(p[1], p[1])
        it = {'dt': dt, 'kind': kind, 'num': p[2], 'name': p[3], 'link': p[4], 'lat': la, 'lon': lo, 'audio': []}
        if kind == 'mark':                    # quick mark (walking): the link column holds the tags
            it['tags'], it['link'] = p[4], ''
            it['acc'] = p[6] if len(p) > 6 else ''
        items.append(it)

notes = []
pt = os.path.join(NOTES_DIR, 'notes.txt')
if not os.path.exists(pt): pt = os.path.join(NOTES_DIR, 'poznamky.txt')
if os.path.exists(pt):
    for line in open(pt, encoding='utf-8'):
        p = line.rstrip('\n').split('\t')
        if len(p) < 5: continue
        try:                                  # a line cut off by an app crash etc.
            dt = local(p[0])
            sec = int(p[3])
            la, lo = (float(p[1]), float(p[2])) if p[1] and p[2] else (None, None)
        except ValueError:
            print('skipping a broken line of notes.txt:', line.strip()[:80])
            continue
        if not in_range(dt): continue
        src = 'phone'
        tp = pos_at(dt.timestamp())
        if la is None and tp: la, lo, src = tp[0], tp[1], 'from the ride track'
        notes.append({'dt': dt, 'sec': sec, 'file': p[4], 'lat': la, 'lon': lo, 'src': src, 'used': False})

# recordings -> WAV for JOSM
os.makedirs(os.path.join(OUT, 'audio'), exist_ok=True)
for n in notes:
    src = os.path.join(NOTES_DIR, n['file'])
    n['photo'] = n['file'].lower().endswith('.jpg')     # holding Note in the app = photo
    n['m4a'] = os.path.relpath(src, OUT)
    n['ok'] = os.path.exists(src)
    n['wav'] = n['m4a'] if n['photo'] else 'audio/' + os.path.splitext(n['file'])[0] + '.wav'
    if n['photo']: continue
    dst = os.path.join(OUT, n['wav'])
    if os.path.exists(src) and not os.path.exists(dst):
        subprocess.run(['ffmpeg', '-v', 'error', '-y', '-i', src, '-ac', '1', '-ar', '16000', dst], check=False)

# pairing: a recording belongs to a record if it started within 3 min after it (30 s for 'task note')
# or within 1 min before it and is within 60 m of it
for n in notes:
    best, bd = None, None
    for it in items:
        dtv = (n['dt'] - it['dt']).total_seconds()
        lim = (0, 30) if it['kind'] == 'task note' else (-60, 180)
        if not (lim[0] <= dtv <= lim[1]): continue
        if n['lat'] is not None and dist(n['lat'], n['lon'], it['lat'], it['lon']) > 60 and it['kind'] != 'task note':
            continue
        if bd is None or abs(dtv) < bd: best, bd = it, abs(dtv)
    if best is not None:
        best['audio'].append(n)
        n['used'] = True
for n in notes:
    if not n['used']:
        items.append({'dt': n['dt'], 'kind': 'photo' if n['photo'] else 'voice note', 'num': '',
                      'name': 'Photo' if n['photo'] else f"Note ({n['sec']} s)",
                      'link': '', 'lat': n['lat'], 'lon': n['lon'], 'audio': [n]})
items.sort(key=lambda i: i['dt'])

KIND = {'done': 'point done', 'undone': 'point: done cancelled', 'task done': 'task done',
        'task undone': 'task: done cancelled', 'task note': 'task - recorded answer',
        'mark': 'new object'}

def josm_add(it):
    """JOSM: add a node with the tags of the mark (load the surroundings with the JOSM link first)."""
    tags = '|'.join(t.strip() for t in it['tags'].split(';') if '=' in t)
    return (f"http://127.0.0.1:8111/add_node?lat={it['lat']:.7f}&lon={it['lon']:.7f}"
            f"&addtags={urllib.parse.quote(tags, safe='=|')}")

def josm(it):
    if it['lat'] is None: return ''
    d = 0.0008
    q = f"left={it['lon'] - d * 1.5:.6f}&right={it['lon'] + d * 1.5:.6f}&top={it['lat'] + d:.6f}&bottom={it['lat'] - d:.6f}"
    m = re.search(r'openstreetmap\.org/(node|way|relation)/(\d+)', it['link'])
    if m: q += f"&select={m.group(1)}{m.group(2)}"
    return 'http://127.0.0.1:8111/load_and_zoom?' + q

# --- GPX ---
g = ['<?xml version="1.0" encoding="UTF-8"?>',
     '<gpx version="1.1" creator="AceCyklo to_josm" xmlns="http://www.topografix.com/GPX/1/1">']
for it in items:
    if it['lat'] is None: continue
    task = TASK.get(it['link'], {})
    if it['kind'] in ('voice note', 'photo'):   # a standalone recording/photo: only the marker below
        it['_solo'] = True
    nm = f"{KIND.get(it['kind'], it['kind'])}: {(it['num'] + '. ') if it['num'] not in ('', '-') else ''}{it['name']}"
    desc = '\n'.join(x for x in (task.get('cmt', ''), it['link'], it.get('tags', '')) if x)
    tm = it['dt'].astimezone(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
    if not it.get('_solo'): g.append(f'<wpt lat="{it["lat"]:.6f}" lon="{it["lon"]:.6f}"><time>{tm}</time><name>{escape(nm)}</name>'
             f'<desc>{escape(desc)}</desc>' + (f'<link href="{escape(it["link"])}"/>' if it['link'] else '') + '</wpt>')
    for n in it['audio']:
        if n['lat'] is None or not n['ok']: continue
        ntm = n['dt'].astimezone(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')
        lbl = ('Photo ' if n['photo'] else 'Recording ') + n['dt'].strftime('%H:%M') + ' – ' + it['name']
        g.append(f'<wpt lat="{n["lat"]:.6f}" lon="{n["lon"]:.6f}"><time>{ntm}</time>'
                 f'<name>{escape(lbl)}</name>'
                 f'<link href="{escape(n["wav"])}"><text>{"photo" if n["photo"] else str(n["sec"]) + " s"}</text></link></wpt>')
g.append('</gpx>')
open(os.path.join(OUT, 'review.gpx'), 'w', encoding='utf-8').write('\n'.join(g) + '\n')

# --- HTML ---
# list + viewer: click an item, then arrows for next/previous; each one shows the photo,
# plays the recording and zooms JOSM to the place (all of it can be switched off)
data = []
for k, it in enumerate(items):
    task = TASK.get(it['link'], {})
    num = (it['num'] + '. ') if it['num'] not in ('', '-') else ''
    media = []
    for n in it['audio']:
        media.append(dict(photo=n['photo'], src=n['m4a'] if n['ok'] else '', time=n['dt'].strftime('%H:%M:%S'),
                          sec=n['sec'], nopos=n['lat'] is None,
                          src_pos='' if n['src'] == 'phone' else n['src']))
    mp = ''
    if it['lat'] is not None:
        mp = f'https://www.openstreetmap.org/?mlat={it["lat"]:.6f}&mlon={it["lon"]:.6f}#map=19/{it["lat"]:.6f}/{it["lon"]:.6f}'
    data.append(dict(
        key=f"{it['dt'].isoformat()}|{it['link']}|{it['name']}",
        when=it['dt'].strftime('%d.%m. %H:%M:%S'), kind=KIND.get(it['kind'], it['kind']), title=num + it['name'],
        task=task.get('cmt', ''), tags=it.get('tags', '').replace(';', '  '), acc=it.get('acc', ''),
        media=media, josm=josm(it), add=josm_add(it) if it.get('tags') and it['lat'] is not None else '',
        osm=it['link'], map=mp, nopos=it['lat'] is None and not it['audio']))

h = ['<!doctype html><html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">',
     '<title>AceCyklo – to review</title><style>',
     ':root{--bg:#fff;--fg:#1a1a1a;--mut:#666;--line:#ddd;--acc:#0b63c5;--done:#e8f5e9;--cur:#fff4d6;--panel:#f6f6f4}',
     '@media (prefers-color-scheme:dark){:root{--bg:#161616;--fg:#eee;--mut:#9a9a9a;--line:#333;--acc:#6aa9ff;--done:#1d2b1f;--cur:#3a3220;--panel:#1f1f1f}}',
     'body{background:var(--bg);color:var(--fg);font:15px/1.45 system-ui,sans-serif;margin:0 auto;max-width:980px;padding:0 16px 40vh}',
     'h1{font-size:20px;margin:12px 0 4px} .t{color:var(--mut);font-size:13px} a{color:var(--acc)} .warn{color:#c0392b}',
     '#v{position:sticky;top:0;z-index:2;background:var(--panel);border-bottom:1px solid var(--line);padding:10px 12px;margin:0 -16px;max-height:62vh;overflow:auto}',
     '#v .bar{display:flex;flex-wrap:wrap;gap:6px 10px;align-items:center}',
     '#v button{font:inherit;padding:5px 12px;border:1px solid var(--line);border-radius:6px;background:var(--bg);color:var(--fg);cursor:pointer}',
     '#v button:disabled{opacity:.4;cursor:default} #v .k{font-weight:600;font-size:17px;margin-top:6px} #v .task{white-space:pre-wrap;margin:4px 0}',
     '#v img{max-height:38vh;max-width:100%;border-radius:6px;display:block;margin:6px 0;cursor:zoom-in}',
     '#v audio{width:min(100%,420px);margin:4px 0} #v label{white-space:nowrap} .opts{margin-top:6px}',
     '.it{border-top:1px solid var(--line);padding:8px 6px;display:grid;grid-template-columns:28px 1fr;gap:2px 10px;cursor:pointer}',
     '.it input{margin-top:4px;width:18px;height:18px} .it.ok{background:var(--done)} .it.cur{background:var(--cur);outline:2px solid var(--acc)}',
     '.it .k{font-weight:600} .it .m{color:var(--mut);font-size:13px} .links a{margin-right:12px}',
     'kbd{border:1px solid var(--line);border-radius:3px;padding:0 4px;font-size:12px}</style></head><body>',
     '<div id="v"><div class="t">Click an item in the list, then <kbd>→</kbd>/<kbd>←</kbd> for next/previous.</div></div>',
     f'<h1>To review in JOSM ({len(items)})</h1>',
     '<p class="t">JOSM: Preferences → Remote Control must be enabled. Keys: <kbd>→</kbd>/<kbd>J</kbd> next, '
     '<kbd>←</kbd>/<kbd>K</kbd> previous, <kbd>space</kbd> play/pause, <kbd>R</kbd> recording from the start, '
     '<kbd>H</kbd> done, <kbd>O</kbd> JOSM again, <kbd>U</kbd> add node (mark), <kbd>F</kbd> photo full size. '
     'The <code>review.gpx</code> layer in JOSM has the recordings as audio markers. Ticks are remembered in this browser.</p>',
     '<div id="list"></div>',
     '<iframe name="josm" id="josm" style="display:none"></iframe>',
     '<script>const ITEMS=' + json.dumps(data, ensure_ascii=False).replace('</', '<\\/') + ';</script>',
     r"""<script>
(function(){
var V=document.getElementById('v'), L=document.getElementById('list'), J=document.getElementById('josm'), cur=-1;
function get(k,d){try{var v=localStorage.getItem(k);return v===null?d:v==='1'}catch(e){return d}}
function put(k,v){try{localStorage.setItem(k,v?'1':'0')}catch(e){}}
var opt={josm:get('acecyklo:o:josm',true),play:get('acecyklo:o:play',true),skip:get('acecyklo:o:skip',false)};
function done(i){return get('acecyklo:'+ITEMS[i].key,false)}
function el(t,cls,txt){var e=document.createElement(t);if(cls)e.className=cls;if(txt!=null)e.textContent=txt;return e}
function link(href,txt,josm){var a=el('a',null,txt);a.href=href;a.target=josm?'josm':'_blank';a.onclick=function(e){e.stopPropagation()};return a}
// list
ITEMS.forEach(function(it,i){
  var d=el('div','it'),c=el('input');c.type='checkbox';c.checked=done(i);d.classList.toggle('ok',c.checked);
  c.onclick=function(e){e.stopPropagation()};
  c.onchange=function(){put('acecyklo:'+it.key,c.checked);d.classList.toggle('ok',c.checked);if(i===cur)show(i,false)};
  var b=el('div');b.appendChild(el('div','t',it.when+' · '+it.kind));b.appendChild(el('div','k',it.title));
  var m=[];it.media.forEach(function(x){m.push((x.photo?'📷 ':'🎙 ')+x.time+(x.photo?'':', '+x.sec+' s'))});
  if(it.task)m.unshift(it.task.split('\n')[0]);if(it.tags)m.unshift(it.tags);
  if(m.length)b.appendChild(el('div','m',m.join(' · ')));
  var ln=el('div','links');if(it.josm)ln.appendChild(link(it.josm,'JOSM',1));if(it.add)ln.appendChild(link(it.add,'JOSM: add node',1));
  if(it.osm)ln.appendChild(link(it.osm,'OSM'));if(it.map)ln.appendChild(link(it.map,'map'));
  if(it.nopos)ln.appendChild(el('span','warn','no position'));b.appendChild(ln);
  d.appendChild(c);d.appendChild(b);d.onclick=function(){show(i,true)};L.appendChild(d)});
var rows=L.children;
function josm(i){if(ITEMS[i].josm)J.src=ITEMS[i].josm}
function show(i,go){
  if(i<0||i>=ITEMS.length)return;
  var it=ITEMS[i];V.querySelectorAll('audio').forEach(function(a){a.pause()});
  if(cur>=0)rows[cur].classList.remove('cur');cur=i;rows[i].classList.add('cur');
  V.innerHTML='';
  var bar=el('div','bar'),p=el('button',null,'◀ Previous'),n=el('button',null,'Next ▶');
  p.disabled=i===0;n.disabled=i===ITEMS.length-1;p.onclick=function(){step(-1)};n.onclick=function(){step(1)};
  bar.appendChild(p);bar.appendChild(n);bar.appendChild(el('span','t',(i+1)+'/'+ITEMS.length+' · '+it.when+' · '+it.kind));
  var hl=el('label'),hc=el('input');hc.type='checkbox';hc.checked=done(i);
  hc.onchange=function(){put('acecyklo:'+it.key,hc.checked);rows[i].classList.toggle('ok',hc.checked);rows[i].querySelector('input').checked=hc.checked};
  hl.appendChild(hc);hl.appendChild(document.createTextNode(' done'));bar.appendChild(hl);V.appendChild(bar);
  V.appendChild(el('div','k',it.title));
  if(it.task)V.appendChild(el('div','task',it.task));
  if(it.tags){var tg=el('div','task');tg.appendChild(el('code',null,it.tags));if(it.acc)tg.appendChild(el('span','t',' (GPS ±'+it.acc+' m)'));V.appendChild(tg)}
  var first=null;
  it.media.forEach(function(x){
    var w=el('div');
    if(!x.src){w.appendChild(el('span','warn',(x.photo?'📷 ':'🎙 ')+x.time+' – file missing'));V.appendChild(w);return}
    if(x.photo){var im=el('img');im.src=x.src;im.alt='photo '+x.time;im.onclick=function(){window.open(x.src,'_blank')};im.onload=reveal;
      w.appendChild(el('span','t','📷 '+x.time+(x.nopos?' – no position':'')));w.appendChild(im)}
    else{var a=el('audio');a.controls=true;a.preload='auto';a.src=x.src;if(!first)first=a;
      w.appendChild(el('span','t','🎙 '+x.time+', '+x.sec+' s'+(x.nopos?' – no position':'')+(x.src_pos?' (position '+x.src_pos+')':'')));
      w.appendChild(el('br'));w.appendChild(a)}
    V.appendChild(w)});
  var ln=el('div','links');if(it.josm)ln.appendChild(link(it.josm,'JOSM',1));if(it.add)ln.appendChild(link(it.add,'JOSM: add node (U)',1));
  if(it.osm)ln.appendChild(link(it.osm,'OSM'));if(it.map)ln.appendChild(link(it.map,'map'));V.appendChild(ln);
  var o=el('div','opts t');
  [['josm','zoom JOSM automatically'],['play','play the recording'],['skip','skip done items']].forEach(function(q){
    var l=el('label'),c=el('input');c.type='checkbox';c.checked=opt[q[0]];
    c.onchange=function(){opt[q[0]]=c.checked;put('acecyklo:o:'+q[0],c.checked)};
    l.appendChild(c);l.appendChild(document.createTextNode(' '+q[1]+'  '));o.appendChild(l)});
  V.appendChild(o);
  if(go){if(opt.josm)josm(i);if(opt.play&&first){var pr=first.play();if(pr&&pr.catch)pr.catch(function(){})}}
  reveal();
}
// the current item in the list visible below the panel (also after a photo loads and the panel grows)
function reveal(){if(cur<0)return;var r=rows[cur].getBoundingClientRect(),top=V.getBoundingClientRect().bottom;
  if(r.top<top||r.bottom>innerHeight)scrollBy(0,r.top-top-8)}
function step(d){var i=cur<0?(d>0?0:ITEMS.length-1):cur+d;
  while(opt.skip&&i>=0&&i<ITEMS.length&&done(i))i+=d;
  if(i>=0&&i<ITEMS.length)show(i,true)}
document.addEventListener('keydown',function(e){
  if(e.ctrlKey||e.altKey||e.metaKey||/INPUT|TEXTAREA/.test(e.target.tagName)&&e.target.type!=='checkbox')return;
  var k=e.key,a=V.querySelector('audio');
  if(k==='ArrowRight'||k==='j'){step(1);e.preventDefault()}
  else if(k==='ArrowLeft'||k==='k'){step(-1);e.preventDefault()}
  else if(k===' '&&a){a.paused?a.play():a.pause();e.preventDefault()}
  else if(k==='r'&&a){a.currentTime=0;a.play()}
  else if(k==='h'&&cur>=0){var c=V.querySelector('.bar input');c.checked=!c.checked;c.onchange()}
  else if(k==='o'&&cur>=0)josm(cur);
  else if(k==='u'&&cur>=0&&ITEMS[cur].add)J.src=ITEMS[cur].add;
  else if(k==='f'){var im=V.querySelector('img');if(im)window.open(im.src,'_blank')}
});
})();
</script></body></html>"""]
open(os.path.join(OUT, 'review.html'), 'w', encoding='utf-8').write('\n'.join(h))
print(f'{len(items)} items ({sum(1 for i in items for n in i["audio"] if not n["photo"])} recordings, '
      f'{sum(1 for i in items for n in i["audio"] if n["photo"])} photos, without position '
      f'{sum(1 for i in items if i["lat"] is None)}) -> {OUT}/review.html, review.gpx')

# --- JOSM session (.joz) ---
# Layers (from the top): photos, recordings and records, route targets, tasks, OSM notes, rides, planned routes.
# Photos and recordings are referenced by absolute path (JOSM reads them straight from this folder).
import io, zipfile, urllib.request, json as _json
from xml.sax.saxutils import quoteattr

def gpx_doc(body):
    return ('<?xml version="1.0" encoding="UTF-8"?>\n<gpx version="1.1" creator="AceCyklo to_josm" '
            'xmlns="http://www.topografix.com/GPX/1/1">\n' + '\n'.join(body) + '\n</gpx>\n')

def wpt(lat, lon, name, desc='', link='', time=None):
    return (f'<wpt lat="{lat:.7f}" lon="{lon:.7f}">' + (f'<time>{time}</time>' if time else '')
            + f'<name>{escape(name)}</name>' + (f'<desc>{escape(desc)}</desc>' if desc else '')
            + (f'<link href={quoteattr(link)}/>' if link else '') + '</wpt>')

def utc(dt):
    return dt.astimezone(timezone.utc).strftime('%Y-%m-%dT%H:%M:%SZ')

def near_any(pts, ref, lim=150):
    """Does route pts pass near any point of ref (roughly, ~150 m grid)?"""
    cells = {(round(la / 0.0014), round(lo / 0.002)) for la, lo in ref}
    return any((round(la / 0.0014) + a, round(lo / 0.002) + b) in cells
               for la, lo in pts[::5] for a in (-1, 0, 1) for b in (-1, 0, 1))

layers = []      # (type, name, file in the zip or None, content, extra xml, visible)

# photos: the JOSM viewer with arrows and map centring
photos = [n for n in notes if n['photo'] and n['ok']]
if photos:
    x = ['<show-thumbnails>false</show-thumbnails>']
    for n in sorted(photos, key=lambda n: n['dt']):
        e = f'<geoimage><file>{escape(os.path.abspath(os.path.join(NOTES_DIR, n["file"])))}</file>'
        if n['lat'] is not None:
            e += f'<position lat="{n["lat"]:.7f}" lon="{n["lon"]:.7f}"/>'
        e += f'<exif-time>{int(n["dt"].timestamp() * 1000)}</exif-time></geoimage>'
        x.append(e)
    layers.append(('geoimage', f'Photos ({len(photos)})', None, None, '\n'.join(x), True))

# recordings (audio markers, absolute file:// URIs) and records from points.txt
mk = []
for it in items:
    if it['lat'] is not None and not it.get('_solo'):
        task = TASK.get(it['link'], {})
        nm = f"{KIND.get(it['kind'], it['kind'])}: {(it['num'] + '. ') if it['num'] not in ('', '-') else ''}{it['name']}"
        mk.append(wpt(it['lat'], it['lon'], nm, '\n'.join(x for x in (task.get('cmt', ''), it.get('tags', '')) if x),
                      it['link'], utc(it['dt'])))
    for n in it['audio']:
        if n['photo'] or n['lat'] is None or not n['ok']: continue
        uri = 'file://' + urllib.parse.quote(os.path.abspath(os.path.join(OUT, n['wav'])))
        mk.append(wpt(n['lat'], n['lon'], f"🎙 {n['dt'].strftime('%d.%m. %H:%M')} – {it['name']} ({n['sec']} s)",
                      link=uri, time=utc(n['dt'])))
if mk:
    layers.append(('markers', 'Recordings and records', 'data.gpx', gpx_doc(mk), '', True))

# planned routes the rides or records belong to
ref = [(la, lo) for _, la, lo in TRK] + [(i['lat'], i['lon']) for i in items if i['lat'] is not None]
links = {i['link'] for i in items if i['link']}
navs = [g for g, v in NAV.items() if v['trk'] and (near_any(v['trk'], ref) or any(w['link'] in links for w in v['wpt']))]
targets, quests = [], []
for g in navs:
    for w in NAV[g]['wpt']:
        (quests if w['type'].lower() in ('task', 'uloha') else targets).append(w)
if targets:
    layers.append(('markers', f'Route targets - notes and fixme ({len(targets)})', 'data.gpx',
                   gpx_doc([wpt(w['lat'], w['lon'], w['name'], '\n'.join(x for x in (w['cmt'], w['desc']) if x), w['link'])
                            for w in targets]), '', True))
if quests:
    layers.append(('markers', f'Tasks ({len(quests)})', 'data.gpx',
                   gpx_doc([wpt(w['lat'], w['lon'], w['name'], w['cmt'], w['link']) for w in quests]), '', False))

# OSM notes from the targets - a real notes layer (comment/close right in JOSM)
note_ids = {int(m.group(1)) for w in targets for m in [re.search(r'/note/(\d+)', w['link'])] if m}
if note_ids and '--no-api' not in opts:
    nl = [w for w in targets if re.search(r'/note/\d+', w['link'])]
    S_, N_ = min(w['lat'] for w in nl) - 0.001, max(w['lat'] for w in nl) + 0.001
    W_, E_ = min(w['lon'] for w in nl) - 0.001, max(w['lon'] for w in nl) + 0.001
    try:
        url = (f'https://api.openstreetmap.org/api/0.6/notes.json?bbox={W_:.5f},{S_:.5f},{E_:.5f},{N_:.5f}'
               f'&closed=-1&limit=10000')
        req = urllib.request.Request(url, headers={'User-Agent': 'AceCyklo-to_josm/1.0'})
        feats = _json.load(urllib.request.urlopen(req, timeout=60)).get('features', [])
        def iso(s): return s.replace(' UTC', 'Z').replace(' ', 'T') if s else ''
        osn = ['<?xml version="1.0" encoding="UTF-8"?>', '<osm-notes>']
        got = 0
        for f_ in feats:
            p_ = f_['properties']
            if p_.get('id') not in note_ids: continue
            got += 1
            lo, la = f_['geometry']['coordinates']
            osn.append(f'  <note id="{p_["id"]}" lat="{la}" lon="{lo}" created_at="{iso(p_.get("date_created"))}"'
                       + (f' closed_at="{iso(p_["closed_at"])}"' if p_.get('closed_at') else '') + '>')
            for c in p_.get('comments', []):
                osn.append(f'    <comment action="{c.get("action", "commented")}" timestamp="{iso(c.get("date"))}" '
                           f'uid="{c.get("uid", 0)}" user={quoteattr(c.get("user", ""))} is_new="false">'
                           f'{escape(c.get("text", ""))}</comment>')
            osn.append('  </note>')
        osn.append('</osm-notes>')
        layers.append(('osm-notes', f'OSM notes ({got})', 'data.osn', '\n'.join(osn) + '\n', '', True))
        if got < len(note_ids): print(f'OSM notes: {len(note_ids) - got} of {len(note_ids)} not found (deleted?)')
    except Exception as e:
        print('Could not download the OSM notes:', e)

# ridden and planned routes (track only, the points are in the layers above)
def trk_doc(path):
    t = open(path, encoding='utf-8', errors='replace').read()
    return re.sub(r'<wpt\b.*?</wpt>\s*', '', t, flags=re.S)
for g in RIDES:
    layers.append(('tracks', 'Ride ' + os.path.basename(g)[:-4], 'data.gpx', trk_doc(g), '', True))
for g in navs:
    layers.append(('tracks', 'Plan ' + os.path.basename(g)[:-4], 'data.gpx', trk_doc(g), '', True))

if layers:
    pts = ref or [p for g in navs for p in NAV[g]['trk']]
    if pts:
        clat, clon = sum(p[0] for p in pts) / len(pts), sum(p[1] for p in pts) / len(pts)
    else:
        clat, clon = 0.0, 0.0
    jos = ['<?xml version="1.0" encoding="utf-8"?>', '<josm-session version="0.1">',
           f'  <viewport><center lat="{clat:.6f}" lon="{clon:.6f}"/><scale meter-per-pixel="3.0"/></viewport>',
           '  <layers active="1">']
    buf = io.BytesIO()
    with zipfile.ZipFile(buf, 'w', zipfile.ZIP_DEFLATED) as z:
        for k, (typ, name, fn, content, extra, vis) in enumerate(layers, 1):
            jos.append(f'    <layer index="{k}" name={quoteattr(name)} type="{typ}" version="0.1" '
                       f'visible="{"true" if vis else "false"}">')
            if fn:
                path = f'layers/{k:02d}/{fn}'
                z.writestr(path, content)
                jos.append(f'      <file>{path}</file>')
            if extra: jos.append(extra)
            jos.append('    </layer>')
        jos += ['  </layers>', '</josm-session>']
        z.writestr('session.jos', '\n'.join(jos) + '\n')
    open(os.path.join(OUT, 'review.joz'), 'wb').write(buf.getvalue())
    print(f'JOSM session: {OUT}/review.joz - ' + ', '.join(l[1] for l in layers))
