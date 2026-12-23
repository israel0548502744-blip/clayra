"""Hunyuan3D-2mini Turbo for any phone: graphs that ONNX Runtime runs on the CPU and on the GPU.

LICENSE: the weights are under the Tencent Hunyuan 3D 2.0 Community License; the pack built from this
script is a modified copy and carries the license, the Notice and the change notice, see
export_hunyuan_mini.py.

The NPU packs hold graphs compiled for one Snapdragon chip each. This pack has the same parts with the
same names, inputs and outputs (so the app drives both the same way), written straight as ONNX graphs
from the weights, with the operators that both of ONNX Runtime's portable engines have fast code for:

  MatMulNBits            weights in 8 (or 4) bits, one scale per block of the input dimension
  MultiHeadAttention     attention without building the whole score matrix (it is 100+ MB here)
  SimplifiedLayerNormalization, LayerNormalization, FastGelu, Gelu

For every part:
  hn_X_cpu.onnx   float32 activations (CPU)
  hn_X_gpu.onnx   float16 activations (GPU through Vulkan); inputs and outputs are float32 too
  hn_X.bin        the weights of both: the packed weights once, the small rest in both precisions

  python turbo_portable.py --weights W --variant hunyuan3d-dit-v2-mini-turbo --vae hunyuan3d-vae-v2-mini-turbo --out pack
  python turbo_portable.py --random-tiny --out /tmp/t --check cpu,gpu      # no weights
"""
import argparse
import json
import os
import sys
import time

import numpy as np
import onnx
import torch
from onnx import TensorProto as TP
from onnx import helper as oh

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import export_hunyuan_mini as eh  # noqa: E402

MS = "com.microsoft"
FLAVORS = {"cpu": np.float32, "gpu": np.float16}
ALIGN = 4096      # weights are memory-mapped by page


class Blob:
    """The part's weight file. Identical bytes are stored once."""

    def __init__(self, path):
        self.path, self.f, self.at, self.seen = path, open(path, "wb"), 0, {}

    def add(self, arr):
        raw = np.ascontiguousarray(arr).tobytes()
        key = (hash(raw), len(raw))
        if key not in self.seen:
            step = ALIGN if len(raw) >= ALIGN else 64
            pad = -self.at % step
            self.f.write(b"\0" * pad)
            self.at += pad
            self.seen[key] = self.at
            self.f.write(raw)
            self.at += len(raw)
        return self.seen[key], len(raw)

    def close(self):
        self.f.close()


def quantize(w, bits, block):
    """[K, N] weights -> MatMulNBits' packed blocks [N, K/block, bytes] and scales [N * K/block].
    Symmetric around the middle code (128 or 8); the scale of a block is picked among a few candidates
    by the squared error it leaves."""
    k, n = w.shape
    pad = -k % block
    b = np.pad(w.T, ((0, 0), (0, pad))).reshape(n, -1, block).astype(np.float32)
    mid = 1 << (bits - 1)
    # The block's largest value (with its sign) lands on the code with the longer side (-mid).
    i = np.abs(b).argmax(-1)
    peak = np.take_along_axis(b, i[..., None], -1)[..., 0]
    base = np.where(peak == 0, 1.0, peak / -mid).astype(np.float32)
    best, best_err, best_q = None, None, None
    for shrink in ((1.0,) if bits == 8 else (1.0, 0.95, 0.9, 0.85, 0.8)):
        s = base * shrink
        q = np.clip(np.rint(b / s[..., None]), -mid, mid - 1)
        err = ((q * s[..., None] - b) ** 2).sum(-1)
        if best is None:
            best, best_err, best_q = s, err, q
        else:
            m = err < best_err
            best, best_err = np.where(m, s, best), np.where(m, err, best_err)
            best_q = np.where(m[..., None], q, best_q)
    codes = (best_q + mid).astype(np.uint8)
    if bits == 4:
        codes = codes[..., 0::2] | (codes[..., 1::2] << 4)
    return codes, best.reshape(-1).astype(np.float32)


