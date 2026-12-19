"""Export SPAR3D (Stable Point-Aware 3D, Stability AI) to ONNX graphs for the Android app
(ONNX Runtime + QNN NPU).

SPAR3D is the successor of SF3D and keeps SF3D's whole reconstruction model (same module files in
the official code). It adds two things:

  1. a point-cloud diffusion model (Point-E style) that first draws a rough 512-point coloured point
     cloud of the object from the image (64 DDIM steps, classifier-free guidance 3), and
  2. a point tokenizer whose 512 tokens are appended to the image tokens that the SF3D transformer
     reads ("cross tokens"), which is what gives SPAR3D its better back side.

Graphs (all fixed shapes, batch 1):

  spar3d_pdiff_image.onnx  image [1,3,S,S] -> cond [1,Nc,W]
                           the point diffusion's DINOv2 (default camera baked in) followed by the
                           denoiser's cond_embed (LayerNorm + Linear), so the app feeds it as is.
  spar3d_uncond.bin        float32 [1,Nc,W]: cond_embed(zeros), the unconditional branch of the guidance.
  spar3d_denoiser{k}.onnx  the Point-E transformer, split in parts of whole residual blocks:
                           part 0:  x_norm [1,6,512], t_freq [1,W], cond [1,Nc,W] -> h [1,1+Nc+512,W]
                           middle:  h -> h
                           last:    h -> eps [1,6,512]
                           (one part when the whole denoiser is small enough).
                           x_norm = x / std(x) (torch.std, unbiased, over all 3072 values) and t_freq =
                           [cos(t*f), sin(t*f)], f_i = exp(-ln(10000) * i / (W/2)), are computed by the
                           app in float32 (fp16 sin/cos of t up to 1023 would be wrong on the NPU).
  spar3d_points.onnx       point cloud [1,512,6] (xyz normalised, rgb 0..1) -> pc_tokens [1,512,C]
  spar3d_image.onnx        image [1,3,S,S], pc_tokens -> cross_tokens [1,Ni+512,C], latent [1,Nl,D]
  spar3d_triplane0.bin     the image-independent triplane tokens entering block 0 (as in SF3D).
  spar3d_block{i}_latent.onnx    latent, triplane, cross_tokens -> latent
  spar3d_block{i}_triplane.onnx  triplane slice, latent -> triplane slice
  spar3d_post.onnx         triplane -> scene_codes [3,C',H,W]
  spar3d_decoder.onnx / spar3d_head.onnx   identical to SF3D's (density logit, vertex offset, colour).
  spar3d_config.json       the schedule (timesteps, alphas), channel scales, clip limits, guidance and
                           the part order: everything the app needs besides the graphs.
  spar3d_tets_<res>.bin    the marching-tetrahedra grid (optional, as for SF3D).

The sampler loop itself (DDIM, eta 0) runs in the app in float32; see SAMPLER_NOTE and
run_pdiff_numpy(), which is the reference the app should mirror.

Dropped from the official pipeline, as for SF3D: UV unwrap, texture baking, the CLIP material
estimator, the illumination estimator, remeshing and the normal-map head.

Usage:
  python export_spar3d.py --src SPAR3D_REPO --weights WEIGHTS_DIR --out out --verify [--image mug.png]
  python export_spar3d.py --src SPAR3D_REPO --random-weights --tiny --out /tmp/t --verify
"""

import argparse
import copy
import json
import math
import os
import sys
import time
import types

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import export_sf3d as sf  # noqa: E402  (shared parts: slicing, encoder halves, decoder, tets, ONNX helpers)

ENGINE_ID = "spar3d"
PACK_VERSION = 1
NUM_POINTS = 512
POINT_DIM = 6
FOREGROUND_RATIO = 1.3  # official run.py default (its help text says 0.85, the code uses 1.3)
# Largest denoiser part, in parameters. TripoSG's 205M parts compile in CI and load on the phone.
DENOISER_PART_PARAMS = 210e6

# Only for --random-weights: the real config.yaml comes with the gated weights. Class names follow
# the official code; sizes marked "guess" are not public.
OFFLINE_CONFIG = copy.deepcopy(sf.OFFLINE_CONFIG)
for k in [k for k in OFFLINE_CONFIG if k.endswith("_cls")]:
    OFFLINE_CONFIG[k] = OFFLINE_CONFIG[k].replace("sf3d.", "spar3d.")
