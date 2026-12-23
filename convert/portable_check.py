"""Turbo's CPU / GPU pack against the original float model: same pictures, same noise.
TEST ONLY (Tencent Hunyuan 3D 2.0 Community License, see export_hunyuan_mini.py).

  python portable_check.py ref --weights W --images a.png,b.png --isnet isnet.onnx --out R
  python portable_check.py run --weights W --ref R --pack P --flavor cpu --name w8 --out O [--pictures 1] [--threads 4]

"ref" saves what the float PyTorch model gives for each picture. "run" drives the pack the way the app
does (image encoder parts opened one at a time, denoiser parts kept open) and reports, per picture:
seconds per stage, the occupancy IoU with the float model on a 128^3 grid, and the peak memory.
The NPU pack's int8 denoiser had an IoU of 0.944 / 0.941 / 0.964 on the same measure.
"""
import argparse
import glob
import json
import os
import sys
import time

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import export_hunyuan_mini as eh  # noqa: E402
import turbo_portable as tp  # noqa: E402

RES = 128
FIELD_CHUNKS = 72     # what the app evaluates for one model (S25 Ultra log, chunks of 16384)


def grid_points():
    g = np.linspace(-eh.BOUNDS, eh.BOUNDS, RES + 1, dtype=np.float32)
    return np.stack(np.meshgrid(g, g, g, indexing="ij"), -1).reshape(-1, 3)


def load(a):
    return eh.load_pipeline(a.weights, a.variant, a.vae or None)


def ref(a):
    import torch
    os.makedirs(a.out, exist_ok=True)
    pipe = load(a)
    parts = [eh.DitPart(pipe, lo, hi) for lo, hi in eh.dit_ranges(pipe)]
    for path in a.images.split(","):
        tag = os.path.splitext(os.path.basename(path))[0]
        img = eh.preprocess(path, pipe.image_size, a.isnet)
        img.save(os.path.join(a.out, f"input_{tag}.png"))
        x = ((np.asarray(img, np.float32) / 255 - eh.IMAGE_MEAN) / eh.IMAGE_STD).transpose(2, 0, 1)[None].astype(np.float32)
        t0 = time.time()
        with torch.no_grad():
            cond = pipe.dino(torch.from_numpy(x)).last_hidden_state
            t1 = time.time()
            lat = eh.sample(pipe, cond, pipe.default_steps, a.seed, parts=parts, log=False)
            t2 = time.time()
            kv = eh.VaeKv(pipe)(lat)
            q, pts, occ = eh.VaeQuery(pipe), grid_points(), []
            for s in range(0, len(pts), eh.QUERY_CHUNK):
                occ.append(q(kv, torch.from_numpy(eh.point_embed(pts[None, s:s + eh.QUERY_CHUNK], pipe.vcfg["num_freqs"])))[0, :, 0].numpy())
        np.savez(os.path.join(a.out, f"{tag}.npz"), image=x, cond=cond.numpy(), lat=lat.numpy(), inside=np.concatenate(occ) < 0)
        print(f"{tag}: float model, encoder {t1 - t0:.0f}s, denoiser {t2 - t1:.0f}s", flush=True)


def surface(pipe, p, kv, chunk, path):
    from skimage import measure
    import trimesh
    vals, r = eh.extract(lambda q: p.query(kv, q, chunk))
    v, f, _, _ = measure.marching_cubes(-vals, 0.0)
    trimesh.Trimesh(v / r * 2 * eh.BOUNDS - eh.BOUNDS, f).export(path)
    return len(f)


def memory(reset=False):
    """The highest resident memory (MB) since the last reset; a reset returns what is in use now."""
    if reset:
        with open("/proc/self/clear_refs", "w") as f:
            f.write("5")
    with open("/proc/self/status") as f:
        return next(int(x.split()[1]) for x in f if x.startswith("VmHWM")) >> 10


