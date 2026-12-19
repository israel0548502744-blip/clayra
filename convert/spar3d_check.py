"""Checks for the SPAR3D pack (convert/export_spar3d.py), run in CI after the export.

  mesh: turns the official scene codes and the ONNX-chain scene codes into meshes the way the official
        code does (decoder density - threshold, vertex offsets, marching tetrahedra on the official grid),
        reports the occupancy IoU and the vertex/face counts, saves both meshes as .ply and a picture
        with both meshes and both point clouds side by side.
  run:  runs the whole pack on one picture like the app would (float32 ONNX on the CPU), makes the mesh.
  sim:  runs the compiled denoiser part(s) in the Hexagon simulator that comes with onnxruntime-qnn
        (x86) on the saved test inputs and compares eps with the CPU float32 graph. A hint of the fp16
        error on the NPU, not a phone measurement.

  python spar3d_check.py mesh --src SPAR3D_REPO --pack PACK --out OUT
  python spar3d_check.py run --src SPAR3D_REPO --pack PACK --image picture.png --out OUT
  python spar3d_check.py sim --pack PACK --npu NPU_DIR --suffix _sm8750 --soc-model 69 --htp-arch 79
"""

import argparse
import json
import math
import os
import sys
import time
import types

import numpy as np


def decoder_values(pack, conf, codes, pts):
    import onnxruntime as ort
    sess = ort.InferenceSession(os.path.join(pack, conf["decoder"]["file"]), providers=["CPUExecutionProvider"])
    chunk = conf["decoder"]["chunk"]
    dens, offs = [], []
    for s in range(0, len(pts), chunk):
        p = pts[s:s + chunk]
        n = len(p)
        if n < chunk:
            p = np.concatenate([p, np.zeros((chunk - n, 3), np.float32)])
        d, o, _ = sess.run(None, {"scene_codes": codes, "points": p.astype(np.float32)})
        dens.append(d[:n, 0])
        offs.append(o[:n])
    return np.concatenate(dens), np.concatenate(offs)


def make_mesh(src, pack, conf, codes):
    """SPAR3D.triplane_to_meshes with the exported decoder."""
    import torch
    sys.path.insert(0, os.path.abspath(src))
    # The repo's uv_unwrapper/ folder (C++ extension, not built here) would import as an empty
    # namespace package; the isosurface never uses it, so stand in a stub.
    m = types.ModuleType("uv_unwrapper")
    m.Unwrapper = object
    sys.modules["uv_unwrapper"] = m
    from spar3d.models.isosurface import MarchingTetrahedraHelper
    res = conf["isosurface"]["resolution"]
    helper = MarchingTetrahedraHelper(res, os.path.join(src, "load", "tets", f"{res}_tets.npz"))
    r = conf["radius"]
    grid = helper.grid_vertices.numpy()
    world = (grid * 2 * r - r).astype(np.float32)
    logit, off = decoder_values(pack, conf, codes, world)
    den = conf["density"]
    if den["exported_before_activation"]:
        shift = 1.0 if den["activation"].startswith("shifted") else 0.0
        density = np.exp(np.minimum(logit.astype(np.float64) - shift, 80.0))
    else:
        density = logit.astype(np.float64)
    sdf = density - den["threshold"]
    # The decoder graph exports tanh(offset head); the helper applies tanh itself.
    deform = np.arctanh(np.clip(off, -0.999999, 0.999999))
    with torch.no_grad():
        mesh = helper(torch.from_numpy(sdf).float().view(-1, 1), torch.from_numpy(deform).float().view(-1, 3))
    v = mesh.v_pos.numpy() * 2 * r - r
    f = mesh.t_pos_idx.numpy()
    return v, f, sdf > 0


def save_ply(path, v, f):
    with open(path, "w") as fh:
        fh.write(f"ply\nformat ascii 1.0\nelement vertex {len(v)}\nproperty float x\nproperty float y\nproperty float z\n"
                 f"element face {len(f)}\nproperty list uchar int vertex_indices\nend_header\n")
        for p in v:
            fh.write(f"{p[0]:.5f} {p[1]:.5f} {p[2]:.5f}\n")
        for t in f:
            fh.write(f"3 {t[0]} {t[1]} {t[2]}\n")