OFFLINE_CONFIG.pop("default_fovy_deg", None)
OFFLINE_CONFIG.update({
    "radius": 0.87,  # guess
    "default_fovy_rad": 0.591627,
    "default_distance": 2.2,
    "point_embedder_cls": "spar3d.models.tokenizers.point.TransformerPointTokenizer",
    "point_embedder": {"num_attention_heads": 16, "attention_head_dim": 64, "in_channels": 6,
                       "out_channels": 1024, "num_layers": 16},  # guess
    "pdiff_camera_embedder_cls": "spar3d.models.camera.LinearCameraEmbedder",
    "pdiff_camera_embedder": {"in_channels": 25, "out_channels": 768,
                              "conditions": ["c2w_cond", "intrinsic_normed_cond"]},
    "pdiff_image_tokenizer_cls": "spar3d.models.tokenizers.image.DINOV2SingleImageTokenizer",
    "pdiff_image_tokenizer": {"pretrained_model_name_or_path": "facebook/dinov2-large",
                              "width": 512, "height": 512, "modulation_cond_dim": 768},
    "pdiff_backbone_cls": "spar3d.models.transformers.point_diffusion.PointEDenoiser",
    "pdiff_backbone": {"num_attention_heads": 16, "in_channels": 6, "out_channels": 6,
                       "num_layers": 24, "width": 1024, "cond_dim": 1024},  # guess
    "scale_factor_xyz": 1.0, "scale_factor_rgb": 1.0, "bias_xyz": 0.0, "bias_rgb": 0.0,  # guess
    "train_time_steps": 1024, "inference_time_steps": 64, "mean_type": "epsilon",
    "var_type": "fixed_small", "diffu_sched": "cosine", "diffu_sched_exp": 12.0, "guidance_scale": 3.0,
})


# Defaults of spar3d.system.SPAR3D.Config (official code, commit fdc311b).
SYSTEM_DEFAULTS = {
    "isosurface_threshold": 10.0, "radius": 1.0, "background_color": [0.5, 0.5, 0.5],
    "default_fovy_rad": 0.591627, "default_distance": 2.2,
    "scale_factor_xyz": 1.0, "scale_factor_rgb": 1.0, "bias_xyz": 0.0, "bias_rgb": 0.0,
    "train_time_steps": 1024, "inference_time_steps": 64, "mean_type": "epsilon", "var_type": "fixed_small",
    "diffu_sched": "cosine", "diffu_sched_exp": 12.0, "guidance_scale": 3.0,
}


def tiny_config():
    c, dino = sf.tiny_config()
    c = copy.deepcopy(c)
    for k in [k for k in c if k.endswith("_cls")]:
        c[k] = c[k].replace("sf3d.", "spar3d.")
    for k in [k for k in OFFLINE_CONFIG if k not in c]:
        c[k] = copy.deepcopy(OFFLINE_CONFIG[k])
    c.pop("default_fovy_deg", None)
    c["point_embedder"] = {"num_attention_heads": 4, "attention_head_dim": 16, "in_channels": 6,
                           "out_channels": 64, "num_layers": 2, "norm_num_groups": 8}
    c["pdiff_camera_embedder"]["out_channels"] = 32
    c["pdiff_image_tokenizer"]["modulation_cond_dim"] = 32
    c["pdiff_backbone"] = {"num_attention_heads": 4, "in_channels": 6, "out_channels": 6,
                           "num_layers": 4, "width": 64, "cond_dim": 64}
    c["scale_factor_xyz"], c["scale_factor_rgb"] = 2.0, 2.0  # exercise the scaling code
    c["bias_rgb"] = -1.0
    return c, dino


# --------------------------------------------------------------------------------------------
# Loading

def import_spar3d(src):
    sys.path.insert(0, os.path.abspath(src))
    for name in ("rembg", "texture_baker", "uv_unwrapper", "open_clip", "gpytoolbox",
                 "pynanoinstantmeshes", "transparent_background", "trimesh"):
        if name not in sys.modules:
            try:
                __import__(name)
            except ImportError:
                m = types.ModuleType(name)
                if name == "transparent_background":
                    m.Remover = object
                sys.modules[name] = m
    import spar3d.models.network as network
    import spar3d.models.tokenizers.image as image_tok
    import spar3d.models.transformers.backbone as backbone
    import spar3d.models.transformers.point_diffusion as pdiff
    import spar3d.models.diffusion.gaussian_diffusion as gd
    import spar3d.models.diffusion.sampler as sampler
    import spar3d.models.utils as utils
    import spar3d.utils as s_utils
    # export_sf3d's camera_embedding() calls create_intrinsic_from_fov_deg; SPAR3D's config is in rad.
    return types.SimpleNamespace(network=network, image_tok=image_tok, backbone=backbone, pdiff=pdiff,
                                 gd=gd, sampler=sampler, utils=utils, sf3d_utils=s_utils)


class Parts(nn.Module):
    NAMES = ("camera_embedder", "image_tokenizer", "point_embedder", "tokenizer", "backbone",
             "post_processor", "decoder", "pdiff_camera_embedder", "pdiff_image_tokenizer", "pdiff_backbone")

    def __init__(self, cfg, mods):
        super().__init__()
        for n in self.NAMES:
            setattr(self, n, mods.utils.find_class(cfg[n + "_cls"])(cfg[n]))


