"""Class histogram of a standard (hprof-conv'd) heap dump: instance counts and sizes per class,
with the app's own classes listed in full, so a leak shows up as too many live viewers or meshes."""
import struct, sys, collections

def main(path):
    d = open(path, 'rb').read()
    p = d.index(b'\0') + 1
    ids = struct.unpack('>I', d[p:p+4])[0]; p += 12
    fid = '>I' if ids == 4 else '>Q'
    def rid(o): return struct.unpack(fid, d[o:o+ids])[0]
    sizes = {2: ids, 4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}
    strings, cls_name = {}, {}
    count = collections.Counter(); bytes_ = collections.Counter()
    arr = collections.Counter(); arrn = collections.Counter()
    tnames = {4: 'boolean[]', 5: 'char[]', 6: 'float[]', 7: 'double[]', 8: 'byte[]', 9: 'short[]', 10: 'int[]', 11: 'long[]'}
    while p < len(d):
        tag = d[p]; ln = struct.unpack('>I', d[p+5:p+9])[0]; p += 9; end = p + ln
        if tag == 0x01:
            strings[rid(p)] = d[p+ids:end].decode('utf-8', 'replace')
        elif tag == 0x02:
            cls_name[rid(p+4)] = rid(p+8+ids)
        elif tag in (0x0C, 0x1C):
            q = p
            while q < end:
                t = d[q]; q += 1
                if t == 0xFF: q += ids
                elif t == 0x01: q += 2*ids
                elif t in (0x02, 0x03): q += ids + 8
                elif t == 0x04: q += ids + 4
                elif t in (0x05, 0x07, 0x89, 0x8a, 0x8b, 0x8c, 0x8d, 0x90): q += ids
                elif t == 0x06: q += ids + 4
                elif t in (0x08, 0x8e): q += ids + 8
                elif t == 0xFE: q += 4 + ids
                elif t == 0x20:
                    q += ids + 4 + 6*ids + 4
                    n = struct.unpack('>H', d[q:q+2])[0]; q += 2
                    for _ in range(n): ty = d[q+2]; q += 3 + sizes[ty]
                    n = struct.unpack('>H', d[q:q+2])[0]; q += 2
                    for _ in range(n): ty = d[q+ids]; q += ids + 1 + sizes[ty]
                    n = struct.unpack('>H', d[q:q+2])[0]; q += 2 + n*(ids+1)
                elif t == 0x21:
                    c = rid(q+ids+4); n = struct.unpack('>I', d[q+2*ids+4:q+2*ids+8])[0]
                    count[c] += 1; bytes_[c] += n; q += 2*ids + 8 + n
                elif t == 0x22:
                    n = struct.unpack('>I', d[q+ids+4:q+ids+8])[0]; c = rid(q+ids+8)
                    count[c] += 1; bytes_[c] += n*ids; q += 2*ids + 8 + n*ids
                elif t == 0x23:
                    n = struct.unpack('>I', d[q+ids+4:q+ids+8])[0]; ty = d[q+ids+8]
                    arr[tnames[ty]] += n*sizes[ty]; arrn[tnames[ty]] += 1; q += ids + 9 + n*sizes[ty]
                elif t == 0xC3:
                    q += ids + 9
                else:
                    print('unknown subtag', hex(t)); break
        p = end
    name = lambda c: strings.get(cls_name.get(c), hex(c))
    print('Primitive arrays:')
    for k, v in arr.most_common(): print(f'  {k:10} {arrn[k]:8} arrays  {v/2**20:8.1f} MB')
    print('Top classes by shallow size:')
    for c, v in bytes_.most_common(15): print(f'  {count[c]:8}  {v/2**20:7.1f} MB  {name(c)}')
    print('App classes (count):')
    for c in sorted(count, key=lambda c: -count[c]):
        n = name(c)
        if 'triposr' in n or 'GLSurfaceView' in n or n.endswith('Bitmap') or 'DirectByteBuffer' in n:
            print(f'  {count[c]:8}  {n}')

if len(sys.argv) == 2:
    main(sys.argv[1])


