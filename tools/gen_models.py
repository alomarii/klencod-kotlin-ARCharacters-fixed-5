import json, math, struct, sys
sin, cos, pi = math.sin, math.cos, math.pi

# ───────── هندسة ─────────
def ellipsoid(c, r, mat, lat=10, lon=16):
    pos, nrm, idx = [], [], []
    for i in range(lat + 1):
        th = pi * i / lat
        for j in range(lon + 1):
            ph = 2 * pi * j / lon
            nx, ny, nz = sin(th) * cos(ph), cos(th), sin(th) * sin(ph)
            pos += [c[0] + r[0] * nx, c[1] + r[1] * ny, c[2] + r[2] * nz]
            mx, my, mz = nx / r[0], ny / r[1], nz / r[2]
            l = math.sqrt(mx * mx + my * my + mz * mz) or 1.0
            nrm += [mx / l, my / l, mz / l]
    for i in range(lat):
        for j in range(lon):
            a = i * (lon + 1) + j
            b = a + lon + 1
            idx += [a, a + 1, b, a + 1, b + 1, b]   # CCW من الخارج
    return dict(pos=pos, nrm=nrm, idx=idx, mat=mat)

FACES = [((1,0,0),(0,1,0),(0,0,1)), ((-1,0,0),(0,0,1),(0,1,0)),
         ((0,1,0),(0,0,1),(1,0,0)), ((0,-1,0),(1,0,0),(0,0,1)),
         ((0,0,1),(1,0,0),(0,1,0)), ((0,0,-1),(0,1,0),(1,0,0))]
def box(c, h, mat):
    pos, nrm, idx = [], [], []
    for n, u, v in FACES:
        hn = sum(abs(n[k]) * h[k] for k in range(3))
        hu = sum(abs(u[k]) * h[k] for k in range(3))
        hv = sum(abs(v[k]) * h[k] for k in range(3))
        base = len(pos) // 3
        for su, sv in ((-1,-1),(1,-1),(1,1),(-1,1)):
            pos += [c[k] + n[k] * hn + u[k] * su * hu + v[k] * sv * hv for k in range(3)]
            nrm += list(n)
        idx += [base, base+1, base+2, base, base+2, base+3]
    return dict(pos=pos, nrm=nrm, idx=idx, mat=mat)

# ───────── دوران ─────────
def qmul(a, b):
    ax, ay, az, aw = a; bx, by, bz, bw = b
    return (aw*bx + ax*bw + ay*bz - az*by, aw*by - ax*bz + ay*bw + az*bx,
            aw*bz + ax*by - ay*bx + az*bw, aw*bw - ax*bx - ay*by - az*bz)
def euler(rx, ry, rz):
    def q(axis, d):
        a = math.radians(d) / 2; s = sin(a)
        v = [0, 0, 0]; v[axis] = s
        return (v[0], v[1], v[2], cos(a))
    return qmul(q(2, rz), qmul(q(1, ry), q(0, rx)))

def S(dur, n, f):
    return [(dur * i / n, f(dur * i / n)) for i in range(n + 1)]