def load(args):
    from omegaconf import OmegaConf
    from transformers import Dinov2Config

    mods = import_spar3d(args.src)
    if args.random_weights:
        cfg_dict, dino = tiny_config() if args.tiny else (OFFLINE_CONFIG, sf.DINOV2_LARGE)
        cfg = OmegaConf.create(cfg_dict)
        dino_cfg = lambda name: Dinov2Config(**dino)  # noqa: E731
    else:
        cfg = OmegaConf.load(os.path.join(args.weights, "config.yaml"))
        OmegaConf.resolve(cfg)
        dino_cfg = lambda name: Dinov2Config.from_pretrained(name)  # noqa: E731
    # Fill the keys the official SPAR3D.Config has defaults for, in case config.yaml leaves them out.
    for k, v in SYSTEM_DEFAULTS.items():
        if k not in cfg or cfg.get(k) is None:
            cfg[k] = v
    print("config:\n" + OmegaConf.to_yaml(cfg), flush=True)
    mods.image_tok.Dinov2Model.from_pretrained = classmethod(lambda cls, name, **_: cls(dino_cfg(name)))
    torch.manual_seed(0)
    parts = Parts(cfg, mods).eval()
    if not args.random_weights:
        from safetensors.torch import load_model
        missing, unexpected = load_model(parts, os.path.join(args.weights, "model.safetensors"), strict=False)
        print(f"weights loaded; not used here: {sorted({k.split('.')[0] for k in unexpected})}", flush=True)
        if missing:
            raise RuntimeError(f"weights missing for {len(missing)} tensors, e.g. {missing[:5]}")
    else:
        with torch.no_grad():
            for p in parts.parameters():
                if p.abs().max() == 0:
                    p.normal_(0, 0.02)
    print(f"model parts: {sum(p.numel() for p in parts.parameters()) / 1e6:.1f}M parameters; "
          + ", ".join(f"{k} {sum(p.numel() for p in getattr(parts, k).parameters()) / 1e6:.1f}M"
                      for k in Parts.NAMES), flush=True)
    return parts, cfg, mods


def camera_batch(cfg, mods):
    size = int(cfg.cond_image_size)
    c2w = mods.sf3d_utils.default_cond_c2w(float(cfg.get("default_distance", 2.2)))
    intr, intr_n = mods.sf3d_utils.create_intrinsic_from_fov_rad(float(cfg.get("default_fovy_rad", 0.591627)),
                                                                 size, size)
    return {"c2w_cond": c2w.view(1, 1, 4, 4), "intrinsic_cond": intr.view(1, 1, 3, 3),
            "intrinsic_normed_cond": intr_n.view(1, 1, 3, 3)}


# --------------------------------------------------------------------------------------------
# Point diffusion: graphs and the app-side sampler

class PdiffImagePart(nn.Module):
    def __init__(self, parts, cam):
        super().__init__()
        self.tok = parts.pdiff_image_tokenizer
        self.cond_embed = parts.pdiff_backbone.cond_embed
        self.register_buffer("cam", cam)

    def forward(self, image):
        t = self.tok(image[:, None], modulation_cond=self.cam)  # B 1 C Nt
        return self.cond_embed(t[:, 0].permute(0, 2, 1))


class DenoiserPart(nn.Module):
    """Residual blocks [b0, b1) of PointDiffusionTransformer._forward_with_cond, with the time and
    condition tokens first, exactly as the official forward (time token, cond tokens, points)."""

    def __init__(self, den, b0, b1, first, last, n_extra):
        super().__init__()
        self.den, self.b0, self.b1, self.first, self.last, self.n_extra = den, b0, b1, first, last, n_extra

    def forward(self, *args):
        d = self.den
        if self.first:
            x_norm, t_freq, cond = args
            t_embed = d.time_embed(t_freq)  # 1 W
            h = d.input_proj(x_norm.permute(0, 2, 1))
            h = torch.cat([t_embed[:, None], cond, h], dim=1)
            h = d.ln_pre(h)
        else:
            (h,) = args
        for blk in d.backbone.resblocks[self.b0:self.b1]:
            h = blk(h)
        if self.last:
            h = d.ln_post(h)[:, self.n_extra:]
            return d.output_proj(h).permute(0, 2, 1)
        return h


