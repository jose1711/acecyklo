#!/usr/bin/env python3
# Python copy of the target selection logic from Tracker.java (v1.5) - replays a GPX ride and prints the events.
# Usage: python3 tools/sim_navigation.py ride.gpx route.gpx [--done "point name;other name"]
# --done = names of the points at which pressing Done is simulated.
import re, math, sys
import os as _os, sys as _sys
_sys.path.insert(0, _os.path.dirname(_os.path.abspath(__file__)))
import gpxio
ROUTE=sys.argv[2]
R=gpxio.route(ROUTE)
W=[(w['lat'],w['lon'],w['name']) for w in gpxio.main_wpts(ROUTE)]
def fd(a,b,c,e):
    k=math.cos(math.radians((a+c)/2)); return math.hypot((e-b)*k,c-a)*111195
n=len(R); cum=[0]
for i in range(1,n): cum.append(cum[-1]+fd(*R[i-1],*R[i]))
L=cum[-1]; loop=fd(*R[0],*R[-1])<300
def project(la,lo,f,to,prev=None):
    b=project0(la,lo,f,to,None,None)
    if prev is None: return b
    return project0(la,lo,f,to,b[0]+20,prev)
def project0(la,lo,f,to,maxd,prev):
    k=math.cos(math.radians(la))*111195; m=111195; best=(1e18,0,f); bk=1e18
    for i in range(f,to+1):
        bx=(R[i+1][1]-R[i][1])*k; by=(R[i+1][0]-R[i][0])*m; px=(lo-R[i][1])*k; py=(la-R[i][0])*m
        l2=bx*bx+by*by; u=max(0,min(1,(px*bx+py*by)/l2 if l2 else 0)); d=math.hypot(px-u*bx,py-u*by)
        pos=cum[i]+u*(cum[i+1]-cum[i])
        key=d if prev is None else (abs(pos-prev) if d<=maxd else 1e18)
        if prev is not None and d<=maxd and st['rDir']!=0 and (pos-prev)*st['rDir']<-10: key+=500
        if key<bk: bk=key; best=(d,pos,i)
    return best
wOff=[];wPos=[]
for la,lo,_ in W:
    o,p,_=project(la,lo,0,n-2); wOff.append(o); wPos.append(p)
order=sorted(range(len(W)),key=lambda i:wPos[i]); num={i:k+1 for k,i in enumerate(order)}
done=[False]*len(W); skip=[False]*len(W); opt=[o>150 for o in wOff]
DONE_BY_USER=set(sys.argv[sys.argv.index('--done')+1].split(';')) if '--done' in sys.argv[:-1] else set()
st=dict(seen=False,rIdx=-1,rPos=None,rOff=None,rDir=0,dirRef=None,target=-1,arrived=False,near=False)
def ahead(i):
    if st['rDir']==0 or st['rPos'] is None: return None
    d=(wPos[i]-st['rPos'])*st['rDir']
    if loop:
        if d>L/2: d-=L
        if d<-L/2: d+=L
    return d
def inauto(i): return not done[i] and not skip[i] and not opt[i]
def best(la,lo):
    onr=st['rPos'] is not None and st['rOff']<300; b=-1; bk=1e18
    for i in range(len(W)):
        if not inauto(i): continue
        if not onr: k=fd(la,lo,W[i][0],W[i][1])
        elif st['rDir']==0: k=abs(wPos[i]-st['rPos'])
        else:
            a=ahead(i); k=a if a>=-30 else (a+L if loop else 1e9-a)
        if k<bk: bk=k; b=i
    return b
def name(i): return f"{num[i]}. {W[i][2]}" if i>=0 else '—'
def settarget(i,why,tm,km):
    if i!=st['target']:
        st['arrived']=st['near']=st['seen']=False
        print(f"{tm} km{km:5.1f}  target → {name(i)}  ({why})")
    st['target']=i
g=open(sys.argv[1]).read()
P=[(float(a),float(b),tm[11:19]) for a,b,tm in re.findall(r'<trkpt lat="([\d.-]+)" lon="([\d.-]+)">(?:<ele>[^<]*</ele>)?<time>([^<]*)</time>',g)]
settarget(min([i for i in range(len(W)) if inauto(i)],key=lambda i:wPos[i]),'start',P[0][2],0)
for la,lo,tm in P:
    # updateRoute
    f,to=(0,n-2) if st['rIdx']<0 else (max(0,st['rIdx']-30),min(n-2,st['rIdx']+300))
    b=project(la,lo,f,to,st['rPos'] if st['rIdx']>=0 else None)
    if b[0]>100 and st['rIdx']>=0:
        a2=project(la,lo,0,n-2)
        if a2[0]<b[0]: b=a2
    st['rOff'],st['rPos'],st['rIdx']=b
    # direction
    if st['rOff']<=60:
        if st['dirRef'] is None: st['dirRef']=st['rPos']
        else:
            d=st['rPos']-st['dirRef']
            if loop and abs(d)>L/2: d-=math.copysign(L,d)
            if abs(d)>1000: st['dirRef']=st['rPos']; st['rDir']=0
            elif abs(d)>=150:
                nd=1 if d>0 else -1; st['dirRef']=st['rPos']
                if nd!=st['rDir']:
                    old=st['rDir']; st['rDir']=nd; st['seen']=False
                    print(f"{tm} km{st['rPos']/1000:5.1f}  ↺ direction {nd:+d}")
                    c=best(la,lo)
                    if c!=st['target']: settarget(c,'direction',tm,st['rPos']/1000)
    km=st['rPos']/1000
    tg=st['target']; wd=fd(la,lo,W[tg][0],W[tg][1]) if tg>=0 else 1e9
    # autoTarget
    if tg<0 or done[tg] or skip[tg]:
        c=best(la,lo)
        if c>=0: settarget(c,'new',tm,km)
    else:
        a=ahead(tg)
        if (a is not None and a>=-30) or st['arrived']: st['seen']=True
        if st['seen'] and a is not None and a<-150 and st['rOff']<60 and wd>150:
            skip[tg]=True; c=best(la,lo); print(f"{tm} km{km:5.1f}  ⚠ SKIPPED {name(tg)}"); settarget(c,'after skip',tm,km)
        elif st['rOff']>=300:
            c=best(la,lo)
            if c>=0 and c!=tg and fd(la,lo,W[c][0],W[c][1])<wd-300: settarget(c,'off route, closer',tm,km)
    tg=st['target']
    if tg>=0:
        wd=fd(la,lo,W[tg][0],W[tg][1])
        rad=max(30,min(wOff[tg]+25,100)) if wOff[tg]<=150 else 30
        if not st['arrived'] and wd<=rad:
            st['arrived']=True
            u=W[tg][2] in DONE_BY_USER
            print(f"{tm} km{km:5.1f}  ✓ ARRIVED {name(tg)}" + ("  → Done" if u else "  (not marked)"))
            if u:
                done[tg]=True; settarget(best(la,lo),'after Done',tm,km)
print('optional (>150 m from the route):', ', '.join(name(i) for i in order if opt[i]))