# ───────── كاتب GLB ─────────
def build(path, name, materials, parts, anims):
    """parts: list of (name, parent, pivot, [geoms]); anims: {anim: {(node,'rotation'|'translation'): [(t,val)]}}"""
    binary = bytearray(); views = []; accessors = []
    def add_view(data, target=None):
        while len(binary) % 4: binary.append(0)
        v = {"buffer": 0, "byteOffset": len(binary), "byteLength": len(data)}
        if target: v["target"] = target
        binary.extend(data); views.append(v); return len(views) - 1
    def add_acc(data, comp, typ, count, mn=None, mx=None, target=None):
        a = {"bufferView": add_view(data, target), "componentType": comp, "count": count, "type": typ}
        if mn is not None: a["min"] = mn; a["max"] = mx
        accessors.append(a); return len(accessors) - 1

    index = {p[0]: i for i, p in enumerate(parts)}
    nodes, meshes = [], []
    for pname, parent, pivot, geoms in parts:
        node = {"name": pname, "translation": list(pivot)}
        if geoms:
            prims = []
            for g in geoms:
                pos, nrm, idx = g["pos"], g["nrm"], g["idx"]
                n = len(pos) // 3; assert n < 65535
                ap = add_acc(struct.pack('<%df' % len(pos), *pos), 5126, "VEC3", n,
                             [min(pos[k::3]) for k in range(3)], [max(pos[k::3]) for k in range(3)], 34962)
                an = add_acc(struct.pack('<%df' % len(nrm), *nrm), 5126, "VEC3", n, target=34962)
                ai = add_acc(struct.pack('<%dH' % len(idx), *idx), 5123, "SCALAR", len(idx),
                             [min(idx)], [max(idx)], 34963)
                prims.append({"attributes": {"POSITION": ap, "NORMAL": an}, "indices": ai,
                              "material": g["mat"], "mode": 4})
            meshes.append({"name": pname, "primitives": prims})
            node["mesh"] = len(meshes) - 1
        nodes.append(node)
    for pname, parent, pivot, geoms in parts:
        if parent: nodes[index[parent]].setdefault("children", []).append(index[pname])

    animations = []
    for aname, tracks in anims.items():
        samplers, channels = [], []
        for (nd, path_), keys in tracks.items():
            times = [k[0] for k in keys]
            assert all(times[i] < times[i+1] for i in range(len(times) - 1))
            ti = add_acc(struct.pack('<%df' % len(times), *times), 5126, "SCALAR", len(times), [times[0]], [times[-1]])
            if path_ == "rotation":
                qs = [euler(*k[1]) for k in keys]
                for i in range(1, len(qs)):
                    if sum(qs[i-1][c] * qs[i][c] for c in range(4)) < 0: qs[i] = tuple(-c for c in qs[i])
                flat = [c for q in qs for c in q]
                oi = add_acc(struct.pack('<%df' % len(flat), *flat), 5126, "VEC4", len(qs))
            else:
                base = parts[index[nd]][2]
                flat = [base[c] + k[1][c] for k in keys for c in range(3)]
                oi = add_acc(struct.pack('<%df' % len(flat), *flat), 5126, "VEC3", len(keys))
            samplers.append({"input": ti, "output": oi, "interpolation": "LINEAR"})
            channels.append({"sampler": len(samplers) - 1, "target": {"node": index[nd], "path": path_}})
        animations.append({"name": aname, "samplers": samplers, "channels": channels})

    while len(binary) % 4: binary.append(0)
    root = [i for i, p in enumerate(parts) if p[1] is None]
    gltf = {"asset": {"version": "2.0", "generator": "ARCharacters rig generator"},
            "scene": 0, "scenes": [{"nodes": root}], "nodes": nodes, "meshes": meshes,
            "materials": materials, "accessors": accessors, "bufferViews": views,
            "buffers": [{"byteLength": len(binary)}], "animations": animations}
    js = json.dumps(gltf, separators=(',', ':')).encode()
    while len(js) % 4: js += b' '
    total = 12 + 8 + len(js) + 8 + len(binary)
    glb = struct.pack('<4sII', b'glTF', 2, total) + struct.pack('<I4s', len(js), b'JSON') + js \
        + struct.pack('<I4s', len(binary), b'BIN\x00') + bytes(binary)
    open(path, 'wb').write(glb)
    return gltf

def mat(name, rgb, metal=0.0, rough=0.6, emissive=None):
    m = {"name": name, "pbrMetallicRoughness": {"baseColorFactor": list(rgb) + [1.0],
         "metallicFactor": metal, "roughnessFactor": rough}}
    if emissive: m["emissiveFactor"] = list(emissive)
    return m

R = 'rotation'; T = 'translation'
env = lambda t, d: sin(pi * t / d)

