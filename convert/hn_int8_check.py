"""Does int8 quantization of the denoiser hurt Hunyuan3D-2mini (turbo)? TEST ONLY (Tencent Hunyuan
3D 2.0 Community License, see export_hunyuan_mini.py).

Runs the app's sampling loop twice from the same noise: once with the float PyTorch denoiser and
once with the quantized QDQ ONNX parts (quantize_hunyuan_mini.py output, run by onnxruntime on the
CPU, which follows the same int8-weight / 16-bit-activation rounding as the NPU graphs). Image
encoder and decoder are the float PyTorch ones in both runs, so any difference is the denoiser's.
Reports the latent difference, the IoU of the occupancy grids and renders both meshes.

  python hn_int8_check.py --weights W --variant hunyuan3d-dit-v2-mini-turbo --vae V --onnx dir \
      --images a.png,b.png --isnet isnet.onnx --out out
"""
import argparse
import json
import os
import sys
import time

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import export_hunyuan_mini as eh  # noqa: E402
from hn_turbo_compare import render  # noqa: E402


class OrtParts:
    """The quantized parts, chained like export_hunyuan_mini.run_chain."""

    def __init__(self, pipe, folder):
        import onnxruntime as ort
        self.parts = [eh.DitPart(pipe, lo, hi) for lo, hi in eh.dit_ranges(pipe)]
        self.sess = [ort.InferenceSession(os.path.join(folder, f"hn_dit{i}.onnx"), providers=["CPUExecutionProvider"])
                     for i in range(len(self.parts))]

    def __call__(self, head):
        args, vec = [t.numpy() for t in head], None
        for p, s in zip(self.parts, self.sess):
            y = s.run(None, dict(zip(p.input_names(), args)))
            if p.hi == p.n - 1:
                return torch.from_numpy(y[0])
            if p.lo == 0:
                vec = y.pop()
            args = y + [vec]


def sample(pipe, cond, steps, chain, seed=0):
    sig = eh.sigmas_for(steps, pipe)
    lat = torch.from_numpy(np.random.default_rng(seed).standard_normal((1, pipe.n_latents, pipe.channels)).astype(np.float32))
    zeros = torch.zeros_like(cond)
    for i in eh.denoise_steps(sig):
        temb = torch.from_numpy(eh.time_sin([sig[i]]))
        g = [torch.from_numpy(eh.time_sin([eh.GUIDANCE]))] if pipe.guidance_embed else []
        v = chain([lat, temb, *g, cond])
        if not pipe.guidance_embed:
            vu = chain([lat, temb, zeros])
            v = vu + eh.GUIDANCE * (v - vu)
        lat = lat + float(sig[i + 1] - sig[i]) * v
    return lat


def occupancy(pipe, lat, res=128):
    with torch.no_grad():
        kv = eh.VaeKv(pipe)(lat)
    q = eh.VaeQuery(pipe)
    g = np.linspace(-eh.BOUNDS, eh.BOUNDS, res + 1, dtype=np.float32)
    pts = np.stack(np.meshgrid(g, g, g, indexing="ij"), -1).reshape(-1, 3)
    out = []
    for s in range(0, len(pts), eh.QUERY_CHUNK):
        e = torch.from_numpy(eh.point_embed(pts[None, s:s + eh.QUERY_CHUNK], pipe.vcfg["num_freqs"]))
        with torch.no_grad():
            out.append(q(kv, e)[0, :, 0].numpy())
    return np.concatenate(out) < 0   # negated logit: negative = inside


def mesh(pipe, lat, path):
    """Same surface extraction as the CPU reference (coarse grid, refined near the surface)."""
    from skimage import measure
    import trimesh
    with torch.no_grad():
        kv = eh.VaeKv(pipe)(lat)
    q = eh.VaeQuery(pipe)

    def query(p):
        res = []
        for s in range(0, len(p), eh.QUERY_CHUNK):
            e = torch.from_numpy(eh.point_embed(p[None, s:s + eh.QUERY_CHUNK], pipe.vcfg["num_freqs"]))
            with torch.no_grad():
                res.append(q(kv, e)[0, :, 0].numpy())
        return np.concatenate(res)

    vals, r = eh.extract(query)
    v, f, _, _ = measure.marching_cubes(-vals, 0.0)
    v = v / r * 2 * eh.BOUNDS - eh.BOUNDS
    trimesh.Trimesh(v, f).export(path)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", required=True)
    ap.add_argument("--variant", required=True)
    ap.add_argument("--vae", default="")
    ap.add_argument("--onnx", required=True)
    ap.add_argument("--images", required=True)
    ap.add_argument("--isnet")
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    pipe = eh.load_pipeline(a.weights, a.variant, a.vae or None)
    steps = pipe.default_steps
    float_chain = lambda head: eh.run_chain([eh.DitPart(pipe, lo, hi) for lo, hi in eh.dit_ranges(pipe)], head)  # noqa: E731
    int8_chain = OrtParts(pipe, a.onnx)
    report = {}
    for img in a.images.split(","):
        tag = os.path.splitext(os.path.basename(img))[0]
        cond, _ = eh.encode(pipe, img, a.isnet)
        res = {}
        lats = {}
        for name, chain in (("float", float_chain), ("int8", int8_chain)):
            t0 = time.time()
            with torch.no_grad():
                lats[name] = sample(pipe, cond, steps, chain)
            res[f"{name}_sampling_s"] = round(time.time() - t0, 1)
        d = (lats["int8"] - lats["float"]).abs()
        res["latent_max_abs_diff"] = round(float(d.max()), 4)
        res["latent_rel_rms"] = round(float(d.pow(2).mean().sqrt() / lats["float"].pow(2).mean().sqrt()), 4)
        occ = {k: occupancy(pipe, v) for k, v in lats.items()}
        inter, union = (occ["float"] & occ["int8"]).sum(), (occ["float"] | occ["int8"]).sum()
        res["occupancy_iou_128"] = round(float(inter / max(1, union)), 4)
        for name, lat in lats.items():
            d = os.path.join(a.out, tag, name)
            os.makedirs(d, exist_ok=True)
            np.save(os.path.join(d, "latents.npy"), lat.numpy())
            mesh(pipe, lat, os.path.join(d, "mesh.glb"))
            render(os.path.join(d, "mesh.glb")).save(os.path.join(a.out, f"int8check_{tag}_{name}.png"))
        report[tag] = res
        print(tag, json.dumps(res), flush=True)
    with open(os.path.join(a.out, "int8_check.json"), "w") as f:
        json.dump({"variant": a.variant, "latents": pipe.n_latents, "image_tokens": pipe.cond_tokens,
                   "steps": steps, "pictures": report}, f, indent=1)


if __name__ == "__main__":
    main()
