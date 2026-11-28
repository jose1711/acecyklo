# downloads OpenFreeMap (OpenMapTiles) vector tiles for a bbox into mbtiles
# usage: fetch_vec.py 'https://tiles.example/{z}/{x}/{y}.pbf' out.mbtiles W,S,E,N
import sys, math, sqlite3, urllib.request, gzip, time
url, out = sys.argv[1], sys.argv[2]
W,S,E,N = map(float, sys.argv[3].split(','))
def t(lon,lat,z):
    n=2**z; x=int((lon+180)/360*n); r=math.radians(lat)
    y=int((1-math.log(math.tan(r)+1/math.cos(r))/math.pi)/2*n); return x,y
db=sqlite3.connect(out)
db.executescript("create table if not exists metadata(name text,value text);"
 "create table if not exists tiles(zoom_level int,tile_column int,tile_row int,tile_data blob);"
 "create unique index if not exists t on tiles(zoom_level,tile_column,tile_row);")
n=0
for z in range(0,15):
    x0,y0=t(W,N,z); x1,y1=t(E,S,z)
    for x in range(x0,x1+1):
        for y in range(y0,y1+1):
            req=urllib.request.Request(url.format(z=z,x=x,y=y),headers={'User-Agent':'mbtiles-sample/1.0','Accept-Encoding':'gzip'})
            d=urllib.request.urlopen(req,timeout=60).read()
            if d[:2]!=b'\x1f\x8b': d=gzip.compress(d)
            db.execute("insert or replace into tiles values(?,?,?,?)",(z,x,2**z-1-y,d)); n+=1
for k,v in dict(name='sample',format='pbf',minzoom='0',maxzoom='14',bounds=f'{W},{S},{E},{N}',
                json='{"vector_layers":[]}').items():
    db.execute("insert into metadata values(?,?)",(k,v))
db.commit(); print(n,'tiles')