# ═════════ Raptor (راپتور) ═════════
def raptor(out):
    M = [mat("skin", (0.25, 0.60, 0.30)), mat("belly", (0.85, 0.85, 0.55)),
         mat("dark", (0.10, 0.20, 0.12)), mat("eye", (1.0, 0.8, 0.1), emissive=(0.4, 0.3, 0.0)),
         mat("pupil", (0.02, 0.02, 0.02))]
    parts = [
      ("body", None, (0, 0.62, 0), [ellipsoid((0,0,0), (0.22,0.24,0.42), 0), ellipsoid((0,-0.12,0.05), (0.17,0.14,0.34), 1)]),
      ("neck", "body", (0, 0.12, 0.32), [ellipsoid((0,0.10,0.10), (0.08,0.14,0.10), 0)]),
      ("head", "neck", (0, 0.22, 0.14), [ellipsoid((0,0.02,0.10), (0.11,0.10,0.20), 0),
          ellipsoid((-0.09,0.07,0.07), (0.035,0.035,0.035), 3), ellipsoid((0.09,0.07,0.07), (0.035,0.035,0.035), 3),
          ellipsoid((-0.115,0.07,0.07), (0.015,0.02,0.02), 4), ellipsoid((0.115,0.07,0.07), (0.015,0.02,0.02), 4)]),
      ("jaw", "head", (0, -0.03, 0.0), [ellipsoid((0,-0.035,0.12), (0.08,0.03,0.15), 1)]),
      ("tail1", "body", (0, 0.02, -0.36), [ellipsoid((0,0,-0.20), (0.10,0.10,0.24), 0)]),
      ("tail2", "tail1", (0, 0, -0.42), [ellipsoid((0,0,-0.18), (0.06,0.06,0.22), 0)]),
      ("legL", "body", (0.15, -0.12, -0.05), [ellipsoid((0,-0.22,0), (0.07,0.24,0.09), 0)]),
      ("footL", "legL", (0, -0.44, 0), [ellipsoid((0,-0.02,0.07), (0.06,0.03,0.12), 2)]),
      ("legR", "body", (-0.15, -0.12, -0.05), [ellipsoid((0,-0.22,0), (0.07,0.24,0.09), 0)]),
      ("footR", "legR", (0, -0.44, 0), [ellipsoid((0,-0.02,0.07), (0.06,0.03,0.12), 2)]),
      ("armL", "body", (0.18, -0.02, 0.28), [ellipsoid((0,-0.07,0.05), (0.025,0.08,0.025), 0)]),
      ("armR", "body", (-0.18, -0.02, 0.28), [ellipsoid((0,-0.07,0.05), (0.025,0.08,0.025), 0)]),
    ]
    wi = 2 * pi / 3.0
    idle = {("neck",R): S(3,12,lambda t:(3*sin(wi*t),0,0)), ("head",R): S(3,12,lambda t:(0,15*sin(wi*t),0)),
            ("tail1",R): S(3,12,lambda t:(0,8*sin(wi*t+1),0)), ("tail2",R): S(3,12,lambda t:(0,12*sin(wi*t+1.5),0)),
            ("body",T): S(3,12,lambda t:(0,0.01*sin(2*wi*t),0))}
    w = 2 * pi / 0.8
    walk = {("legL",R): S(.8,8,lambda t:(30*sin(w*t),0,0)), ("legR",R): S(.8,8,lambda t:(-30*sin(w*t),0,0)),
            ("footL",R): S(.8,8,lambda t:(-12*sin(w*t),0,0)), ("footR",R): S(.8,8,lambda t:(12*sin(w*t),0,0)),
            ("armL",R): S(.8,8,lambda t:(-20*sin(w*t),0,0)), ("armR",R): S(.8,8,lambda t:(20*sin(w*t),0,0)),
            ("tail1",R): S(.8,8,lambda t:(0,10*sin(w*t),0)), ("tail2",R): S(.8,8,lambda t:(0,14*sin(w*t-.5),0)),
            ("body",T): S(.8,8,lambda t:(0,0.025*abs(sin(w*t)),0))}
    react = {("neck",R): S(.9,9,lambda t:(-30*env(t,.9),0,0)), ("head",R): S(.9,9,lambda t:(-20*env(t,.9),0,0)),
             ("jaw",R): S(.9,9,lambda t:(40*env(t,.9),0,0)),
             ("armL",R): S(.9,9,lambda t:(0,0,40*env(t,.9))), ("armR",R): S(.9,9,lambda t:(0,0,-40*env(t,.9))),
             ("tail1",R): S(.9,9,lambda t:(-15*env(t,.9),0,0)), ("body",T): S(.9,9,lambda t:(0,0.05*env(t,.9),0))}
    return build(out, "Raptor", M, parts, {"idle": idle, "walk": walk, "react": react})