class Graph:
    """Builds one part for one flavor. Tensors are referred to by name."""

    def __init__(self, blob, flavor, bits, block, packed, level=4):
        self.level = level        # MatMulNBits accuracy_level: 4 = the input is rounded to 8 bits too (faster), 1 = it is not
        self.blob, self.dtype, self.bits, self.block = blob, FLAVORS[flavor], bits, block
        self.elem = TP.FLOAT if self.dtype == np.float32 else TP.FLOAT16
        self.nodes, self.inits, self.ins, self.outs, self.count = [], [], [], [], 0
        self.packed = packed      # name -> (codes, scales), shared by the two flavors
        self.names = set()

    def new(self, hint="t"):
        self.count += 1
        return f"{hint}_{self.count}"

    def op(self, kind, inputs, domain="", outputs=1, **attrs):
        outs = [self.new(kind.lower()) for _ in range(outputs)]
        self.nodes.append(oh.make_node(kind, list(inputs), outs, name=f"n{len(self.nodes)}_{kind}", domain=domain, **attrs))
        return outs[0] if outputs == 1 else outs

    def const(self, name, arr, external=True):
        """A weight in this flavor's precision (integers as they are)."""
        if name in self.names:
            return name
        self.names.add(name)
        a = np.asarray(arr)
        if a.dtype.kind == "f":
            a = a.astype(self.dtype)
        if not external or a.nbytes < 1024:
            self.inits.append(onnx.numpy_helper.from_array(a, name))
            return name
        at, size = self.blob.add(a)
        t = TP(name=name, data_type=oh.np_dtype_to_tensor_dtype(a.dtype), dims=list(a.shape), data_location=TP.EXTERNAL)
        for k, v in (("location", os.path.basename(self.blob.path)), ("offset", at), ("length", size)):
            t.external_data.add(key=k, value=str(v))
        self.inits.append(t)
        return name

    def input(self, name, shape):
        self.ins.append(oh.make_tensor_value_info(name, TP.FLOAT, shape))
        return name if self.elem == TP.FLOAT else self.op("Cast", [name], to=TP.FLOAT16)

    def output(self, name, x, shape):
        self.nodes.append(oh.make_node("Identity" if self.elem == TP.FLOAT else "Cast", [x], [name], name=f"out_{name}",
                                       **({} if self.elem == TP.FLOAT else {"to": TP.FLOAT})))
        self.outs.append(oh.make_tensor_value_info(name, TP.FLOAT, shape))

    # ---- layers
    def linear(self, x, name, w, b=None):
        """w: [in, out]. Packed when the size suits the engines' packed kernels, else plain."""
        w = np.asarray(w, np.float32)
        k, n = w.shape
        if self.bits and k % 128 == 0 and n % 16 == 0:
            if name not in self.packed:
                self.packed[name] = quantize(w, self.bits, self.block)
            codes, scales = self.packed[name]
            ins = [x, self.const(name + ".q", codes), self.const(name + ".s", scales)]
            if b is not None:
                ins += ["", "", self.const(name + ".b", b)]
            return self.op("MatMulNBits", ins, MS, K=k, N=n, bits=self.bits, block_size=self.block, accuracy_level=self.level)
        y = self.op("MatMul", [x, self.const(name + ".w", w)])
        return y if b is None else self.op("Add", [y, self.const(name + ".b", b)])

    def norm(self, x, name, dim, w=None, b=None, eps=1e-6):
        ins = [x, self.const(name + ".w" if w is not None else f"ones{dim}", np.ones(dim, np.float32) if w is None else w)]
        if b is not None:
            ins.append(self.const(name + ".b", b))
        return self.op("LayerNormalization", ins, axis=-1, epsilon=eps)

    def rms(self, x, name, w, eps=1e-6):
        return self.op("SimplifiedLayerNormalization", [x, self.const(name, w)], axis=-1, epsilon=eps, stash_type=1)

    def ints(self, *v):
        return self.const("i_" + "_".join(str(i).replace("-", "m") for i in v), np.asarray(v, np.int64), external=False)

    def per_head(self, x, heads, dim, f):
        """x [1, L, heads*dim]: f on the last axis of [1, L, heads, dim]."""
        y = f(self.op("Reshape", [x, self.ints(0, 0, heads, dim)]))
        return self.op("Reshape", [y, self.ints(0, 0, heads * dim)])

    def split(self, x, sizes):
        return self.op("Split", [x, self.ints(*sizes)], outputs=len(sizes), axis=-1)

    def attention(self, q, k, v, heads):
        return self.op("MultiHeadAttention", [q, k, v], MS, num_heads=heads)

    def silu(self, x):
        return self.op("Mul", [x, self.op("Sigmoid", [x])])

    def modulate(self, x, shift, scale):
        """(1 + scale) * x + shift"""
        one = self.const("one", np.ones(1, np.float32), external=False)
        return self.op("Add", [self.op("Mul", [x, self.op("Add", [scale, one])]), shift])

    def gated(self, x, gate, y):
        return self.op("Add", [x, self.op("Mul", [y, gate])])

    def save(self, path):
        g = oh.make_graph(self.nodes, "part", self.ins, self.outs, self.inits)
        # IR 10 / opset 17: what ONNX Runtime 1.29 on the phone reads.
        m = oh.make_model(g, opset_imports=[oh.make_opsetid("", 17), oh.make_opsetid(MS, 1)], ir_version=10,
                          producer_name="clayra")
        with open(path, "wb") as f:
            f.write(m.SerializeToString())


