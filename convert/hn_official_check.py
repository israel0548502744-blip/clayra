"""Compares this project's Hunyuan3D-2mini code (hn_model.py, export_hunyuan_mini.py) with the
original implementation (Tencent's Hunyuan3D-2 repository, hy3dgen), on the real weights.

Run in two steps, so only one copy of the model is in memory at a time:
  python hn_official_check.py official --weights W --image RGBA.png --out D
      runs the original code: image encoder, denoiser and decoder on fixed inputs, and the full
      original pipeline on the picture (mesh in D/official.glb). Saves everything to D/official.npz.
  python hn_official_check.py ours --weights W --out D
      runs this project's code on the same inputs and prints how far each output is from the
      original's. Also runs this project's sampling loop on the original's image tokens.
Test only: nothing from the original repository goes into the app or a model pack.
"""
import argparse
import os
import sys
import time

import numpy as np
import torch

VARIANT = "hunyuan3d-dit-v2-mini"
STEPS = int(os.environ.get("HN_CHECK_STEPS", "30"))
OCTREE = int(os.environ.get("HN_CHECK_OCTREE", "256"))


def rel(a, b):
    a, b = np.asarray(a, np.float64).ravel(), np.asarray(b, np.float64).ravel()
    d = np.abs(a - b).max()
    cos = float(a @ b / (np.linalg.norm(a) * np.linalg.norm(b) + 1e-12))
    return f"max abs diff {d:.3e}, scale {np.abs(b).max():.3e}, cosine {cos:.6f}"


def fixed_inputs(n_latents=512, channels=64, cond_tokens=1370, cond_dim=1536):
    rng = np.random.default_rng(7)
    return {
        "latents": rng.standard_normal((1, n_latents, channels)).astype(np.float32),
        "t": np.array([0.3], np.float32),
        "pts": rng.uniform(-1.01, 1.01, (1, 4096, 3)).astype(np.float32),
    }


def official(a):
    sys.path.insert(0, a.repo)
    from hy3dgen.shapegen.pipelines import Hunyuan3DDiTFlowMatchingPipeline
    folder = os.path.join(a.weights, VARIANT)
    pipe = Hunyuan3DDiTFlowMatchingPipeline.from_single_file(
        os.path.join(folder, "model.fp16.safetensors"), os.path.join(folder, "config.yaml"),
        device="cpu", dtype=torch.float32, use_safetensors=True)
    print("loaded the original pipeline", flush=True)
    out = {}
    fx = fixed_inputs()
    with torch.no_grad():
        ci = pipe.prepare_image(a.image)
        image = ci.pop("image")
        out["official_image"] = image.numpy()
        cond = pipe.encode_cond(image=image, additional_cond_inputs=ci, do_classifier_free_guidance=True,
                                dual_guidance=False)
        main = cond["main"]
        print("cond", tuple(main.shape), flush=True)
        out["cond"] = main[:1].numpy()
        out["uncond"] = main[1:].numpy()
        # The exact tensor the image encoder sees, so ours can be fed the same.
        enc = pipe.conditioner.main_image_encoder
        x = image
        low, high = -1, 1
        x = (x - low) / (high - low)
        x = enc.transform(x)
        out["dino_in"] = x.numpy()
        out["dino_out"] = enc.model(x).last_hidden_state.numpy()
        print("dino tokens", out["dino_out"].shape, "use_cls_token", getattr(enc, "use_cls_token", None), flush=True)
        lat = torch.from_numpy(fx["latents"])
        t = torch.from_numpy(fx["t"])
        out["velocity"] = pipe.model(lat, t, {"main": main[:1]}).numpy()
        sf = float(pipe.vae.scale_factor)
        out["scale_factor"] = np.array(sf)
        kv = pipe.vae(lat / sf)
        out["kv"] = kv.numpy()
        out["occ"] = pipe.vae.geo_decoder(queries=torch.from_numpy(fx["pts"]), latents=kv).numpy()
    np.savez(os.path.join(a.out, "official.npz"), **out)
    print("saved the original outputs", flush=True)

    t0 = time.time()
    with torch.no_grad():
        mesh = pipe(image=a.image, num_inference_steps=STEPS, guidance_scale=5.0,
                    generator=torch.Generator("cpu").manual_seed(0), octree_resolution=OCTREE,
                    output_type="trimesh")[0]
    print(f"original pipeline: {len(mesh.vertices)} vertices, {len(mesh.faces)} faces, {time.time() - t0:.0f}s",
          flush=True)
    mesh.export(os.path.join(a.out, "official.glb"))