# ═════════ Robo (روبو) ═════════
def robo(out):
    M = [mat("metal", (0.62, 0.67, 0.74), 0.6, 0.35), mat("dark", (0.15, 0.15, 0.20), 0.3, 0.5),
         mat("eye", (0.0, 0.0, 0.0), emissive=(0.0, 0.9, 1.0)), mat("tip", (0.9, 0.15, 0.15), emissive=(0.6, 0.0, 0.0))]
    parts = [
      ("body", None, (0, 0.75, 0), [box((0,0,0), (0.20,0.25,0.15), 0), box((0,0.02,0.155), (0.10,0.10,0.01), 1)]),
      ("head", "body", (0, 0.33, 0), [box((0,0.14,0), (0.15,0.13,0.13), 0),
          ellipsoid((-0.07,0.16,0.13), (0.035,0.035,0.02), 2), ellipsoid((0.07,0.16,0.13), (0.035,0.035,0.02), 2)]),
      ("antenna", "head", (0, 0.27, 0), [box((0,0.06,0), (0.01,0.06,0.01), 1), ellipsoid((0,0.13,0), (0.03,0.03,0.03), 3)]),
      ("armL", "body", (0.27, 0.18, 0), [box((0,-0.17,0), (0.05,0.17,0.05), 1)]),
      ("armR", "body", (-0.27, 0.18, 0), [box((0,-0.17,0), (0.05,0.17,0.05), 1)]),
      ("legL", "body", (0.10, -0.25, 0), [box((0,-0.22,0), (0.07,0.22,0.08), 1), box((0,-0.45,0.04), (0.08,0.03,0.12), 0)]),
      ("legR", "body", (-0.10, -0.25, 0), [box((0,-0.22,0), (0.07,0.22,0.08), 1), box((0,-0.45,0.04), (0.08,0.03,0.12), 0)]),
    ]
    wi = 2 * pi / 3.0
    idle = {("head",R): S(3,12,lambda t:(0,22*sin(wi*t),0)), ("antenna",R): S(3,12,lambda t:(0,0,12*sin(2*wi*t))),
            ("armL",R): S(3,12,lambda t:(4*sin(wi*t),0,0)), ("armR",R): S(3,12,lambda t:(-4*sin(wi*t),0,0)),
            ("body",T): S(3,12,lambda t:(0,0.008*sin(2*wi*t),0))}
    w = 2 * pi / 0.9
    walk = {("legL",R): S(.9,9,lambda t:(32*sin(w*t),0,0)), ("legR",R): S(.9,9,lambda t:(-32*sin(w*t),0,0)),
            ("armL",R): S(.9,9,lambda t:(-35*sin(w*t),0,0)), ("armR",R): S(.9,9,lambda t:(35*sin(w*t),0,0)),
            ("antenna",R): S(.9,9,lambda t:(0,0,15*sin(2*w*t),)), ("body",T): S(.9,9,lambda t:(0,0.025*abs(sin(w*t)),0))}
    react = {("armL",R): S(.9,9,lambda t:(0,0,140*env(t,.9))), ("armR",R): S(.9,9,lambda t:(0,0,-140*env(t,.9))),
             ("head",R): S(.9,9,lambda t:(0,360*t/.9 if t < .9 else 0,0)), ("antenna",R): S(.9,9,lambda t:(0,0,25*sin(6*pi*t/.9))),
             ("body",T): S(.9,9,lambda t:(0,0.04*env(t,.9),0))}
    # الدوران الكامل للرأس: مفاتيح كل 40° (أقل من 180°) لتجنب مسار الدوران الخاطئ
    return build(out, "Robo", M, parts, {"idle": idle, "walk": walk, "react": react})