# ---------------------------------------------------------------------------- the parts

def np_(t):
    return t.detach().float().numpy()


def lin(m):
    return np_(m.weight).T, (None if m.bias is None else np_(m.bias))


def dino_part(g, pipe, lo, hi, last):
    sd, cfg = pipe.dino.state_dict(), pipe.dino.config
    w, heads = cfg.hidden_size, cfg.num_attention_heads
    n, side, patch = pipe.cond_tokens, pipe.image_size // cfg.patch_size, cfg.patch_size
    if lo == 0:
        x = g.input("image", [1, 3, pipe.image_size, pipe.image_size])
        # The patch convolution (stride = kernel) as a matrix product over cut-out patches.
        x = g.op("Reshape", [x, g.ints(1, 3, side, patch, side * patch)])
        x = g.op("Reshape", [g.op("Transpose", [x], perm=[0, 2, 1, 3, 4]), g.ints(side, 3 * patch, side, patch)])
        x = g.op("Reshape", [g.op("Transpose", [x], perm=[0, 2, 1, 3]), g.ints(1, side * side, 3 * patch * patch)])
        k = np_(sd["embeddings.patch_embeddings.projection.weight"]).reshape(w, -1).T
        x = g.op("Add", [g.op("MatMul", [x, g.const("patch.w", k)]),
                         g.const("patch.b", np_(sd["embeddings.patch_embeddings.projection.bias"]))])
        pos = np_(sd["embeddings.position_embeddings"])
        if pos.shape[1] != n:
            raise SystemExit("position table does not match the image size")
        x = g.op("Concat", [g.const("cls", np_(sd["embeddings.cls_token"])), x], axis=1)
        x = g.op("Add", [x, g.const("pos", pos)])
    else:
        x = g.input("hidden_in", [1, n, w])
    eps = cfg.layer_norm_eps
    for i in range(lo, hi + 1):
        p = f"encoder.layer.{i}."
        t = lambda s: np_(sd[p + s])  # noqa: E731
        h = g.norm(x, p + "n1", w, t("norm1.weight"), t("norm1.bias"), eps)
        a = "attention.attention."
        qkv = g.linear(h, p + "qkv", np.concatenate([t(a + s + ".weight").T for s in ("query", "key", "value")], 1),
                       np.concatenate([t(a + s + ".bias") for s in ("query", "key", "value")]))
        q, k, v = g.split(qkv, [w, w, w])
        # The layer scale (one factor per channel) goes into the output weights.
        s1, s2 = t("layer_scale1.lambda1"), t("layer_scale2.lambda1")
        y = g.linear(g.attention(q, k, v, heads), p + "out", t("attention.output.dense.weight").T * s1,
                     t("attention.output.dense.bias") * s1)
        x = g.op("Add", [x, y])
        h = g.linear(g.norm(x, p + "n2", w, t("norm2.weight"), t("norm2.bias"), eps), p + "w12",
                     t("mlp.weights_in.weight").T, t("mlp.weights_in.bias"))
        half = t("mlp.weights_in.weight").shape[0] // 2
        a1, a2 = g.split(h, [half, half])
        y = g.linear(g.op("Mul", [g.silu(a1), a2]), p + "w3", t("mlp.weights_out.weight").T * s2, t("mlp.weights_out.bias") * s2)
        x = g.op("Add", [x, y])
    if last:
        x = g.norm(x, "final", w, np_(sd["layernorm.weight"]), np_(sd["layernorm.bias"]), eps)
    g.output("cond" if last else "hidden", x, [1, n, w])


