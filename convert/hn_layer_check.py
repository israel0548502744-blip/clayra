"""Block-by-block comparison of this project's Hunyuan3D-2mini denoiser (hn_model.py) with
Tencent's original code (hy3dgen, cloned only for this test) on the real weights.

The whole-network check found the denoiser close but not equal (cosine 0.986). This finds the
first place where the two differ: the original's config, its time embedding, the input layers,
each two-stream and one-stream block and the last layer, fed the same inputs."""
import argparse
import os
import sys

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hn_model  # noqa: E402

VARIANT = "hunyuan3d-dit-v2-mini"


def report(name, a, b):
    a = a.detach().double().flatten()
    b = b.detach().double().flatten()
    d = (a - b).abs().max().item()
    s = b.abs().max().item()
    c = torch.nn.functional.cosine_similarity(a, b, 0).item() if a.norm() > 0 and b.norm() > 0 else 0.0
    flag = "" if d <= 1e-3 * max(s, 1.0) else "   <-- differs"
    print(f"{name}: max abs diff {d:.3e}, scale {s:.3e}, cosine {c:.6f}{flag}", flush=True)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--weights", required=True)
    p.add_argument("--repo", default="/mnt/w/Hunyuan3D-2")
    a = p.parse_args()
    sys.path.insert(0, a.repo)
    torch.manual_seed(0)
    # Load the one file directly: importing the package pulls in the whole pipeline.
    import importlib.util
    spec = importlib.util.spec_from_file_location(
        "hunyuan3ddit", os.path.join(a.repo, "hy3dgen/shapegen/models/denoisers/hunyuan3ddit.py"))
    H = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(H)

    folder = os.path.join(a.weights, VARIANT)
    cfg = hn_model.read_yaml(os.path.join(folder, "config.yaml"))
    print("original config, model:", cfg["model"], flush=True)
    print("original config, scheduler:", cfg.get("scheduler"), flush=True)

    # Only the denoiser: the image encoder is not needed here and does not fit next to two copies.
    den = hn_model.Denoiser(cfg["model"]["params"])
    den.load_state_dict(hn_model._load_prefixed(hn_model._weights(folder), "model."), strict=True)
    den.float().eval().requires_grad_(False)
    sd = den.state_dict()
    params = dict(cfg["model"]["params"])
    target = cfg["model"].get("target", "")
    print("original denoiser class:", target, flush=True)
    org = H.Hunyuan3DDiT(**params)
    missing, unexpected = org.load_state_dict(sd, strict=False)
    print("original vs ours weight names: missing", missing[:8], "unexpected", unexpected[:8], flush=True)
    org.float().eval()
    print("original time_factor", org.time_factor, "guidance_embed", org.guidance_embed, flush=True)

    rng = np.random.default_rng(7)
    lat = torch.from_numpy(rng.standard_normal((1, 512, 64)).astype(np.float32))
    cond = torch.from_numpy(rng.standard_normal((1, 1370, 1536)).astype(np.float32))
    t = torch.tensor([0.3])

    with torch.no_grad():
        te_o = H.timestep_embedding(t, 256, org.time_factor)
        te_u = hn_model.time_embedding(t)
        report("time embedding", te_u, te_o)

        x_o = org.latent_in(lat)
        vec_o = org.time_in(te_o)
        c_o = org.cond_in(cond)
        x_u, c_u, vec_u = den.embed(lat, te_u, cond)
        report("latent input layer", x_u, x_o)
        report("image-token input layer", c_u, c_o)
        report("time vector", vec_u, vec_o)

        # Each block fed the original's own input, so a difference shows where it starts.
        img, txt = x_o, c_o
        for i, blk in enumerate(org.double_blocks):
            ni, nt = blk(img=img, txt=txt, vec=vec_o, pe=None)
            ui, ut = den.double_blocks[i](img, txt, vec_o)
            report(f"two-stream block {i}, latents", ui, ni)
            report(f"two-stream block {i}, image tokens", ut, nt)
            img, txt = ni, nt
        x = torch.cat((txt, img), 1)
        for i, blk in enumerate(org.single_blocks):
            nx = blk(x, vec=vec_o, pe=None)
            report(f"one-stream block {i}", den.single_blocks[i](x, vec_o), nx)
            x = nx
        lat_o = x[:, txt.shape[1]:]
        report("last layer", den.final_layer(lat_o, vec_o), org.final_layer(lat_o, vec_o))
        report("whole denoiser", den(lat, t, cond), org(lat, t, {"main": cond}))


if __name__ == "__main__":
    main()