# ═════════ Kitty (قطة) ═════════
def kitty(out):
    M = [mat("fur", (0.95, 0.60, 0.25), 0, 0.8), mat("white", (0.96, 0.95, 0.90), 0, 0.8),
         mat("eye", (0.1, 0.7, 0.3), emissive=(0.0, 0.25, 0.1)), mat("nose", (0.95, 0.5, 0.55))]
    legs = lambda: [ellipsoid((0,-0.11,0), (0.04,0.12,0.04), 0)]
    parts = [
      ("body", None, (0, 0.34, 0), [ellipsoid((0,0,0), (0.14,0.14,0.28), 0), ellipsoid((0,-0.06,0.05), (0.1,0.09,0.2), 1)]),
      ("head", "body", (0, 0.12, 0.26), [ellipsoid((0,0.05,0.06), (0.12,0.11,0.11), 0),
          ellipsoid((-0.05,0.07,0.16), (0.025,0.03,0.015), 2), ellipsoid((0.05,0.07,0.16), (0.025,0.03,0.015), 2),
          ellipsoid((0,0.03,0.17), (0.02,0.015,0.015), 3), ellipsoid((0,0.0,0.14), (0.05,0.04,0.04), 1)]),
      ("earL", "head", (0.07, 0.14, 0.05), [ellipsoid((0,0.04,0), (0.035,0.06,0.02), 0)]),
      ("earR", "head", (-0.07, 0.14, 0.05), [ellipsoid((0,0.04,0), (0.035,0.06,0.02), 0)]),
      ("tail", "body", (0, 0.03, -0.26), [ellipsoid((0,0.10,-0.05), (0.03,0.14,0.03), 0)]),
      ("legFL", "body", (0.09, -0.10, 0.18), legs()), ("legFR", "body", (-0.09, -0.10, 0.18), legs()),
      ("legBL", "body", (0.09, -0.10, -0.18), legs()), ("legBR", "body", (-0.09, -0.10, -0.18), legs()),
    ]
    wi = 2 * pi / 3.0
    idle = {("tail",R): S(3,12,lambda t:(0,0,22*sin(wi*t))), ("head",R): S(3,12,lambda t:(0,10*sin(wi*t),0)),
            ("earL",R): S(3,12,lambda t:(0,0,8*max(0,sin(2*wi*t)))), ("earR",R): S(3,12,lambda t:(0,0,-8*max(0,sin(2*wi*t+1)))),
            ("body",T): S(3,12,lambda t:(0,0.006*sin(2*wi*t),0))}
    w = 2 * pi / 0.7
    walk = {("legFL",R): S(.7,7,lambda t:(32*sin(w*t),0,0)), ("legBR",R): S(.7,7,lambda t:(32*sin(w*t),0,0)),
            ("legFR",R): S(.7,7,lambda t:(-32*sin(w*t),0,0)), ("legBL",R): S(.7,7,lambda t:(-32*sin(w*t),0,0)),
            ("tail",R): S(.7,7,lambda t:(0,0,18*sin(w*t))), ("head",R): S(.7,7,lambda t:(4*sin(2*w*t),0,0)),
            ("body",T): S(.7,7,lambda t:(0,0.02*abs(sin(w*t)),0))}
    react = {("tail",R): S(.9,9,lambda t:(-60*env(t,.9),0,0)), ("head",R): S(.9,9,lambda t:(-25*env(t,.9),0,0)),
             ("legFL",R): S(.9,9,lambda t:(-50*env(t,.9),0,0)), ("legFR",R): S(.9,9,lambda t:(-50*env(t,.9),0,0)),
             ("earL",R): S(.9,9,lambda t:(0,0,-15*env(t,.9))), ("earR",R): S(.9,9,lambda t:(0,0,15*env(t,.9))),
             ("body",T): S(.9,9,lambda t:(0,0.06*env(t,.9),0))}
    return build(out, "Kitty", M, parts, {"idle": idle, "walk": walk, "react": react})

# ═════════ Nova (نوفا) ═════════
def nova(out):
    M = [mat("body", (0.20, 0.45, 0.90)), mat("skin", (1.0, 0.80, 0.65), 0, 0.7),
         mat("eye", (0.05, 0.05, 0.08), 0, 0.3), mat("nose", (0.95, 0.35, 0.35)), mat("shoe", (0.15, 0.2, 0.45))]
    parts = [
      ("body", None, (0, 0.45, 0), [ellipsoid((0,0,0), (0.42,0.45,0.38), 0)]),
      ("head", "body", (0, 0.63, 0), [ellipsoid((0,0,0), (0.36,0.34,0.34), 1),
          ellipsoid((-0.13,0.05,0.30), (0.055,0.075,0.04), 2), ellipsoid((0.13,0.05,0.30), (0.055,0.075,0.04), 2),
          ellipsoid((0,-0.06,0.33), (0.04,0.04,0.04), 3)]),
      ("armL", "body", (0.40, 0.18, 0), [ellipsoid((0.02,-0.12,0), (0.09,0.2,0.09), 0)]),
      ("armR", "body", (-0.40, 0.18, 0), [ellipsoid((-0.02,-0.12,0), (0.09,0.2,0.09), 0)]),
      ("legL", "body", (0.16, -0.38, 0.04), [ellipsoid((0,-0.04,0.03), (0.09,0.07,0.13), 4)]),
      ("legR", "body", (-0.16, -0.38, 0.04), [ellipsoid((0,-0.04,0.03), (0.09,0.07,0.13), 4)]),
    ]
    wi = 2 * pi / 3.0
    idle = {("head",R): S(3,12,lambda t:(2*sin(2*wi*t),12*sin(wi*t),0)), ("armL",R): S(3,12,lambda t:(0,0,3*sin(wi*t))),
            ("armR",R): S(3,12,lambda t:(0,0,-3*sin(wi*t))), ("body",T): S(3,12,lambda t:(0,0.01*sin(2*wi*t),0))}
    w = 2 * pi / 0.8
    walk = {("armL",R): S(.8,8,lambda t:(-30*sin(w*t),0,0)), ("armR",R): S(.8,8,lambda t:(30*sin(w*t),0,0)),
            ("legL",R): S(.8,8,lambda t:(25*sin(w*t),0,0)), ("legR",R): S(.8,8,lambda t:(-25*sin(w*t),0,0)),
            ("head",R): S(.8,8,lambda t:(0,0,4*sin(w*t))), ("body",T): S(.8,8,lambda t:(0,0.03*abs(sin(w*t)),0))}
    react = {("armL",R): S(.9,9,lambda t:(0,0,150*env(t,.9)+20*sin(10*pi*t/.9)*env(t,.9))),
             ("armR",R): S(.9,9,lambda t:(0,0,-150*env(t,.9))), ("head",R): S(.9,9,lambda t:(-10*env(t,.9),0,0)),
             ("body",T): S(.9,9,lambda t:(0,0.05*env(t,.9),0))}
    return build(out, "Nova", M, parts, {"idle": idle, "walk": walk, "react": react})