def dit_part(g, pipe, lo, hi):
    den, c = pipe.den, pipe.den.config
    w, heads = c["hidden_size"], c["num_heads"]
    d, hidden = w // heads, int(w * c["mlp_ratio"])
    nl, nc, nd = pipe.n_latents, pipe.cond_tokens, len(den.double_blocks)

    def embed(x, name, m):
        return g.linear(g.silu(g.linear(x, name + ".in", *lin(m.in_layer))), name + ".out", *lin(m.out_layer))

    def modulation(name, m, n):
        return g.split(g.linear(act(), name, *lin(m)), [w] * n)

    state = {}

    def act():      # silu(vec) as [1, 1, W], once per part
        if "vec" not in state:
            state["vec"] = g.op("Unsqueeze", [g.silu(vec), g.ints(1)])
        return state["vec"]

    def norms(name, q, k, m):
        return (g.per_head(q, heads, d, lambda y: g.rms(y, name + ".qn", np_(m.query_norm.scale))),
                g.per_head(k, heads, d, lambda y: g.rms(y, name + ".kn", np_(m.key_norm.scale))))

    if lo == 0:
        lat, temb = g.input("latents", [1, nl, pipe.channels]), g.input("temb", [1, 256])
        vec = embed(temb, "time", den.time_in)
        if pipe.guidance_embed:
            vec = g.op("Add", [vec, embed(g.input("gemb", [1, 256]), "guid", den.guidance_in)])
        cond = g.input("cond", [1, nc, c["context_in_dim"]])
        img, txt = g.linear(lat, "latent_in", *lin(den.latent_in)), g.linear(cond, "cond_in", *lin(den.cond_in))
        x = None
    elif lo - 1 <= nd - 1:
        img, txt = g.input("img_in", [1, nl, w]), g.input("txt_in", [1, nc, w])
        vec, x = g.input("vec", [1, w]), None
    else:
        x, vec = g.input("x_in", [1, nl + nc, w]), g.input("vec", [1, w])

    for i in range(lo, hi + 1):
        if i < nd:
            b, p = den.double_blocks[i], f"d{i}"
            mods, q, k, v = {}, {}, {}, {}
            for s, y in (("img", img), ("txt", txt)):
                at = getattr(b, f"{s}_attn")
                mods[s] = modulation(f"{p}.{s}.mod", getattr(b, f"{s}_mod").lin, 6)
                h = g.modulate(g.norm(y, "", w), mods[s][0], mods[s][1])
                q[s], k[s], v[s] = g.split(g.linear(h, f"{p}.{s}.qkv", *lin(at.qkv)), [w, w, w])
                q[s], k[s] = norms(f"{p}.{s}", q[s], k[s], at.norm)
            y = g.attention(*(g.op("Concat", [t["txt"], t["img"]], axis=1) for t in (q, k, v)), heads)
            yt, yi = g.op("Split", [y, g.ints(nc, nl)], outputs=2, axis=1)
            out = {}
            for s, x0, y0 in (("img", img, yi), ("txt", txt, yt)):
                m, f = mods[s], getattr(b, f"{s}_mlp")
                r = g.gated(x0, m[2], g.linear(y0, f"{p}.{s}.proj", *lin(getattr(b, f"{s}_attn").proj)))
                h = g.linear(g.modulate(g.norm(r, "", w), m[3], m[4]), f"{p}.{s}.f1", *lin(f[0]))
                out[s] = g.gated(r, m[5], g.linear(g.op("FastGelu", [h], MS), f"{p}.{s}.f2", *lin(f[2])))
            img, txt = out["img"], out["txt"]
        else:
            if x is None:
                x = g.op("Concat", [txt, img], axis=1)
            b, p = den.single_blocks[i - nd], f"s{i - nd}"
            shift, scale, gate = modulation(p + ".mod", b.modulation.lin, 3)
            h = g.linear(g.modulate(g.norm(x, "", w), shift, scale), p + ".l1", *lin(b.linear1))
            q, k, v, m = g.split(h, [w, w, w, hidden])
            q, k = norms(p, q, k, b.norm)
            y = g.op("Concat", [g.attention(q, k, v, heads), g.op("FastGelu", [m], MS)], axis=-1)
            x = g.gated(x, gate, g.linear(y, p + ".l2", *lin(b.linear2)))

    if hi == den.n_blocks - 1:
        f = den.final_layer
        shift, scale = g.split(g.linear(act(), "final.mod", *lin(f.adaLN_modulation[1])), [w, w])
        x = g.op("Split", [x, g.ints(nc, nl)], outputs=2, axis=1)[1]
        g.output("velocity", g.linear(g.modulate(g.norm(x, "", w), shift, scale), "final.l", *lin(f.linear)), [1, nl, pipe.channels])
        return
    if x is None:
        g.output("img", img, [1, nl, w])
        g.output("txt", txt, [1, nc, w])
    else:
        g.output("x", x, [1, nl + nc, w])
    if lo == 0:
        g.output("vec", vec, [1, w])


def norm_of(g, x, name, m, dim):
    return g.norm(x, name, dim, np_(m.weight), np_(m.bias), m.eps)


