"""Hunyuan3D-2mini regular vs turbo on the CPU: the app's algorithm, same pictures, same seed.
TEST ONLY (Tencent Hunyuan 3D 2.0 Community License, see export_hunyuan_mini.py).

For every setting: the CPU reference of export_hunyuan_mini.py (image encoder, sampling loop,
decoder, coarse-to-fine surface), per-stage CPU times (timing.json) and a picture of the mesh
from two sides. At the end one sheet per picture puts all settings side by side.

A setting is name:variant:vae:latents:steps[:dino_size[:guidance[:grid_levels]]] (empty vae = the decoder inside the checkpoint,
latents 0 = the checkpoint's own number; dino_size overrides the image encoder's input size:
the turbo checkpoint asks for 1022 (5330 image tokens), the regular one for 518 (1370); guidance
0 = 5.0; grid_levels 0 = 2 (64 -> 256, the app's grid), 3 = 512), e.g.
  regular:hunyuan3d-dit-v2-mini::0:30
  turbo:hunyuan3d-dit-v2-mini-turbo:hunyuan3d-vae-v2-mini-turbo:0:5

  python hn_turbo_compare.py --weights W --images a.png,b.png --isnet isnet.onnx --out out --settings "..."
"""
import argparse
import functools
import gc
import json
import os
import sys

import numpy as np

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import export_hunyuan_mini as eh  # noqa: E402

SAMPLE, EXTRACT = eh.sample, eh.extract


def render(mesh_path, size=384, views=((35, 20), (125, 20))):
    """Software render (orthographic z-buffer of dense surface samples, Lambert shading)."""
    import trimesh
    from PIL import Image
    m = trimesh.load(mesh_path, force="mesh")
    if len(m.faces) == 0:
        return Image.new("RGB", (size * len(views), size), (40, 0, 0))
    pts, fi = trimesh.sample.sample_surface_even(m, 1_500_000) if len(m.faces) > 0 else (None, None)
    nrm = m.face_normals[fi]
    out = []
    for az, el in views:
        a, e = np.radians(az), np.radians(el)
        rot_y = np.array([[np.cos(a), 0, np.sin(a)], [0, 1, 0], [-np.sin(a), 0, np.cos(a)]])
        rot_x = np.array([[1, 0, 0], [0, np.cos(e), -np.sin(e)], [0, np.sin(e), np.cos(e)]])
        r = rot_x @ rot_y
        p = pts @ r.T
        n = nrm @ r.T
        xy = ((p[:, :2] / 1.05) * 0.5 + 0.5) * (size - 1)
        ix, iy = xy[:, 0].astype(int), (size - 1 - xy[:, 1]).astype(int)
        ok = (ix >= 0) & (ix < size) & (iy >= 0) & (iy < size)
        ix, iy, z, n = ix[ok], iy[ok], p[ok, 2], n[ok]
        order = np.argsort(z)  # far first, near overwrite (camera looks down -z)
        img = np.full((size, size, 3), 245, np.float32)
        light = np.array([0.4, 0.5, 0.75])
        light /= np.linalg.norm(light)
        shade = 0.25 + 0.75 * np.abs(n @ light)
        col = np.stack([shade * 205, shade * 120, shade * 80], 1)
        img[iy[order], ix[order]] = col[order]
        out.append(Image.fromarray(img.clip(0, 255).astype(np.uint8)))
    sheet = Image.new("RGB", (size * len(out), size), (255, 255, 255))
    for k, im in enumerate(out):
        sheet.paste(im, (k * size, 0))
    return sheet


def mesh_stats(path):
    import trimesh
    m = trimesh.load(path, force="mesh")
    parts = m.split(only_watertight=False)
    big = max(parts, key=lambda c: len(c.faces)) if len(parts) else m
    return {"vertices": int(len(m.vertices)), "faces": int(len(m.faces)), "watertight": bool(m.is_watertight),
            "components": int(len(parts)), "largest_component_faces_share": round(len(big.faces) / max(1, len(m.faces)), 3),
            "extent": [round(float(x), 3) for x in m.extents]}