def paths(path, targets=('com.triposr.mobile.MeshView', 'com.triposr.mobile.Mesh')):
    """Who keeps each instance of [targets] alive: the chain of references from a GC root."""
    d = open(path, 'rb').read()
    p = d.index(b'\0') + 1
    ids = struct.unpack('>I', d[p:p+4])[0]; p += 12
    fid = '>I' if ids == 4 else '>Q'
    def rid(o): return struct.unpack(fid, d[o:o+ids])[0]
    sizes = {2: ids, 4: 1, 5: 2, 6: 4, 7: 8, 8: 1, 9: 2, 10: 4, 11: 8}
    strings, cls_name = {}, {}
    classes = {}      # class id -> (super, [(name, type)], [(name, value id)] statics)
    inst = {}         # object id -> (class id, data offset, length)
    oarr = {}         # array id -> (offset, count)
    roots = {}
    obj_class = {}
    while p < len(d):
        tag = d[p]; ln = struct.unpack('>I', d[p+5:p+9])[0]; p += 9; end = p + ln
        if tag == 0x01: strings[rid(p)] = d[p+ids:end].decode('utf-8', 'replace')
        elif tag == 0x02: cls_name[rid(p+4)] = rid(p+8+ids)
        elif tag in (0x0C, 0x1C):
            q = p
            while q < end:
                t = d[q]; q += 1
                if t == 0xFF: roots[rid(q)] = 'unknown'; q += ids
                elif t == 0x01: roots[rid(q)] = 'JNI global'; q += 2*ids
                elif t in (0x02, 0x03): roots[rid(q)] = 'JNI local' if t == 2 else 'stack frame'; q += ids + 8
                elif t == 0x04: roots[rid(q)] = 'native stack'; q += ids + 4
                elif t in (0x05, 0x07, 0x89, 0x8a, 0x8b, 0x8c, 0x8d, 0x90):
                    roots[rid(q)] = {5: 'system class', 7: 'monitor', 0x8a: 'finalizing', 0x8d: 'vm internal', 0x90: 'unreachable'}.get(t, hex(t)); q += ids
                elif t == 0x06: roots[rid(q)] = 'thread block'; q += ids + 4
                elif t in (0x08, 0x8e): roots[rid(q)] = 'thread' if t == 8 else 'jni monitor'; q += ids + 8
                elif t == 0xFE: q += 4 + ids
                elif t == 0x20:
                    cid = rid(q); sup = rid(q+ids+4); q += ids + 4 + 6*ids + 4
                    n = struct.unpack('>H', d[q:q+2])[0]; q += 2
                    for _ in range(n): ty = d[q+2]; q += 3 + sizes[ty]
                    n = struct.unpack('>H', d[q:q+2])[0]; q += 2; st = []
                    for _ in range(n):
                        nm = rid(q); ty = d[q+ids]
                        if ty == 2: st.append((nm, rid(q+ids+1)))
                        q += ids + 1 + sizes[ty]
                    n = struct.unpack('>H', d[q:q+2])[0]; q += 2; fl = []
                    for _ in range(n): fl.append((rid(q), d[q+ids])); q += ids + 1
                    classes[cid] = (sup, fl, st)
                elif t == 0x21:
                    oid = rid(q); c = rid(q+ids+4); n = struct.unpack('>I', d[q+2*ids+4:q+2*ids+8])[0]
                    inst[oid] = (c, q+2*ids+8, n); q += 2*ids + 8 + n
                elif t == 0x22:
                    oid = rid(q); n = struct.unpack('>I', d[q+ids+4:q+ids+8])[0]; c = rid(q+ids+8)
                    oarr[oid] = (q+2*ids+8, n); obj_class[oid] = c; q += 2*ids + 8 + n*ids
                elif t == 0x23:
                    n = struct.unpack('>I', d[q+ids+4:q+ids+8])[0]; ty = d[q+ids+8]; q += ids + 9 + n*sizes[ty]
                elif t == 0xC3: q += ids + 9
                else: return print('unknown subtag', hex(t))
        p = end
    name = lambda c: strings.get(cls_name.get(c), hex(c))
    # Reverse edges: object -> (holder, field name)
    back = collections.defaultdict(list)
    for oid, (c, off, n) in inst.items():
        o = off; k = c
        while k in classes:
            sup, fl, _ = classes[k]
            for nm, ty in fl:
                if ty == 2:
                    v = rid(o)
                    if v: back[v].append((oid, strings.get(nm, '?')))
                o += sizes[ty]
            k = sup
    for oid, (off, n) in oarr.items():
        for i in range(n):
            v = rid(off + i*ids)
            if v: back[v].append((oid, f'[{i}]'))
    for cid, (_, _, st) in classes.items():
        for nm, v in st:
            if v: back[v].append((cid, 'static ' + strings.get(nm, '?')))
    def label(o):
        if o in inst: return name(inst[o][0])
        if o in oarr: return name(obj_class.get(o)) + '[]'
        if o in classes: return 'class ' + name(o)
        return hex(o)
    want = {c for c in classes if name(c) in targets}
    for oid, (c, _, _) in inst.items():
        if c not in want: continue
        # Breadth-first towards a root, skipping weak/soft references' referent fields.
        prev = {oid: None}; queue = collections.deque([oid]); found = None
        while queue and found is None:
            o = queue.popleft()
            if o in roots or o in classes: found = o; break
            for h, f in back.get(o, []):
                if f == 'referent' or h in prev: continue
                prev[h] = (o, f); queue.append(h)
        print(f'\n{name(c)} {hex(oid)} kept alive by:')
        if found is None: print('  (nothing strong: waiting for collection)'); continue
        chain = []; o = found
        while prev[o] is not None:
            child, f = prev[o]; chain.append(f'  {label(o)} .{f}'); o = child
        print(f'  ROOT ({roots.get(found, "class")})')
        for line in chain[:40]: print(line)


if len(sys.argv) > 2 and sys.argv[2] == 'paths':
    paths(sys.argv[1])