def vae_kv(g, pipe):
    dec, c = pipe.dec, pipe.dec.config
    w, heads = c["width"], c["heads"]
    d = w // heads
    x = g.input("latents", [1, pipe.n_latents, pipe.channels])
    k0, b0 = lin(dec.post_kl)
    x = g.linear(x, "post", k0 / pipe.scale_factor, b0)
    # The checkpoint packs q, k, v per head (q0 k0 v0 q1 ...); the columns are put back together per kind.
    order = np.arange(3 * w).reshape(heads, 3, d).transpose(1, 0, 2).reshape(-1)
    for i, b in enumerate(dec.transformer.resblocks):
        p = f"b{i}"
        kq, bq = lin(b.attn.c_qkv)
        q, k, v = g.split(g.linear(norm_of(g, x, p + ".n1", b.ln_1, w), p + ".qkv", kq[:, order], None if bq is None else bq[order]), [w, w, w])
        an = b.attn.attention
        if isinstance(an.q_norm, torch.nn.LayerNorm):
            q = g.per_head(q, heads, d, lambda y: norm_of(g, y, p + ".qn", an.q_norm, d))
            k = g.per_head(k, heads, d, lambda y: norm_of(g, y, p + ".kn", an.k_norm, d))
        x = g.op("Add", [x, g.linear(g.attention(q, k, v, heads), p + ".proj", *lin(b.attn.c_proj))])
        h = g.linear(norm_of(g, x, p + ".n2", b.ln_2, w), p + ".f1", *lin(b.mlp.c_fc))
        x = g.op("Add", [x, g.linear(g.op("Gelu", [h], MS), p + ".f2", *lin(b.mlp.c_proj))])
    g.output("kv", x, [1, pipe.n_latents, w])


def vae_query(g, pipe, chunk):
    """Small (5 MB) and it decides where the surface is: kept in full precision, never packed."""
    g.bits = 0
    dec, c = pipe.dec.geo_decoder, pipe.dec.config
    full, w = c["width"], dec.query_proj.out_features
    b = dec.cross_attn_decoder
    heads, d = b.attn.heads, w // b.attn.heads
    kv = g.input("kv", [1, pipe.n_latents, full])
    pts = g.input("points", [1, chunk, 3 * (2 * c["num_freqs"] + 1)])
    lat = g.linear(kv, "lp", *lin(dec.latents_proj)) if dec.latents_proj is not None else kv
    x = g.linear(pts, "qp", *lin(dec.query_proj))
    q = g.linear(norm_of(g, x, "n1", b.ln_1, w), "cq", *lin(b.attn.c_q))
    kk, bk = lin(b.attn.c_kv)
    order = np.arange(2 * w).reshape(heads, 2, d).transpose(1, 0, 2).reshape(-1)
    k, v = g.split(g.linear(norm_of(g, lat, "n2", b.ln_2, w), "ckv", kk[:, order], None if bk is None else bk[order]), [w, w])
    an = b.attn.attention
    if isinstance(an.q_norm, torch.nn.LayerNorm):
        q = g.per_head(q, heads, d, lambda y: norm_of(g, y, "qn", an.q_norm, d))
        k = g.per_head(k, heads, d, lambda y: norm_of(g, y, "kn", an.k_norm, d))
    x = g.op("Add", [x, g.linear(g.attention(q, k, v, heads), "proj", *lin(b.attn.c_proj))])
    h = g.op("Gelu", [g.linear(norm_of(g, x, "n3", b.ln_3, w), "f1", *lin(b.mlp.c_fc))], MS)
    x = g.op("Add", [x, g.linear(h, "f2", *lin(b.mlp.c_proj))])
    if dec.ln_post is not None:
        x = norm_of(g, x, "np", dec.ln_post, w)
    # Positive outside, as in the NPU packs.
    wo, bo = lin(dec.output_proj)
    g.output("logits", g.linear(x, "op", -wo, -bo), [1, chunk, 1])


def part_list(pipe, chunk):
    dn = eh.dino_parts(pipe)
    dt = eh.dit_ranges(pipe)
    parts = {f"hn_dino{i}": (lambda g, r=r: dino_part(g, pipe, r[0], r[1], r == dn[-1])) for i, r in enumerate(dn)}
    parts |= {f"hn_dit{i}": (lambda g, r=r: dit_part(g, pipe, *r)) for i, r in enumerate(dt)}
    parts["hn_vae_kv"] = lambda g: vae_kv(g, pipe)
    parts["hn_vae_query"] = lambda g: vae_query(g, pipe, chunk)
    return parts


def write(pipe, out, bits, block, chunk, only=None):
    os.makedirs(out, exist_ok=True)
    for name, build in part_list(pipe, chunk).items():
        if only and name not in only:
            continue
        t0 = time.time()
        blob, packed = Blob(os.path.join(out, name + ".bin")), {}
        for flavor in FLAVORS:
            # The first encoder layers lose the most from rounded inputs, on the GPU far more than on the CPU (hn_dino0:
            # 0.135 of its output against 0.021). Without rounding there, the whole encoder's error on the GPU went
            # from 0.10 to 0.02 (0.03 on the CPU).
            exact = flavor == "gpu" and name in ("hn_dino0", "hn_dino1")
            g = Graph(blob, flavor, bits, block, packed, level=1 if exact else 4)
            build(g)
            g.save(os.path.join(out, f"{name}_{flavor}.onnx"))
        blob.close()
        print(f"{name}: {os.path.getsize(blob.path) / 2**20:.0f} MB, {len(g.nodes)} nodes, {time.time() - t0:.0f}s", flush=True)


