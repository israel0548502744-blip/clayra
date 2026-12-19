"""Quantize one Hunyuan3D-2mini denoiser part to int8 weights / 16-bit activations (QDQ ONNX for
the QNN NPU). TEST ONLY (Tencent Hunyuan 3D 2.0 Community License, see export_hunyuan_mini.py).

Same recipe as quantize_triposg.py (and its calibration work-around): the activation ranges
come from the inputs this part really sees along short sampling runs on calibration pictures,
both guidance branches, every step.

  python quantize_hunyuan_mini.py --weights W --part 0 --images a.png,b.png --isnet isnet.onnx --out out

Writes out/hn_dit{part}.onnx (+ .data).
"""
import argparse
import os
import sys

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import export_hunyuan_mini as eh  # noqa: E402
from quantize_triposg import quantize  # noqa: E402


def calibration_inputs(pipe, part, images, isnet, steps):
    parts = [eh.DitPart(pipe, lo, hi) for lo, hi in eh.dit_ranges(pipe)]
    names = parts[part].input_names()
    sig = eh.sigmas_for(steps, pipe)
    feeds = []
    for k, image in enumerate(images):
        cond, _ = eh.encode(pipe, image, isnet)
        branches = [cond] if pipe.guidance_embed else [cond, torch.zeros_like(cond)]
        g = [torch.from_numpy(eh.time_sin([eh.GUIDANCE]))] if pipe.guidance_embed else []
        lat = torch.from_numpy(np.random.default_rng(k).standard_normal((1, pipe.n_latents, pipe.channels)).astype(np.float32))
        run = eh.denoise_steps(sig)
        for n, i in enumerate(run):
            temb = torch.from_numpy(eh.time_sin([sig[i]]))
            v = []
            for c in branches:
                head = [lat, temb, *g, c]
                args = eh.run_chain(parts, head, stop=part)
                feeds.append({n: t.numpy().copy() for n, t in zip(names, args)})
                v.append(eh.run_chain(parts, head))
            vel = v[0] if len(v) == 1 else v[1] + eh.GUIDANCE * (v[0] - v[1])
            lat = lat + float(sig[i + 1] - sig[i]) * vel
            print(f"  calibration image {k + 1}/{len(images)} step {n + 1}/{len(run)}", flush=True)
    return feeds


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", required=True)
    ap.add_argument("--variant", default="hunyuan3d-dit-v2-mini")
    ap.add_argument("--part", type=int, required=True)
    ap.add_argument("--images", required=True, help="comma-separated calibration pictures")
    ap.add_argument("--isnet")
    ap.add_argument("--steps", type=int, default=8, help="0 = the variant's default (turbo: 5)")
    ap.add_argument("--per-channel", type=int, default=1)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    tmp = os.path.join(a.out, "float")
    os.makedirs(tmp, exist_ok=True)
    torch.manual_seed(0)
    pipe = eh.load_pipeline(a.weights, a.variant)
    if a.steps <= 0:
        a.steps = pipe.default_steps
    pipe.dec = None  # not needed here
    feeds = calibration_inputs(pipe, a.part, a.images.split(","), a.isnet, a.steps)
    print(f"{len(feeds)} calibration samples", flush=True)
    pipe.dino = None
    lo, hi = eh.dit_ranges(pipe)[a.part]
    m = eh.DitPart(pipe, lo, hi)
    x = [torch.from_numpy(feeds[0][n]) for n in m.input_names()]
    fp = os.path.join(tmp, f"hn_dit{a.part}.onnx")
    eh.export(m, x, m.input_names(), m.output_names(), fp)
    del pipe, m
    out = os.path.join(a.out, f"hn_dit{a.part}.onnx")
    quantize(fp, feeds, out, bool(a.per_channel))
    for f in os.listdir(tmp):
        os.remove(os.path.join(tmp, f))
    os.rmdir(tmp)
    size = sum(os.path.getsize(os.path.join(a.out, f)) for f in os.listdir(a.out) if f.startswith(f"hn_dit{a.part}."))
    print(f"quantized part {a.part}: {size / 2**20:.0f} MB", flush=True)


if __name__ == "__main__":
    main()
