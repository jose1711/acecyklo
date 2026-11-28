"""Renders raster tiles from tileserver-gl (127.0.0.1:8089) into mbtiles.
Usage: render.py output.mbtiles W,S,E,N zmin-zmax [jpg|565z|p4z]
  jpg  - JPEG q80 (readable by any mbtiles viewer)
  565z - 'Z565' + zlib(RGB565 little-endian): AceCyklo only, decoding on the Ace ~2x faster
         (3.9 ms vs 7.8 ms), no JPEG artefacts, file ~1.8x bigger
  p4z  - 'P4Z1' + zlib(palette 16 x RGB565 LE + 4 bits per pixel, high nibble = left pixel):
         AceCyklo 1.15+ only. One palette for the whole map (from a sample of tiles), so even a colour
         that is rare in a tile (orange main road) stays. ~2.3x smaller than 565z.
         The base map has no text and icons (the app draws them), 16 colours hardly hurt it."""
import sys, math, sqlite3, urllib.request, io, struct, zlib, random, collections
from PIL import Image
import numpy as np
out=sys.argv[1]; W,S,E,N=map(float,sys.argv[2].split(',')); zmin,zmax=map(int,sys.argv[3].split('-'))
FMT=sys.argv[4] if len(sys.argv)>4 else 'jpg'
assert FMT in ('jpg','565z','p4z'), FMT

def fetch(z,x,y):
    png=urllib.request.urlopen(f'http://127.0.0.1:8089/styles/bright/256/{z}/{x}/{y}.png').read()
    return Image.open(io.BytesIO(png)).convert('RGB')

def rgb565(im):
    a=np.asarray(im,dtype=np.uint16)
    return (a[...,0]>>3)<<11 | (a[...,1]>>2)<<5 | (a[...,2]>>3)

def palette16(tiles):
    """16 colours for the whole map: the most common areas + colours far from the ones already chosen
    (weighted by pixel count), refined with k-means. Rare but distinct colours (main road) thus stay."""
    cnt=collections.Counter()
    for im in tiles:
        for c,col in im.getcolors(65536) or []: cnt[col]+=c
    total=sum(cnt.values())
    cols=[(np.array(c,float),n) for c,n in cnt.items() if n>=max(20,total//200000)]
    C=np.array([c for c,n in cols]); Wt=np.array([n for c,n in cols],float)
    pal=[]
    for _ in range(16):
        if pal:
            d=np.min(((C[:,None,:]-np.array(pal)[None,:,:])**2).sum(2),axis=1)**0.5
            score=Wt*d
        else:
            score=Wt
        pal.append(C[int(np.argmax(score))].copy())
    P=np.array(pal)
    for _ in range(8):
        k=np.argmin(((C[:,None,:]-P[None,:,:])**2).sum(2),axis=1)
        for i in range(16):
            m=k==i
            if m.any(): P[i]=(C[m]*Wt[m,None]).sum(0)/Wt[m].sum()
    return [tuple(int(round(v)) for v in p) for p in P]

def t(lon,lat,z):
    n=2**z; x=int((lon+180)/360*n); r=math.radians(lat)
    return x,int((1-math.log(math.tan(r)+1/math.cos(r))/math.pi)/2*n)

ranges=[]
for z in range(zmin,zmax+1):
    x0,y0=t(W,N,z); x1,y1=t(E,S,z); ranges.append((z,x0,x1,y0,y1))

if FMT=='p4z':
    # sample: evenly from all zooms (at most 60 per zoom, up to ~300 in total)
    smp=[]
    rnd=random.Random(1)
    for z,x0,x1,y0,y1 in ranges:
        cells=[(x,y) for x in range(x0,x1+1) for y in range(y0,y1+1)]
        for x,y in rnd.sample(cells,min(60,len(cells))): smp.append(fetch(z,x,y))
    PAL=palette16(smp)
    pimg=Image.new('P',(1,1)); flat=[v for p in PAL for v in p]; pimg.putpalette(flat+[0]*(768-len(flat)))
    # palette in RGB565 LE (the app uses it as is)
    PAL565=struct.pack('<16H',*[(r>>3)<<11|(g>>2)<<5|(b>>3) for r,g,b in PAL])
    print('palette:',' '.join('%02x%02x%02x'%p for p in PAL))

def encode(im):
    if FMT=='jpg':
        buf=io.BytesIO(); im.save(buf,'JPEG',quality=80); return buf.getvalue()
    if FMT=='p4z':
        idx=np.asarray(im.quantize(palette=pimg,dither=Image.Dither.NONE),dtype=np.uint8).reshape(-1)
        packed=(idx[0::2]<<4)|idx[1::2]
        return b'P4Z1'+zlib.compress(PAL565+packed.tobytes(),9)
    # RGB565 without dithering (flat map colours), little-endian like Bitmap.copyPixelsFromBuffer
    return b'Z565'+zlib.compress(rgb565(im).astype('<u2').tobytes(),9)

db=sqlite3.connect(out)
db.executescript("create table if not exists metadata(name text,value text);create table if not exists tiles(zoom_level int,tile_column int,tile_row int,tile_data blob);create unique index if not exists t on tiles(zoom_level,tile_column,tile_row);delete from metadata;")
n=b=0
for z,x0,x1,y0,y1 in ranges:
    for x in range(x0,x1+1):
        for y in range(y0,y1+1):
            d=encode(fetch(z,x,y)); b+=len(d); n+=1
            db.execute('insert or replace into tiles values(?,?,?,?)',(z,x,2**z-1-y,d))
fmtname={'jpg':'jpg','565z':'rgb565z','p4z':'p4z'}[FMT]
for k,v in dict(name='OSM Bright without labels',format=fmtname,type='baselayer',minzoom=str(zmin),maxzoom=str(zmax),bounds=f'{W},{S},{E},{N}',attribution='© OpenStreetMap, OpenMapTiles').items():
    db.execute('insert into metadata values(?,?)',(k,v))
db.commit(); print(n,'tiles,',b//1024,'KB, average',b//n//1024,'KB')