# ---------------------------------------------------------------------------- running them

_gpu = {}


def session(folder, name, flavor, threads=0, profile=None):
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.log_severity_level = 3
    if threads:
        so.intra_op_num_threads = threads
    if profile:
        so.enable_profiling, so.profile_file_prefix = True, profile
    path = os.path.join(folder, f"{name}_{flavor}.onnx")
    if flavor == "cpu":
        return ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])
    # Every operator must run on the GPU: a silent fallback would copy back and forth on the phone.
    so.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    # The onnxruntime-webgpu wheel has it built in. (Once the plugin is registered its name is listed too.)
    if not _gpu and "WebGpuExecutionProvider" in ort.get_available_providers():
        return ort.InferenceSession(path, so, providers=["WebGpuExecutionProvider"])
    if not _gpu:
        lib = os.environ.get("TURBO_GPU_LIB")       # built by webgpu-ep-android.yml, as the app's own
        if not lib:
            import onnxruntime_ep_webgpu as wg
            lib = wg.get_library_path()
        ort.register_execution_provider_library("webgpu", lib)
        dev = [d for d in ort.get_ep_devices() if "webgpu" in d.ep_name.lower()]
        if not dev:
            raise SystemExit("no GPU device (a software Vulkan driver such as lavapipe is enough)")
        _gpu["dev"] = dev[0]
    so.add_provider_for_devices([_gpu["dev"]], {})
    return ort.InferenceSession(path, so)


class Portable:
    """The pack on one engine, driven the way the app does it. Times each stage."""

    def __init__(self, pipe, folder, flavor, threads=0, keep=True):
        self.pipe, self.folder, self.flavor, self.threads, self.keep = pipe, folder, flavor, threads, keep
        self.open, self.times = {}, {}

    def run(self, name, feeds):
        t0 = time.time()
        s = self.open.get(name) or session(self.folder, name, self.flavor, self.threads)
        t1 = time.time()
        y = s.run(None, feeds)
        for k, v in (("open", t1 - t0), ("run", time.time() - t1)):
            self.times.setdefault((name, k), []).append(v)
        if os.environ.get("TURBO_VERBOSE"):
            print(f"{self.flavor} {name}: open {t1 - t0:.1f}s, run {time.time() - t1:.1f}s", flush=True)
        if self.keep:
            self.open[name] = s
        return dict(zip([o.name for o in s.get_outputs()], y))

    def encode(self, image):
        x = {"image": image}
        for i in range(len(eh.dino_parts(self.pipe))):
            y = self.run(f"hn_dino{i}", x)
            x = {"hidden_in": y.get("hidden")}
        return y["cond"]

    def velocity(self, lat, sigma, cond, guidance=eh.GUIDANCE):
        feeds, vec = {"latents": lat, "temb": eh.time_sin([sigma]), "cond": cond}, None
        if self.pipe.guidance_embed:
            feeds["gemb"] = eh.time_sin([guidance])
        for i in range(len(eh.dit_ranges(self.pipe))):
            y = self.run(f"hn_dit{i}", feeds)
            vec = y.pop("vec", vec)
            feeds = {k + "_in": v for k, v in y.items()} | {"vec": vec}
        return y["velocity"]

    def sample(self, cond, steps, seed=0):
        sig = eh.sigmas_for(steps, self.pipe)
        lat = np.random.default_rng(seed).standard_normal((1, self.pipe.n_latents, self.pipe.channels)).astype(np.float32)
        for i in eh.denoise_steps(sig):
            lat = lat + np.float32(sig[i + 1] - sig[i]) * self.velocity(lat, sig[i], cond)
        return lat

    def kv(self, lat):
        return self.run("hn_vae_kv", {"latents": lat})["kv"]

    def query(self, kv, pts, chunk):
        out = []
        for s in range(0, len(pts), chunk):
            p = pts[s:s + chunk]
            m = len(p)
            if m < chunk:
                p = np.pad(p, ((0, chunk - m), (0, 0)))
            e = eh.point_embed(p[None], self.pipe.vcfg["num_freqs"])
            out.append(self.run("hn_vae_query", {"kv": kv, "points": e})["logits"][0, :m, 0])
        return np.concatenate(out)

    def summary(self):
        out = {}
        for (name, kind), v in self.times.items():
            stage = name.rstrip("0123456789").removeprefix("hn_")
            r = out.setdefault(stage, {"open": 0.0, "run": 0.0, "calls": 0})
            r[kind] = round(r[kind] + sum(v), 3)
            if kind == "run":
                r["calls"] += len(v)
        return out