# ───────── تحقق بنيوي بعد الكتابة ─────────
def validate(path):
    d = open(path, 'rb').read()
    magic, ver, ln = struct.unpack_from('<4sII', d, 0); assert magic == b'glTF' and ver == 2 and ln == len(d)
    jl, jt = struct.unpack_from('<I4s', d, 12); assert jt == b'JSON' and jl % 4 == 0
    j = json.loads(d[20:20 + jl]); bo = 20 + jl
    bl, bt = struct.unpack_from('<I4s', d, bo); assert bt == b'BIN\x00' and bl % 4 == 0 and bo + 8 + bl == len(d)
    bin_ = d[bo + 8:]
    assert j['buffers'][0]['byteLength'] == bl
    for v in j['bufferViews']: assert v['byteOffset'] % 4 == 0 and v['byteOffset'] + v['byteLength'] <= bl
    sizes = {5126: 4, 5123: 2}; ncomp = {'SCALAR': 1, 'VEC3': 3, 'VEC4': 4}
    for a in j['accessors']:
        v = j['bufferViews'][a['bufferView']]
        assert a['count'] * sizes[a['componentType']] * ncomp[a['type']] <= v['byteLength']
    def read(ai):
        a = j['accessors'][ai]; v = j['bufferViews'][a['bufferView']]
        fmt = '<%d%s' % (a['count'] * ncomp[a['type']], 'f' if a['componentType'] == 5126 else 'H')
        return struct.unpack_from(fmt, bin_, v['byteOffset'])
    # اتجاه الوجوه: يجب أن يتوافق مع المتجهات العمودية
    bad = tot = 0
    for m in j['meshes']:
        for p in m['primitives']:
            pos = read(p['attributes']['POSITION']); nrm = read(p['attributes']['NORMAL']); idx = read(p['indices'])
            assert max(idx) < len(pos) // 3
            for k in range(0, len(idx), 3):
                a, b, c = idx[k:k+3]
                A = pos[a*3:a*3+3]; B = pos[b*3:b*3+3]; C = pos[c*3:c*3+3]
                u = [B[i]-A[i] for i in range(3)]; w = [C[i]-A[i] for i in range(3)]
                cr = (u[1]*w[2]-u[2]*w[1], u[2]*w[0]-u[0]*w[2], u[0]*w[1]-u[1]*w[0])
                if abs(cr[0]) + abs(cr[1]) + abs(cr[2]) < 1e-9: continue
                nn = nrm[a*3:a*3+3]; tot += 1
                if cr[0]*nn[0] + cr[1]*nn[1] + cr[2]*nn[2] <= 0: bad += 1
    assert bad == 0, 'winding: %d/%d reversed' % (bad, tot)
    for an in j['animations']:
        for ch in an['channels']:
            s = an['samplers'][ch['sampler']]
            t = read(s['input']); o = read(s['output'])
            assert all(t[i] < t[i+1] for i in range(len(t)-1))
            if ch['target']['path'] == 'rotation':
                assert len(o) == 4 * len(t)
                for k in range(0, len(o), 4): assert abs(sum(c*c for c in o[k:k+4]) - 1) < 1e-4
            else: assert len(o) == 3 * len(t)
    return len(d), len(j['animations']), [a['name'] for a in j['animations']], tot

if __name__ == '__main__':
    out = sys.argv[1]
    for fn, nm in ((raptor, 'Raptor'), (robo, 'Robo'), (kitty, 'Kitty'), (nova, 'Nova')):
        fn('%s/%s.glb' % (out, nm))
        print(nm, validate('%s/%s.glb' % (out, nm)))