def ours(a):
    here = os.path.dirname(os.path.abspath(__file__))
    sys.path.insert(0, here)
    import export_hunyuan_mini as ex
    o = dict(np.load(os.path.join(a.out, "official.npz")))
    fx = fixed_inputs()
    pipe = ex.load_pipeline(a.weights, VARIANT)
    print("loaded this project's code", flush=True)
    lines = []

    def report(name, got, ref):
        s = f"{name}: {rel(got, ref)}"
        print(s, flush=True)
        lines.append(s)

    with torch.no_grad():
        x = torch.from_numpy(o["dino_in"])
        report("image encoder, same input", pipe.dino(x).last_hidden_state.numpy(), o["dino_out"])
        report("image encoder vs the original's full conditioner", pipe.dino(x).last_hidden_state.numpy(), o["cond"])
        report("unconditional branch is zeros", np.zeros_like(o["uncond"]), o["uncond"])
        lat = torch.from_numpy(fx["latents"])
        v = pipe.den(lat, torch.from_numpy(fx["t"]), torch.from_numpy(o["cond"])).numpy()
        report("denoiser (whole), same inputs", v, o["velocity"])
        parts = [ex.DitPart(pipe, lo, hi) for lo, hi in ex.dit_ranges(pipe)]
        v2 = ex.run_chain(parts, [lat, torch.from_numpy(ex.time_sin(fx["t"])), torch.from_numpy(o["cond"])]).numpy()
        report("denoiser (parts, app time embedding), same inputs", v2, o["velocity"])
        report("scale factor", np.array(pipe.scale_factor), o["scale_factor"])
        kv = ex.VaeKv(pipe)(lat)
        report("decoder kv", kv.numpy(), o["kv"])
        occ = ex.VaeQuery(pipe)(torch.from_numpy(o["kv"]), torch.from_numpy(ex.point_embed(fx["pts"], 8)))
        report("decoder query (app sign: negated)", -occ.numpy(), o["occ"])

    # This project's sampling loop and surface extraction on the original's image tokens.
    t0 = time.time()
    lat = ex.sample(pipe, torch.from_numpy(o["cond"]), STEPS, seed=0, log=False)
    print(f"our sampling loop: {time.time() - t0:.0f}s", flush=True)
    from skimage import measure
    import trimesh
    with torch.no_grad():
        kv = ex.VaeKv(pipe)(lat)
    q = ex.VaeQuery(pipe)

    def query(p):
        res = []
        for s in range(0, len(p), ex.QUERY_CHUNK):
            e = torch.from_numpy(ex.point_embed(p[None, s:s + ex.QUERY_CHUNK], 8))
            with torch.no_grad():
                res.append(q(kv, e)[0, :, 0].numpy())
        return np.concatenate(res)
    vals, r = ex.extract(query)
    s = f"our loop on the original's tokens: inside fraction {float((vals < 0).mean()):.4f} on a {r + 1}^3 grid"
    print(s, flush=True)
    lines.append(s)
    vtx, f, _, _ = measure.marching_cubes(-vals, 0.0)
    vtx = vtx / r * 2 * ex.BOUNDS - ex.BOUNDS
    trimesh.Trimesh(vtx, f).export(os.path.join(a.out, "ours_on_official_tokens.glb"))
    with open(os.path.join(a.out, "summary.txt"), "w") as fh:
        fh.write("\n".join(lines) + "\n")


def main():
    p = argparse.ArgumentParser()
    p.add_argument("mode", choices=["official", "ours"])
    p.add_argument("--weights", required=True)
    p.add_argument("--image")
    p.add_argument("--repo", default="/mnt/w/Hunyuan3D-2")
    p.add_argument("--out", required=True)
    a = p.parse_args()
    os.makedirs(a.out, exist_ok=True)
    (official if a.mode == "official" else ours)(a)


if __name__ == "__main__":
    main()