def rel(a, b):
    return float(np.sqrt(((a - b) ** 2).mean()) / (np.sqrt((b ** 2).mean()) + 1e-9))


def check(pipe, folder, flavors, chunk):
    """Every engine against PyTorch on random inputs (the tiny random model)."""
    rng = np.random.default_rng(1)
    img = rng.standard_normal((1, 3, pipe.image_size, pipe.image_size)).astype(np.float32)
    lat = rng.standard_normal((1, pipe.n_latents, pipe.channels)).astype(np.float32)
    pts = rng.uniform(-eh.BOUNDS, eh.BOUNDS, (chunk + 7, 3)).astype(np.float32)
    with torch.no_grad():
        cond = pipe.dino(torch.from_numpy(img)).last_hidden_state
        g = torch.tensor([eh.GUIDANCE]) if pipe.guidance_embed else None
        v = pipe.den(torch.from_numpy(lat), torch.tensor([0.3]), cond, g).numpy()
        kv = eh.VaeKv(pipe)(torch.from_numpy(lat))
        q = -pipe.dec.query(kv, torch.from_numpy(eh.point_embed(pts[None], pipe.vcfg["num_freqs"])))[0, :, 0].numpy()
    ok = True
    for f in flavors:
        p = Portable(pipe, folder, f, keep=False)
        e = {"cond": rel(p.encode(img), cond.numpy()), "velocity": rel(p.velocity(lat, 0.3, cond.numpy()), v),
             "kv": rel(p.kv(lat), kv.numpy()), "logits": rel(p.query(kv.numpy(), pts, chunk), q)}
        print(f"{f} against PyTorch, relative RMS error:", {k: f"{x:.1e}" for k, x in e.items()}, flush=True)
        ok &= max(e.values()) < 0.05
    if not ok:
        raise SystemExit("a graph differs from PyTorch")


# The app's own check of a phone's GPU before Turbo runs on it (TurboProcessor.kt, GpuRuntime.check).
CHECK_TOKENS, CHECK_WIDTH, CHECK_LIMITS = 700, 64, (0.01, 0.02, 0.03)      # limits: attention, all of it, packed products