def run(a):
    os.makedirs(a.out, exist_ok=True)
    pipe = load(a)
    # Only the sizes are needed from here on: the float weights would count as memory of the pack.
    layers, pipe.dino, pipe.dec = len(pipe.dino.encoder.layer), None, None
    per = eh.DINO_LAYERS_PER_PART
    eh.dino_parts = lambda _: [(i, min(i + per, layers) - 1) for i in range(0, layers, per)]
    ranges = eh.dit_ranges(pipe)
    eh.dit_ranges, pipe.den = (lambda _: ranges), None
    import gc
    gc.collect()
    chunk = json.load(open(os.path.join(a.pack, "hn_config.json")))["vae"]["query_chunk"]
    rep = {}
    for f in sorted(glob.glob(os.path.join(a.ref, "*.npz")))[:a.pictures]:
        tag, z = os.path.splitext(os.path.basename(f))[0], np.load(f)
        base = memory(reset=True)
        enc, den, dec = (tp.Portable(pipe, a.pack, a.flavor, a.threads, keep=k) for k in (False, True, True))
        cond = enc.encode(z["image"])
        print("encoder done", round(sum(sum(v) for v in enc.times.values()), 1), flush=True)
        lat = den.sample(cond, pipe.default_steps, a.seed)
        den.open.clear()
        print("denoiser done", round(sum(sum(v) for v in den.times.values()), 1), flush=True)
        kv = dec.kv(lat)
        inside = dec.query(kv, grid_points(), chunk) < 0
        q = dec.times[("hn_vae_query", "run")]
        r = {"cond_rel_rms": round(tp.rel(cond, z["cond"]), 6), "latent_rel_rms": round(tp.rel(lat, z["lat"]), 6),
             "iou": round(float((inside & z["inside"]).sum() / max(1, (inside | z["inside"]).sum())), 4),
             "bad_values": int((~np.isfinite(lat)).sum() + (~np.isfinite(cond)).sum())}
        st = {}
        for p in (enc, den, dec):
            st |= p.summary()
        r["stages"] = st
        field = float(np.median(q)) * FIELD_CHUNKS
        r["seconds"] = {"encode": round(st["dino"]["open"] + st["dino"]["run"], 2), "denoise": round(st["dit"]["open"] + st["dit"]["run"], 2),
                        "field": round(st["vae_kv"]["open"] + st["vae_kv"]["run"] + field, 2)}
        r["seconds"]["total"] = round(sum(r["seconds"].values()), 2)
        r["pack_peak_mb"] = memory() - base      # what the pack added on top of this script, at its highest
        if a.mesh:
            path = os.path.join(a.out, f"{a.name}_{tag}.glb")
            r["triangles"] = surface(pipe, dec, kv, chunk, path)
            from hn_turbo_compare import render
            render(path).save(os.path.join(a.out, f"{a.name}_{tag}.png"))
        rep[tag] = r
        print(a.name, tag, json.dumps(r), flush=True)
    with open(os.path.join(a.out, f"{a.name}.json"), "w") as f:
        json.dump(rep, f, indent=1)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("what", choices=["ref", "run"])
    ap.add_argument("--weights", required=True)
    ap.add_argument("--variant", default="hunyuan3d-dit-v2-mini-turbo")
    ap.add_argument("--vae", default="hunyuan3d-vae-v2-mini-turbo")
    ap.add_argument("--images")
    ap.add_argument("--isnet")
    ap.add_argument("--ref")
    ap.add_argument("--pack")
    ap.add_argument("--flavor", default="cpu")
    ap.add_argument("--name", default="run")
    ap.add_argument("--pictures", type=int, default=9)
    ap.add_argument("--threads", type=int, default=0)
    ap.add_argument("--mesh", action="store_true")
    ap.add_argument("--seed", type=int, default=0)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    (ref if a.what == "ref" else run)(a)


if __name__ == "__main__":
    main()