def denoiser_specs(den, n_cond, budget):
    """Split the residual blocks into consecutive parts of at most `budget` parameters."""
    blocks = list(den.backbone.resblocks)
    per = sum(p.numel() for p in blocks[0].parameters())
    per_part = max(1, int(budget // per))
    n_parts = math.ceil(len(blocks) / per_part)
    per_part = math.ceil(len(blocks) / n_parts)  # even split
    specs = []
    for k in range(n_parts):
        b0, b1 = k * per_part, min(len(blocks), (k + 1) * per_part)
        first, last = k == 0, k == n_parts - 1
        mod = DenoiserPart(den, b0, b1, first, last, 1 + n_cond).eval()
        name = "spar3d_denoiser.onnx" if n_parts == 1 else f"spar3d_denoiser{k}.onnx"
        ins = ["x_norm", "t_freq", "cond"] if first else ["h"]
        outs = ["eps"] if last else ["h"]
        specs.append((name, mod, ins, outs, None))
    print(f"denoiser: {len(blocks)} blocks of {per / 1e6:.1f}M -> {n_parts} part(s) of <= {per_part} blocks", flush=True)
    return specs


def timestep_freq(t, width):
    """timestep_embedding(t, width) of the official code, in float64 then float32 (the app does this)."""
    half = width // 2
    freqs = np.exp(-math.log(10000) * np.arange(half, dtype=np.float64) / half)
    args = float(t) * freqs
    emb = np.concatenate([np.cos(args), np.sin(args)])
    if width % 2:
        emb = np.concatenate([emb, [0.0]])
    return emb.astype(np.float32)[None]


def schedule(cfg, mods):
    """The spaced DDIM schedule the official sampler uses, as plain arrays."""
    betas = mods.gd.get_named_beta_schedule(cfg.diffu_sched, int(cfg.train_time_steps),
                                            float(cfg.get("diffu_sched_exp", 12.0)))
    scales = np.array([float(cfg.scale_factor_xyz)] * 3 + [float(cfg.scale_factor_rgb)] * 3)
    biases = np.array([float(cfg.bias_xyz)] * 3 + [float(cfg.bias_rgb)] * 3)
    diff = mods.gd.SpacedDiffusion(
        use_timesteps=mods.gd.space_timesteps(int(cfg.train_time_steps), "ddim" + str(int(cfg.inference_time_steps))),
        betas=betas, model_mean_type=cfg.mean_type, model_var_type=cfg.var_type,
        channel_scales=scales, channel_biases=biases)
    return diff, {
        "steps": int(diff.num_timesteps),
        "timestep_map": [int(t) for t in diff.timestep_map],
        "alphas_cumprod": [float(a) for a in diff.alphas_cumprod],
        "alphas_cumprod_prev": [float(a) for a in diff.alphas_cumprod_prev],
        "channel_scales": scales.tolist(), "channel_biases": biases.tolist(),
        "clip": {"all_channels": float(scales[0]) * 0.67, "rgb_channels": float(scales[3]) * 0.5},
        "guidance_scale": float(cfg.get("guidance_scale", 3.0)),
    }


SAMPLER_NOTE = (
    "x = N(0,1) noise [1,6,512] (scaled space). For i = steps-1 down to 0: t = timestep_map[i]; "
    "t_freq = [cos(t*f_j), sin(t*f_j)], f_j = exp(-ln(10000)*j/(W/2)), j < W/2, in float32; "
    "x_norm = x / std(x) (unbiased std over all 3072 values); eps_c = denoiser(x_norm, t_freq, cond), "
    "eps_u = denoiser(x_norm, t_freq, uncond); eps = eps_u + g*(eps_c - eps_u); a = alphas_cumprod[i], "
    "ap = alphas_cumprod_prev[i]; x0 = sqrt(1/a)*x - sqrt(1/a - 1)*eps; clamp x0 (all channels) to "
    "+-clip.all_channels, then channels 3..5 to +-clip.rgb_channels; eps = (sqrt(1/a)*x - x0) / sqrt(1/a - 1); "
    "x = x0*sqrt(ap) + sqrt(1-ap)*eps. After the last step: points = ((x0 - bias) / scale) per channel, "
    "transposed to [512,6]; then xyz -= bbox centre, xyz /= largest bbox side (rgb untouched). "
    "That point cloud goes into spar3d_points.onnx.")


def run_pdiff_numpy(denoise, cond, uncond, sch, noise):
    """The app's sampler, in numpy float32/float64 as the app would do it. `denoise(x_norm, t_freq,
    cond) -> eps` runs the denoiser graph(s). Returns the normalised point cloud [512,6]."""
    x = noise.astype(np.float64)
    g = sch["guidance_scale"]
    width = cond.shape[-1]
    lim_all, lim_rgb = sch["clip"]["all_channels"], sch["clip"]["rgb_channels"]
    x0 = None
    for i in reversed(range(sch["steps"])):
        t_freq = timestep_freq(sch["timestep_map"][i], width)
        x_norm = (x / np.std(x.reshape(-1), ddof=1)).astype(np.float32)
        ec = np.asarray(denoise(x_norm, t_freq, cond), np.float64)
        if g not in (0, 1):
            eu = np.asarray(denoise(x_norm, t_freq, uncond), np.float64)
            eps = eu + g * (ec - eu)
        else:
            eps = ec
        a, ap = sch["alphas_cumprod"][i], sch["alphas_cumprod_prev"][i]
        x0 = math.sqrt(1 / a) * x - math.sqrt(1 / a - 1) * eps
        x0 = np.clip(x0, -lim_all, lim_all)
        x0[:, 3:] = np.clip(x0[:, 3:], -lim_rgb, lim_rgb)
        eps = (math.sqrt(1 / a) * x - x0) / math.sqrt(1 / a - 1)
        x = x0 * math.sqrt(ap) + math.sqrt(1 - ap) * eps
    scales = np.array(sch["channel_scales"])[None, :, None]
    biases = np.array(sch["channel_biases"])[None, :, None]
    pc = ((x0 - biases) / scales)[0].T  # 512 6
    xyz = pc[:, :3]
    centre = (xyz.max(0) + xyz.min(0)) / 2
    side = (xyz.max(0) - xyz.min(0)).max()
    return np.concatenate([(xyz - centre) / side, pc[:, 3:]], 1).astype(np.float32)


def official_pdiff(parts, cfg, mods, image, noise):
    """SPAR3D.forward_pdiff_cond + PointCloudSampler + normalize_pc_bbox, as in the official code."""
    diff, _ = schedule(cfg, mods)
    sampler = mods.sampler.PointCloudSampler(
        model=parts.pdiff_backbone, diffusion=diff, num_points=NUM_POINTS, point_dim=POINT_DIM,
        guidance_scale=float(cfg.get("guidance_scale", 3.0)), clip_denoised=True)
    with torch.no_grad():
        batch = camera_batch(cfg, mods)
        cam = parts.pdiff_camera_embedder(**batch)
        tokens = parts.pdiff_image_tokenizer(image[:, None], modulation_cond=cam)  # B 1 C Nt
        tokens = tokens[:, 0].permute(0, 2, 1)
        for x in sampler.sample_batch_progressive(1, tokens, noise=noise, device="cpu"):
            samples = x["xstart"]
        pc = samples.permute(0, 2, 1).float()
        return mods.sf3d_utils.normalize_pc_bbox(pc)[0]


# --------------------------------------------------------------------------------------------
# Main reconstruction: points, image and the SF3D blocks

class PointsPart(nn.Module):
    def __init__(self, parts):
        super().__init__()
        self.emb = parts.point_embedder

    def forward(self, pc):
        return self.emb(pc)


class ImagePart(nn.Module):
    def __init__(self, parts, cam):
        super().__init__()
        self.tok = parts.image_tokenizer
        self.bb = parts.backbone
        self.register_buffer("cam", cam)

    def forward(self, image, pc_tokens):
        img = self.tok(image[:, None], modulation_cond=self.cam)[:, 0].permute(0, 2, 1)  # B Nt C
        cross = torch.cat([img, pc_tokens], dim=1)
        bb = self.bb
        latents = bb.proj_latent(bb.norm_latent(bb.latent_init.expand(cross.shape[0], -1, -1)))
        if bb.mix_latent:
            latents = torch.cat([bb.proj_image(bb.norm_image(cross)), latents], dim=1)
        return cross, latents


def main_specs(parts, cam, slices):
    raw, _ = sf.start_triplane(parts)
    specs = [("spar3d_points.onnx", PointsPart(parts), ["pc"], ["pc_tokens"], None),
             ("spar3d_image.onnx", ImagePart(parts, cam), ["image", "pc_tokens"], ["cross_tokens", "latent"], None)]
    for i in range(len(parts.backbone.main_blocks)):
        specs.append((f"spar3d_block{i}_latent.onnx", sf.LatentPart(parts, i), ["latent", "triplane", "cross_tokens"],
                      ["latent"], None))
        specs.append((f"spar3d_block{i}_triplane.onnx", sf.TriplanePart(parts, i), ["triplane", "latent"],
                      ["triplane"], ("triplane", slices)))
    specs.append(("spar3d_post.onnx", sf.PostPart(parts, raw), ["triplane"], ["scene_codes"], None))
    return specs


def official_scene_codes(parts, cfg, mods, image, pc):
    """SPAR3D.get_scene_codes, as in the official code (before the slicing is installed)."""
    with torch.no_grad():
        cam = parts.camera_embedder(**camera_batch(cfg, mods))
        pc_emb = parts.point_embedder(pc[None])
        tokens = parts.image_tokenizer(image[:, None], modulation_cond=cam)[:, 0].permute(0, 2, 1)
        cross = torch.cat([tokens, pc_emb], dim=1)
        t = parts.backbone(parts.tokenizer(1), encoder_hidden_states=cross, modulation_cond=None)
        return parts.post_processor(parts.tokenizer.detokenize(t))[0]


def load_image(path, size, mods=None):
    """Picture -> [1,3,S,S] RGB on grey 0.5, as the official run.py + SPAR3D.prepare_image do it for a
    picture whose background is already transparent: crop around the object to foreground_ratio 1.3,
    resize, blend over grey with the alpha. A picture without transparency is used as it is."""
    from PIL import Image
    im = Image.open(path).convert("RGBA")
    if mods is not None and np.asarray(im)[..., 3].min() < 255:
        im = mods.sf3d_utils.foreground_crop(im, crop_ratio=FOREGROUND_RATIO)
    im = im.resize((size, size))
    a = np.asarray(im).astype(np.float32) / 255.0
    rgb = 0.5 + (a[..., :3] - 0.5) * a[..., 3:]
    return torch.from_numpy(rgb).permute(2, 0, 1)[None].contiguous()


# --------------------------------------------------------------------------------------------

def export_and_check(specs, env, out_dir, opset, verify, onnx_env):
    info = []
    for fname, mod, ins, outs, sl in specs:
        path = os.path.join(out_dir, fname)
        example = sf.slice_inputs(env, ins, sl)[0]
        graph_out = sf.export_onnx(mod, example, path, ins, outs, opset)
        item = {"file": fname, "inputs": ins, "outputs": dict(zip(graph_out, outs)),
                "params_m": round(sum(p.numel() for p in mod.parameters()) / 1e6, 1)}
        if sl is not None:
            item["slices"] = {"input": sl[0], "count": sl[1], "axis": 1}
        info.append(item)
        if verify:
            sess = sf.ort_session(path)
            t_env = sf.run_chain([(fname, mod, ins, outs, sl)], dict(onnx_env))
            sf.run_part(lambda *a: sess.run(None, {k: np.ascontiguousarray(v.numpy()) for k, v in zip(ins, a)}),
                        onnx_env, ins, outs, sl)
            for n in outs:
                d = sf.rel(onnx_env[n], t_env[n])
                print(f"    {n}: onnx vs torch rel diff {d:.2e}", flush=True)
                assert d < 1e-3, (fname, n, d)
    return info


def real_export(args):
    parts, cfg, mods = load(args)
    os.makedirs(args.out, exist_ok=True)
    size = int(cfg.cond_image_size)
    for tok in (parts.image_tokenizer, parts.pdiff_image_tokenizer):
        sf.bake_position_embeddings(tok.model, size)
    batch = camera_batch(cfg, mods)
    with torch.no_grad():
        cam = parts.camera_embedder(**batch)
        pcam = parts.pdiff_camera_embedder(**batch)
    diff, sch = schedule(cfg, mods)
    image = load_image(args.image, size, mods) if args.image else torch.rand(1, 3, size, size)
    torch.manual_seed(2)
    noise = torch.randn(1, POINT_DIM, NUM_POINTS)
    report = {}

    # ---- point diffusion
    den = parts.pdiff_backbone.denoiser
    pdiff_img = PdiffImagePart(parts, pcam).eval()
    with torch.no_grad():
        cond = pdiff_img(image)
        uncond = parts.pdiff_backbone.cond_embed(torch.zeros(1, cond.shape[1], parts.pdiff_backbone.cfg.cond_dim))
    n_cond, width = cond.shape[1], cond.shape[2]
    uncond.numpy().astype("<f4").tofile(os.path.join(args.out, "spar3d_uncond.bin"))
    print(f"pdiff cond tokens {tuple(cond.shape)}; denoiser sequence {1 + n_cond + NUM_POINTS} tokens", flush=True)
    dspecs = denoiser_specs(den, n_cond, args.denoiser_part_params)
    # Test inputs for the simulator check (spar3d_check.py sim): the real cond at a noisy and a late step.
    g = torch.Generator().manual_seed(3)
    feeds = {}
    for t in (999, 20):
        x = torch.randn(1, POINT_DIM, NUM_POINTS, generator=g).numpy() * (1.0 if t > 500 else 0.3)
        feeds[f"t{t}_x_norm"] = (x / np.std(x, ddof=1)).astype(np.float32)
        feeds[f"t{t}_t_freq"] = timestep_freq(t, width)
        feeds[f"t{t}_cond"] = cond.numpy().astype(np.float32)
    np.savez(os.path.join(args.out, "check_denoiser_inputs.npz"), **feeds)

    t_ref = None
    if args.verify:
        t0 = time.time()
        t_ref = official_pdiff(parts, cfg, mods, image, noise)
        print(f"official point diffusion: {time.time() - t0:.0f}s", flush=True)
        # Our split denoiser in torch, driven by the app-side sampler, vs the official sampler.
        def torch_denoise(x_norm, t_freq, c):
            e = {"x_norm": torch.from_numpy(x_norm), "t_freq": torch.from_numpy(t_freq), "cond": torch.as_tensor(c)}
            return sf.run_chain(dspecs, e)["eps"].numpy()
        pc_t = run_pdiff_numpy(torch_denoise, cond.numpy(), uncond.numpy(), sch, noise.numpy())
        d = float(np.abs(pc_t - t_ref.numpy()).max())
        print(f"app-side sampler + split denoiser (torch) vs official sampler: max abs diff {d:.2e}", flush=True)
        report["pdiff_torch_vs_official_max_abs"] = d
        assert d < 1e-3, d

    print("exporting point diffusion:", flush=True)
    env = {"image": image, "x_norm": torch.randn(1, POINT_DIM, NUM_POINTS), "t_freq": torch.from_numpy(timestep_freq(500, width)),
           "cond": cond}
    sf.run_chain(dspecs, env)
    onnx_env = dict(env)
    pd_info = export_and_check([("spar3d_pdiff_image.onnx", pdiff_img, ["image"], ["cond"], None)] + dspecs,
                               env, args.out, args.opset, args.verify, onnx_env)

    if t_ref is not None:
        pc = t_ref
    else:  # export only: any cloud of the right shape will do
        xyz = torch.rand(NUM_POINTS, 3) - 0.5
        pc = torch.cat([xyz / (xyz.max(0).values - xyz.min(0).values).max(), torch.rand(NUM_POINTS, 3)], 1)
    if args.verify:
        sessions = [(sf.ort_session(os.path.join(args.out, f)), ins, outs) for f, _, ins, outs, _ in dspecs]

        def onnx_denoise(x_norm, t_freq, c):
            e = {"x_norm": x_norm, "t_freq": t_freq, "cond": np.ascontiguousarray(c, np.float32)}
            for s, ins, outs in sessions:
                e.update(zip(outs, s.run(None, {k: e[k] for k in ins})))
            return e["eps"]
        cond_onnx = sf.ort_session(os.path.join(args.out, "spar3d_pdiff_image.onnx")).run(None, {"image": image.numpy()})[0]
        uncond_file = np.fromfile(os.path.join(args.out, "spar3d_uncond.bin"), "<f4").reshape(uncond.shape)
        t0 = time.time()
        pc_onnx = run_pdiff_numpy(onnx_denoise, cond_onnx, uncond_file, sch, noise.numpy())
        d = float(np.abs(pc_onnx - pc.numpy()).max())
        print(f"whole point diffusion in ONNX (app-side sampler) vs official: max abs diff {d:.2e} "
              f"({time.time() - t0:.0f}s on CPU)", flush=True)
        report["pdiff_onnx_vs_official_max_abs"] = d
        np.save(os.path.join(args.out, "check_pc_official.npy"), pc.numpy())
        np.save(os.path.join(args.out, "check_pc_onnx.npy"), pc_onnx)
        np.save(os.path.join(args.out, "check_noise.npy"), noise.numpy())

    # ---- main reconstruction
    ref = None
    if args.verify:
        t0 = time.time()
        ref = official_scene_codes(parts, cfg, mods, image, pc)
        print(f"official scene codes {tuple(ref.shape)} in {time.time() - t0:.0f}s", flush=True)
    sf.install_slicing(mods.backbone)
    specs = main_specs(parts, cam, args.triplane_slices)
    _, triplane0 = sf.start_triplane(parts)
    triplane0.numpy().astype("<f4").tofile(os.path.join(args.out, "spar3d_triplane0.bin"))
    constants = [{"name": "triplane", "file": "spar3d_triplane0.bin", "shape": list(triplane0.shape), "dtype": "float32"},
                 {"name": "uncond", "file": "spar3d_uncond.bin", "shape": list(uncond.shape), "dtype": "float32"}]
    env = sf.run_chain(specs, {"image": image, "pc": pc[None], "triplane": triplane0})
    scene_shape = tuple(env["scene_codes"].shape)
    if ref is not None:
        d = sf.rel(env["scene_codes"], ref)
        print(f"split + sliced torch vs official scene codes: rel diff {d:.2e}", flush=True)
        report["scene_split_vs_official_rel"] = d
        assert d < 1e-4, d
    print("exporting reconstruction parts:", flush=True)
    onnx_env = {"image": image, "pc": pc[None], "triplane": triplane0}
    main_info = export_and_check(specs, env, args.out, args.opset, args.verify, onnx_env)
    if args.verify:
        d = sf.rel(onnx_env["scene_codes"], ref)
        print(f"whole reconstruction ONNX chain vs official: rel diff {d:.2e}", flush=True)
        report["scene_onnx_vs_official_rel"] = d
        np.save(os.path.join(args.out, "check_image.npy"), image.numpy())
        np.save(os.path.join(args.out, "check_scene_official.npy"), ref.numpy())
        np.save(os.path.join(args.out, "check_scene_onnx.npy"), onnx_env["scene_codes"].numpy())

    # ---- decoder (same as SF3D)
    head = sf.Head(parts.decoder, mods.network.get_activation).eval()
    radius = float(cfg.get("radius", 1.0))

    def reference(codes, pts):
        from einops import rearrange
        p = pts[None] / radius
        idx = torch.stack((p[..., [0, 1]], p[..., [0, 2]], p[..., [1, 2]]), dim=-3)
        out = F.grid_sample(codes, rearrange(idx, "B Np N Nd -> (B Np) () N Nd", Np=3), align_corners=True, mode="bilinear")
        feats = rearrange(out, "(B Np) Cp () N -> B N (Np Cp)", Np=3)[0]
        dec = parts.decoder(feats, include=["density", "features", "vertex_offset"])
        d = dec["density"]
        if head.density_is_logit:
            d = parts.decoder.heads["density"](feats) + head.density_bias
        off = torch.tanh(dec["vertex_offset"]) if "vertex_offset" in dec else torch.zeros_like(dec["features"])
        return d, off, dec["features"][:, :3]

    print("exporting point decoder:", flush=True)
    names = sf.export_decoder(head, radius, scene_shape, args.out, args.opset, reference if args.verify else None)
    for a, b in (("sf3d_decoder.onnx", "spar3d_decoder.onnx"), ("sf3d_head.onnx", "spar3d_head.onnx")):
        os.replace(os.path.join(args.out, a), os.path.join(args.out, b))
    tets = sf.convert_tets(args.tets, args.out) if args.tets else None
    if tets:
        new = tets["file"].replace("sf3d_", "spar3d_")
        os.replace(os.path.join(args.out, tets["file"]), os.path.join(args.out, new))
        tets["file"] = new

    # ---- config (SF3D's, plus the point diffusion)
    cfg_view = types.SimpleNamespace(get=lambda k, d=None: cfg.get(k, d), cond_image_size=cfg.cond_image_size)
    conf = sf.write_config(args.out, cfg_view, head, main_info, names, scene_shape, tets, constants)
    os.remove(os.path.join(args.out, "sf3d_config.json"))
    conf.update({
        "engine": ENGINE_ID, "pack_version": PACK_VERSION,
        "license": "Stability AI Community License (see spar3d_LICENSE.md and spar3d_NOTICE.txt in this pack)",
        "point_diffusion": {
            "image_part": "spar3d_pdiff_image.onnx", "image_part_outputs": "cond",
            "denoiser_parts": pd_info[1:], "uncond": "encoder_constants: uncond",
            "num_points": NUM_POINTS, "point_dim": POINT_DIM, "width": int(width), "cond_tokens": int(n_cond),
            "sampler": "ddim, eta 0", "schedule": sch, "note": SAMPLER_NOTE,
        },
        "points_input": {"name": "pc", "shape": [1, NUM_POINTS, POINT_DIM],
                         "from": "the point diffusion's normalised cloud (xyz centred, largest side 1; rgb 0..1)"},
        "encoder_parts_note": "run spar3d_points.onnx first (pc -> pc_tokens), then the parts listed in "
                              "encoder_parts in order (spar3d_points.onnx is listed first)",
        "decoder": dict(conf["decoder"], file="spar3d_decoder.onnx"),
        "head": dict(conf["head"], file="spar3d_head.onnx"),
        "image": dict(conf["image"], foreground_ratio=FOREGROUND_RATIO,
                      camera={"fovy_rad": float(cfg.get("default_fovy_rad", 0.591627)),
                              "distance": float(cfg.get("default_distance", 2.2)),
                              "note": "baked into spar3d_pdiff_image.onnx and spar3d_image.onnx"}),
        "npu_files": "every X.onnx compiles into X_<chip>_ctx.onnx + X_<chip>_ctx_qnn.bin; keep the two together",
        "export_checks": report,
    })
    conf["image"].pop("camera_note", None)
    with open(os.path.join(args.out, "spar3d_config.json"), "w") as f:
        json.dump(conf, f, indent=2)
    print("spar3d_config.json written; checks: " + json.dumps(report), flush=True)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--src", required=True, help="official SPAR3D code (github.com/Stability-AI/stable-point-aware-3d)")
    p.add_argument("--weights", help="folder with config.yaml and model.safetensors")
    p.add_argument("--out", required=True)
    p.add_argument("--image", help="RGBA test picture (background already removed)")
    p.add_argument("--opset", type=int, default=17)
    p.add_argument("--tets")
    p.add_argument("--triplane-slices", type=int, default=4)
    p.add_argument("--denoiser-part-params", type=float, default=DENOISER_PART_PARAMS)
    p.add_argument("--random-weights", action="store_true")
    p.add_argument("--tiny", action="store_true")
    p.add_argument("--verify", action="store_true")
    args = p.parse_args()
    if not (args.weights or args.random_weights):
        p.error("one of --weights / --random-weights is required")
    real_export(args)


if __name__ == "__main__":
    main()