def occ128(pipe, d):
    """Inside/outside on a 129^3 grid from the saved latents, to compare settings with each other."""
    import torch
    lat = torch.from_numpy(np.load(os.path.join(d, "reference_latents.npy")))
    with torch.no_grad():
        kv = eh.VaeKv(pipe)(lat)
    q = eh.VaeQuery(pipe)
    g = np.linspace(-eh.BOUNDS, eh.BOUNDS, 129, dtype=np.float32)
    pts = np.stack(np.meshgrid(g, g, g, indexing="ij"), -1).reshape(-1, 3)
    out = []
    for s in range(0, len(pts), eh.QUERY_CHUNK):
        e = torch.from_numpy(eh.point_embed(pts[None, s:s + eh.QUERY_CHUNK], pipe.vcfg["num_freqs"]))
        with torch.no_grad():
            out.append(q(kv, e)[0, :, 0].numpy())
    return np.concatenate(out) < 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights", required=True)
    ap.add_argument("--images", required=True)
    ap.add_argument("--isnet")
    ap.add_argument("--out", required=True)
    ap.add_argument("--settings", required=True, help="comma-separated name:variant:vae:latents:steps")
    ap.add_argument("--seed", type=int, default=0)
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    images = a.images.split(",")
    report = {}
    for s in a.settings.split(","):
        name, variant, vae, lat, steps, *rest = s.split(":")
        pipe = eh.load_pipeline(a.weights, variant, vae or None)
        if int(lat):
            pipe.n_latents = int(lat)
        if rest and int(rest[0]):
            pipe.image_size = int(rest[0])
            pipe.cond_tokens = (pipe.image_size // 14) ** 2 + 1
        guidance = float(rest[1]) if len(rest) > 1 and float(rest[1]) > 0 else eh.GUIDANCE
        levels = int(rest[2]) if len(rest) > 2 and int(rest[2]) > 0 else 2
        # reference() calls these module functions by name, so the setting goes in through them
        eh.sample = functools.partial(SAMPLE, guidance=guidance)
        eh.extract = functools.partial(EXTRACT, levels=levels)
        steps = int(steps) or pipe.default_steps
        print(f"=== {name}: {variant} vae={vae or 'checkpoint'} latents={pipe.n_latents} steps={steps} "
              f"image size {pipe.image_size} ({pipe.cond_tokens} tokens) guidance {guidance} grid {64 << levels} "
              f"guidance={'embedded' if pipe.guidance_embed else 'cfg'} consistency={pipe.consistency}", flush=True)
        print("decoder config:", {k: v for k, v in pipe.vcfg.items() if not isinstance(v, dict)}, flush=True)
        for img in images:
            tag = os.path.splitext(os.path.basename(img))[0]
            d = os.path.join(a.out, tag, name)
            os.makedirs(d, exist_ok=True)
            eh.reference(pipe, img, steps, d, a.isnet, a.seed)
            with open(os.path.join(d, "timing.json")) as f:
                t = json.load(f)
            st = mesh_stats(os.path.join(d, "reference.glb"))
            render(os.path.join(d, "reference.glb")).save(os.path.join(d, "render.png"))
            np.save(os.path.join(d, "occ128.npy"), occ128(pipe, d))
            report.setdefault(tag, {})[name] = {"timing": t, "mesh": st, "steps": steps, "latents": pipe.n_latents,
                                                "image_tokens": pipe.cond_tokens, "guidance": guidance,
                                                "grid": 64 << levels}
            print(name, tag, json.dumps(report[tag][name]), flush=True)
        del pipe
        gc.collect()
    with open(os.path.join(a.out, "compare.json"), "w") as f:
        json.dump(report, f, indent=1)
    # One sheet per picture: input on the left, then every setting (two views each).
    from PIL import Image, ImageDraw
    for tag, by in report.items():
        rows = []
        inp = Image.open(os.path.join(a.out, tag, next(iter(by)), "reference_input.png")).convert("RGB").resize((384, 384))
        for name in by:
            r = Image.open(os.path.join(a.out, tag, name, "render.png"))
            row = Image.new("RGB", (384 + r.width, 384 + 28), (255, 255, 255))
            row.paste(inp, (0, 28))
            row.paste(r, (384, 28))
            t = by[name]["timing"]
            dit = t.get("dit_call", {})
            q = t.get("query_chunk", {})
            ImageDraw.Draw(row).text((6, 6), f"{name}: {by[name]['steps']} steps, {by[name]['latents']} latents, {by[name]['image_tokens']} img tokens, "
                                     f"denoiser calls {dit.get('calls')} = {dit.get('total_s')} s CPU, "
                                     f"decoder {q.get('total_s')} s CPU, faces {by[name]['mesh']['faces']}", fill=(0, 0, 0))
            rows.append(row)
        sheet = Image.new("RGB", (max(r.width for r in rows), sum(r.height for r in rows)), (255, 255, 255))
        y = 0
        for r in rows:
            sheet.paste(r, (0, y))
            y += r.height
        sheet.save(os.path.join(a.out, f"sheet_{tag}.png"))
    print(json.dumps(report, indent=1), flush=True)


if __name__ == "__main__":
    main()
