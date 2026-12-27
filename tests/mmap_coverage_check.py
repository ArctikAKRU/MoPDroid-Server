import os,re,sys
R=os.environ.get('RUN1','/work/data/18414/run1')
def tiles(d,ext):
    p=os.path.join(R,d); s=set(); bad=[]
    if not os.path.isdir(p): sys.exit('MISSING_DIR '+d)
    for f in os.listdir(p):
        if not f.endswith('.'+ext): continue
        m=re.fullmatch(r'(\d+)_(\d+)_(\d+)\.'+ext,f)
        if m: s.add((int(m.group(1)),int(m.group(2)),int(m.group(3))))
        else: bad.append(f)
    return s,bad
maps,bm=tiles('maps','map'); mm,bmm=tiles('mmaps','mmtile'); vm,bvm=tiles('vmaps','vmtile')
print('COUNTS maps=%d mmaps=%d vmaps=%d unparsed=%d/%d/%d'%(len(maps),len(mm),len(vm),len(bm),len(bmm),len(bvm)))
if bm or bvm or bmm: print('UNPARSED_SAMPLE',bm[:3],bvm[:3],bmm[:3])
# densest 5x5 window in map 0 present in maps
xs=sorted({x for (m,x,y) in maps if m==0}); ys=sorted({y for (m,x,y) in maps if m==0})
print('MAP0_RANGE x=%d..%d y=%d..%d n=%d'%(xs[0],xs[-1],ys[0],ys[-1],len(xs)*len(ys)))
best=None
for i in range(len(xs)-4):
    for j in range(len(ys)-4):
        w=[(0,xs[i+a],ys[j+b]) for a in range(5) for b in range(5)]
        c=sum(1 for t in w if t in maps)
        if best is None or c>best[0]: best=(c,w)
c,w=best
print('REGION map0 x=%d..%d y=%d..%d maps_present=%d/25'%(w[0][1],w[-1][1],w[0][2],w[-1][2],c))
miss_mm=[t for t in w if t not in mm]; miss_vm=[t for t in w if t not in vm]
print('REGION_MISSING mmaps=%d vmaps=%d'%(len(miss_mm),len(miss_vm)))
if miss_mm: print('MISS_MM_SAMPLE',miss_mm[:5])
if miss_vm: print('MISS_VM_SAMPLE',miss_vm[:5])
# header sanity on region tiles that exist
for t in w[:6]:
    for d,ext in (('maps','map'),('mmaps','mmtile'),('vmaps','vmtile')):
        f=os.path.join(R,d,'%04d_%02d_%02d.%s'%(t[0],t[1],t[2],ext))
        if not os.path.isfile(f): continue
        sz=os.path.getsize(f)
        with open(f,'rb') as fh: h=fh.read(8)
        print('HDR %s size=%d magic=%s'%(os.path.basename(f),sz,h.hex()))
        assert sz>0, 'ZERO_SIZE '+f
ok = (len(miss_mm)==0 and len(miss_vm)==0 and c==25)
print('MMAP_COVERAGE_PASS' if ok else 'MMAP_COVERAGE_FAIL')
sys.exit(0 if ok else 1)