def render(ax, v, f, title, elev=20, azim=-60):
    from mpl_toolkits.mplot3d.art3d import Poly3DCollection
    if len(f) == 0:
        ax.set_title(title + " (empty)")
        return
    # Official output orientation: -90 deg about X then 90 deg about Y; here just look at it upright.
    tri = v[f]
    n = np.cross(tri[:, 1] - tri[:, 0], tri[:, 2] - tri[:, 0])
    n /= np.linalg.norm(n, axis=1, keepdims=True) + 1e-12
    light = np.array([0.4, -0.5, 0.8])
    shade = 0.25 + 0.75 * np.abs(n @ (light / np.linalg.norm(light)))
    col = np.stack([shade * 0.85, shade * 0.6, shade * 0.45, np.ones_like(shade)], 1)
    pc = Poly3DCollection(tri[:, :, [0, 1, 2]], facecolors=col, linewidths=0)
    ax.add_collection3d(pc)
    lim = np.abs(v).max()
    for s in (ax.set_xlim, ax.set_ylim, ax.set_zlim):
        s(-lim, lim)
    ax.view_init(elev=elev, azim=azim)
    ax.set_title(title, fontsize=9)
    ax.set_axis_off()


def mesh_check(args):
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    conf = json.load(open(os.path.join(args.pack, "spar3d_config.json")))
    out = {}
    meshes = {}
    for label in ("official", "onnx"):
        codes = np.load(os.path.join(args.pack, f"check_scene_{label}.npy")).astype(np.float32)
        t0 = time.time()
        v, f, occ = make_mesh(args.src, args.pack, conf, codes)
        meshes[label] = (v, f, occ)
        save_ply(os.path.join(args.out, f"spar3d_check_{label}.ply"), v, f)
        out[label] = {"vertices": int(len(v)), "faces": int(len(f)), "inside_fraction": float(occ.mean()),
                      "seconds": round(time.time() - t0, 1)}
        print(f"{label}: {len(v)} vertices, {len(f)} faces, inside {occ.mean():.4f}", flush=True)
    a, b = meshes["official"][2], meshes["onnx"][2]
    out["occupancy_iou"] = float((a & b).sum() / max((a | b).sum(), 1))
    out["occupancy_differs"] = int((a != b).sum())
    print(f"occupancy IoU official vs ONNX chain: {out['occupancy_iou']:.6f} ({out['occupancy_differs']} grid points differ)")
    pcs = {k: np.load(os.path.join(args.pack, f"check_pc_{k}.npy")) for k in ("official", "onnx")}
    out["pc_max_abs_diff"] = float(np.abs(pcs["official"] - pcs["onnx"]).max())

    fig = plt.figure(figsize=(16, 8))
    for i, (label, (v, f, _)) in enumerate(meshes.items()):
        for j, azim in enumerate((-60, 120)):
            ax = fig.add_subplot(2, 4, 1 + i * 4 + j, projection="3d")
            render(ax, v, f, f"{label} mesh, view {j + 1}", azim=azim)
        ax = fig.add_subplot(2, 4, 3 + i * 4, projection="3d")
        p = pcs[label]
        ax.scatter(p[:, 0], p[:, 1], p[:, 2], c=np.clip(p[:, 3:6], 0, 1), s=6)
        ax.set_title(f"{label} point cloud (512)", fontsize=9)
        ax.set_axis_off()
    img_npy = os.path.join(args.pack, "check_image.npy")
    if os.path.exists(img_npy) or args.image:
        ax = fig.add_subplot(2, 4, 4)
        from PIL import Image
        ax.imshow(np.load(img_npy)[0].transpose(1, 2, 0) if os.path.exists(img_npy) else Image.open(args.image))
        ax.set_axis_off()
        ax.set_title("input", fontsize=9)
    fig.text(0.5, 0.01, f"occupancy IoU {out['occupancy_iou']:.5f}; point cloud max diff {out['pc_max_abs_diff']:.2e}",
             ha="center")
    fig.savefig(os.path.join(args.out, "spar3d_check.png"), dpi=90)
    with open(os.path.join(args.out, "spar3d_check.json"), "w") as fh:
        json.dump(out, fh, indent=2)
    print(json.dumps(out, indent=2))