def self_check(out, bits=8, block=32):
    """turbo_check_cpu.onnx / turbo_check_gpu.onnx: one small graph with every kind of step the parts have,
    random weights inside the file. 700 tokens: attention over several tiles, where a GPU went wrong."""
    class Whole(Graph):
        def const(self, name, arr, external=True):
            return super().const(name, arr, external=False)

    rng, w, heads, packed = np.random.default_rng(7), 128, 4, {}

    def mat(k, n):
        return (rng.standard_normal((k, n)) / np.sqrt(k)).astype(np.float32)

    ws = {"in": mat(CHECK_WIDTH, w), "q": mat(w, w), "k": mat(w, w), "v": mat(w, w), "o": mat(w, w), "up": mat(w, 4 * w),
          "down": mat(2 * w, w), "out": mat(w, CHECK_WIDTH)}
    vec = {k: (rng.standard_normal(w) * 0.3).astype(np.float32) for k in ("b", "shift", "scale")}
    os.makedirs(out, exist_ok=True)
    for flavor in FLAVORS:
        g = Whole(None, flavor, 0, block, packed)
        x = g.linear(g.input("x", [1, CHECK_TOKENS, CHECK_WIDTH]), "in", ws["in"])
        for i in range(2):
            h = g.modulate(g.norm(x, f"n{i}", w), g.const("shift", vec["shift"]), g.const("scale", vec["scale"]))
            q, k = (g.per_head(g.linear(h, n, ws[n], vec["b"]), heads, w // heads,
                               lambda y, n=n: g.rms(y, "rms_" + n, np.full(w // heads, 1.6, np.float32))) for n in "qk")
            att = g.attention(q, k, g.linear(h, "v", ws["v"]), heads)
            if i == 0:
                g.output("attention", att, [1, CHECK_TOKENS, w])
            x = g.op("Add", [x, g.linear(att, "o", ws["o"])])
            a, b, c, d = g.split(g.linear(g.norm(x, f"m{i}", w, vec["b"] + 1, vec["shift"]), "up", ws["up"]), [w] * 4)
            y = g.op("Concat", [g.op("Mul", [g.silu(a), b]),
                                g.op("Add", [g.op("Gelu", [c], MS), g.op("FastGelu", [d], MS)])], axis=-1)
            x = g.op("Add", [x, g.linear(y, "down", ws["down"])])
        g.output("y", g.linear(x, "out", ws["out"]), [1, CHECK_TOKENS, CHECK_WIDTH])
        # The packed products round the activations too, each engine its own way: on their own, with their own limit.
        g.bits = bits
        h = g.linear(g.linear(g.op("Identity", [x]), "packed1", ws["q"], vec["b"]), "packed2", ws["k"])
        g.output("z", h, [1, CHECK_TOKENS, w])
        g.save(os.path.join(out, f"turbo_check_{flavor}.onnx"))


def run_self_check(folder):
    i = np.arange(CHECK_TOKENS * CHECK_WIDTH)
    x = np.sin(i * 0.7310585 + (i // CHECK_WIDTH) * 0.137).astype(np.float32).reshape(1, CHECK_TOKENS, CHECK_WIDTH)
    cpu, gpu = (session(folder, "turbo_check", f).run(None, {"x": x}) for f in ("cpu", "gpu"))
    e = [rel(a, b) for a, b in zip(gpu, cpu)]
    print("self check, GPU against CPU: " + ", ".join(f"{x:.1e} (limit {m})" for x, m in zip(e, CHECK_LIMITS)), flush=True)
    if not all(x < m for x, m in zip(e, CHECK_LIMITS)):
        raise SystemExit("the GPU gets the self check wrong")


def main():
    if "--self-check" in sys.argv:      # writes the app's two asset files, and with "gpu" after the folder runs them
        i = sys.argv.index("--self-check")
        self_check(sys.argv[i + 1])
        if sys.argv[i + 2:] == ["gpu"]:
            run_self_check(sys.argv[i + 1])
        return
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights")
    ap.add_argument("--variant", default="hunyuan3d-dit-v2-mini-turbo")
    ap.add_argument("--vae", default="hunyuan3d-vae-v2-mini-turbo")
    ap.add_argument("--random-tiny", action="store_true")
    ap.add_argument("--out", required=True)
    ap.add_argument("--bits", type=int, default=8, help="weights: 8, 4, or 0 = not packed")
    ap.add_argument("--block", type=int, default=128)
    ap.add_argument("--chunk", type=int, default=eh.QUERY_CHUNK)
    ap.add_argument("--parts", default="", help="only these (hn_dino0,...)")
    ap.add_argument("--check", default="", help="cpu,gpu: compare with PyTorch on random inputs")
    a = ap.parse_args()
    pipe = tiny() if a.random_tiny else eh.load_pipeline(a.weights, a.variant, a.vae or None)
    write(pipe, a.out, a.bits, a.block, a.chunk, set(filter(None, a.parts.split(","))))
    if not a.random_tiny:
        cfg = eh.write_config(pipe, a.out, a.variant)
        cfg["portable"] = {"flavors": list(FLAVORS), "weight_bits": a.bits, "block": a.block}
        cfg["vae"]["query_chunk"] = a.chunk
        with open(os.path.join(a.out, "hn_config.json"), "w") as f:
            json.dump(cfg, f, indent=1)
    if a.check:
        check(pipe, a.out, a.check.split(","), a.chunk)


def tiny():
    """export_hunyuan_mini's tiny random model, at sizes that take the packed path, with guidance embedded."""
    import hn_model
    from transformers import Dinov2Config, Dinov2Model
    torch.manual_seed(0)
    dcfg = dict(in_channels=64, context_in_dim=256, hidden_size=128, mlp_ratio=4.0, num_heads=4, depth=2,
                depth_single_blocks=3, qkv_bias=True, guidance_embed=True)
    vcfg = dict(num_latents=16, embed_dim=64, num_freqs=8, include_pi=False, heads=4, width=128, num_decoder_layers=2,
                qkv_bias=False, qk_norm=True, scale_factor=1.0188, geo_decoder_downsample_ratio=2,
                geo_decoder_mlp_expand_ratio=1, geo_decoder_ln_post=False)
    e = dict(hidden_size=256, num_hidden_layers=3, num_attention_heads=4, mlp_ratio=4, image_size=56, patch_size=14,
             use_swiglu_ffn=True, layerscale_value=1.0, qkv_bias=True, layer_norm_eps=1e-6)
    cfg = {"model": {"params": dcfg}, "vae": {"params": vcfg}, "scheduler": {"target": "Consistency", "params": {"pcm_timesteps": 100}}}
    den, dec, dino = hn_model.Denoiser(dcfg), hn_model.ShapeDecoder(vcfg), Dinov2Model(Dinov2Config(**e))
    for m in (den, dec, dino):
        with torch.no_grad():
            for n, p in m.named_parameters():
                if p.dim() == 1 and not n.endswith("bias"):
                    p.copy_(1 + 0.3 * torch.randn_like(p))
        m.float().eval().requires_grad_(False)
    eh.DINO_LAYERS_PER_PART, eh.DIT_SPLIT = 2, [1, 3]
    return eh.Pipe(den, dec, dino, cfg, vcfg, 56)


if __name__ == "__main__":
    main()