def sim_check(args):
    import onnxruntime as ort
    import onnxruntime_qnn
    conf = json.load(open(os.path.join(args.pack, "spar3d_config.json")))
    parts = conf["point_diffusion"]["denoiser_parts"]
    data = np.load(os.path.join(args.pack, "check_denoiser_inputs.npz"))
    ort.register_execution_provider_library(onnxruntime_qnn.get_ep_name(), onnxruntime_qnn.get_library_path())
    devices = [d for d in ort.get_ep_devices() if d.ep_name == onnxruntime_qnn.get_ep_name()]

    def session(path, npu):
        so = ort.SessionOptions()
        if npu:
            so.add_provider_for_devices(devices, {"backend_path": onnxruntime_qnn.get_qnn_htp_path(),
                                                  "enable_htp_fp16_precision": "1", "soc_model": args.soc_model,
                                                  "htp_arch": args.htp_arch})
            return ort.InferenceSession(path, sess_options=so)
        return ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])

    cpu = [session(os.path.join(args.pack, p["file"]), False) for p in parts]
    npu = []
    for p in parts:
        base = os.path.splitext(p["file"])[0]
        t0 = time.time()
        npu.append(session(os.path.join(args.npu, f"{base}{args.suffix}_ctx.onnx"), True))
        print(f"loaded {base}{args.suffix} in the simulator in {time.time() - t0:.0f}s", flush=True)

    def run(sessions, feeds):
        env = dict(feeds)
        for s, p in zip(sessions, parts):
            names = [o.name for o in s.get_outputs()]
            res = s.run(None, {k: env[k] for k in p["inputs"]})
            env.update({p["outputs"].get(n, n): r for n, r in zip(names, res)})
        return env["eps"]

    report = {}
    for k in sorted({k.split("_")[0] for k in data.files}):
        feeds = {"x_norm": data[f"{k}_x_norm"], "t_freq": data[f"{k}_t_freq"], "cond": data[f"{k}_cond"]}
        want = run(cpu, feeds)
        t0 = time.time()
        got = run(npu, feeds)
        d = float(np.abs(got - want).max() / max(np.abs(want).max(), 1e-12))
        cos = float((got * want).sum() / (np.linalg.norm(got) * np.linalg.norm(want) + 1e-12))
        report[k] = {"rel_max": d, "cosine": cos, "sim_seconds": round(time.time() - t0, 1)}
        print(f"denoiser {k}: simulator (fp16 HTP) vs CPU fp32: rel max {d:.3e}, cosine {cos:.6f}", flush=True)
    with open(os.path.join(args.npu, f"spar3d_sim_check{args.suffix}.json"), "w") as fh:
        json.dump(report, fh, indent=2)


def run_pack(args):
    """Runs the whole pack on one picture the way the app would (float32 ONNX on the CPU, the
    app-side sampler of export_spar3d.run_pdiff_numpy), then the official marching tetrahedra.
    Saves the point cloud, the mesh (.ply) and a picture."""
    import matplotlib
    matplotlib.use("Agg")
    import matplotlib.pyplot as plt
    import onnxruntime as ort
    sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
    import export_spar3d as ex
    import torch
    conf = json.load(open(os.path.join(args.pack, "spar3d_config.json")))
    size = conf["image"]["size"]
    mods = ex.import_spar3d(args.src)
    image = ex.load_image(args.image, size, mods).numpy()
    so = ort.SessionOptions()
    so.intra_op_num_threads = os.cpu_count()
    so.enable_cpu_mem_arena = False
    sess = {}

    def s(f, keep=False):
        """Opens a graph; only the denoiser parts stay open (the app also keeps one model part at a time)."""
        if f in sess:
            return sess[f]
        x = ort.InferenceSession(os.path.join(args.pack, f), so, providers=["CPUExecutionProvider"])
        if keep:
            sess[f] = x
        return x
    times = {}
    t0 = time.time()
    pd = conf["point_diffusion"]
    cond = s(pd["image_part"]).run(None, {"image": image})[0]
    const = {c["name"]: np.fromfile(os.path.join(args.pack, c["file"]), "<f4").reshape(c["shape"])
             for c in conf["encoder_constants"]}
    times["pdiff_image"] = time.time() - t0

    def denoise(x_norm, t_freq, c):
        env = {"x_norm": x_norm, "t_freq": t_freq, "cond": np.ascontiguousarray(c, np.float32)}
        for part in pd["denoiser_parts"]:
            ss = s(part["file"], keep=True)
            res = ss.run(None, {k: env[k] for k in part["inputs"]})
            env.update({part["outputs"][o.name]: r for o, r in zip(ss.get_outputs(), res)})
        return env["eps"]
    rng = np.random.default_rng(args.seed)
    noise = rng.standard_normal((1, 6, pd["num_points"])).astype(np.float32)
    t0 = time.time()
    pc = ex.run_pdiff_numpy(denoise, cond, const["uncond"], pd["schedule"], noise)
    times["sampler"] = time.time() - t0
    sess.clear()
    t0 = time.time()
    env = {"image": image, "pc": pc[None], "triplane": const["triplane"]}
    for part in conf["encoder_parts"]:
        ss = s(part["file"])
        ins = part["inputs"]
        sl = part.get("slices")
        if sl:
            n = env[sl["input"]].shape[1]
            step = n // sl["count"]
            outs = [ss.run(None, {k: (env[k][:, i:i + step] if k == sl["input"] else env[k]) for k in ins})
                    for i in range(0, n, step)]
            res = [np.concatenate(r, axis=1) for r in zip(*outs)]
        else:
            res = ss.run(None, {k: env[k] for k in ins})
        env.update({part["outputs"][o.name]: r for o, r in zip(ss.get_outputs(), res)})
    times["reconstruction"] = time.time() - t0
    t0 = time.time()
    v, f, occ = make_mesh(args.src, args.pack, conf, env["scene_codes"].astype(np.float32))
    times["mesh"] = time.time() - t0
    name = os.path.splitext(os.path.basename(args.image))[0]
    os.makedirs(args.out, exist_ok=True)
    save_ply(os.path.join(args.out, f"spar3d_{name}.ply"), v, f)
    np.save(os.path.join(args.out, f"spar3d_{name}_pc.npy"), pc)
    fig = plt.figure(figsize=(16, 4.5))
    ax = fig.add_subplot(1, 4, 1)
    ax.imshow(image[0].transpose(1, 2, 0))
    ax.set_axis_off()
    ax.set_title("input (as the model sees it)", fontsize=9)
    ax = fig.add_subplot(1, 4, 2, projection="3d")
    ax.scatter(pc[:, 0], pc[:, 1], pc[:, 2], c=np.clip(pc[:, 3:6], 0, 1), s=6)
    ax.set_title("point cloud (512)", fontsize=9)
    ax.set_axis_off()
    for j, azim in enumerate((-60, 120)):
        render(fig.add_subplot(1, 4, 3 + j, projection="3d"), v, f, f"mesh, view {j + 1}", azim=azim)
    fig.savefig(os.path.join(args.out, f"spar3d_{name}.png"), dpi=90)
    out = {"image": name, "vertices": int(len(v)), "faces": int(len(f)), "inside_fraction": float(occ.mean()),
           "seconds_cpu": {k: round(t, 1) for k, t in times.items()}}
    print(json.dumps(out, indent=2))
    with open(os.path.join(args.out, f"spar3d_{name}.json"), "w") as fh:
        json.dump(out, fh, indent=2)


def main():
    p = argparse.ArgumentParser()
    sub = p.add_subparsers(dest="cmd", required=True)
    m = sub.add_parser("mesh")
    m.add_argument("--src", required=True)
    m.add_argument("--pack", required=True)
    m.add_argument("--out", required=True)
    m.add_argument("--image")
    s = sub.add_parser("sim")
    s.add_argument("--pack", required=True)
    s.add_argument("--npu", required=True)
    s.add_argument("--suffix", default="_sm8750")
    s.add_argument("--soc-model", default="69")
    s.add_argument("--htp-arch", default="79")
    r = sub.add_parser("run")
    r.add_argument("--src", required=True)
    r.add_argument("--pack", required=True)
    r.add_argument("--image", required=True)
    r.add_argument("--out", required=True)
    r.add_argument("--seed", type=int, default=0)
    args = p.parse_args()
    os.makedirs(getattr(args, "out", None) or args.npu, exist_ok=True)
    {"mesh": mesh_check, "sim": sim_check, "run": run_pack}[args.cmd](args)


if __name__ == "__main__":
    main()
