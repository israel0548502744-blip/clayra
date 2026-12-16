"""Export SF3D (Stable Fast 3D) to ONNX graphs for the Android app (ONNX Runtime + QNN NPU).

TEST ONLY. The SF3D weights and code are under the Stability AI Community License, not one of the
licenses this project allows (MIT/Apache/BSD/OFL). Nothing from this pack may ship in the app until
the owner decides otherwise (see the license notes in .github/workflows/build-sf3d.yml).

SF3D is a successor of TripoSR: image -> triplane -> small MLP queried per 3D point. The app's
TripoSR path (encoder on the NPU, point decoder in chunks, isosurface on the CPU) is reused:

  sf3d_image.onnx    image [1,3,512,512] (RGB 0..1, background already grey 0.5)
                     -> image_tokens [1,Ni,Ci], latent [1,Ni+L,D]
                     DINOv2 with the default camera's modulation baked in.
  sf3d_triplane0.bin the image-independent triplane tokens entering block 0 (float32 [1,3*P*P,C]).
  sf3d_block{i}_latent.onnx    latent, triplane, image_tokens -> latent
  sf3d_block{i}_triplane.onnx  triplane slice, latent -> triplane slice (run on N equal slices)
                     The two halves of one two-stream transformer block. One graph per whole block
                     failed to compile for the SM8750 NPU (QNN error 1002); the halves compile.
  sf3d_post.onnx     triplane [1,3*P*P,C] -> scene_codes [3,40,4P,4P]   (P=96: 384x384 planes)
  sf3d_decoder.onnx  scene_codes + points [CHUNK,3] in (-radius, radius)
                     -> density_logit [CHUNK,1], offset [CHUNK,3], color [CHUNK,3]
  sf3d_head.onnx     the same MLP without the grid sampling: features [CHUNK,3*40] -> same outputs,
                     for sampling the planes on the CPU instead (in case the 70 MB triplane input is
                     too slow to send to the NPU on every chunk).
  sf3d_config.json   everything the app needs to run the parts in order (see write_config).
  sf3d_tets_<res>.bin (optional) the marching-tetrahedra grid: float32 vertices [Nv,3] in 0..1,
                     then int32 tets [Nt,4], little endian.

The encoder is split in parts because one graph would be 3.3 GB in float32 (over the 2 GB limit of a
GitHub release asset and of a single ONNX file) and because big NPU graphs hit QNN error 1002
(out of memory), as with TripoSG. Inside the parts, attention and feed-forward layers are evaluated
in fixed slices over the query tokens (exactly the same math), so no single op needs more than
about the attention matrix TripoSR already runs on the phone.

Dropped from the official pipeline (not needed for a printable, vertex-coloured mesh): UV unwrap and
texture baking (C++/CUDA extensions), the CLIP material estimator (one roughness/metallic value),
the illumination estimator, remeshing, and the normal-map head.

Usage (CI installs the official SF3D code and passes its folder as --sf3d-src):
  python export_sf3d.py --sf3d-src SF3D_REPO --weights WEIGHTS_DIR --out out --verify
  python export_sf3d.py --sf3d-src SF3D_REPO --random-weights --tiny --out /tmp/t --verify
  python export_sf3d.py --self-test --out /tmp/t     # no SF3D code needed: checks this file's own parts
"""

import argparse
import json
import math
import os
import shutil
import sys
import tempfile
import time
import types

import numpy as np
import torch
import torch.nn as nn
import torch.nn.functional as F

ENGINE_ID = "sf3d"
PACK_VERSION = 1
DECODER_CHUNK = 32768
# Largest attention matrix (batch * heads * queries * keys) one op may hold. 16 heads x 3200 x 3200
# is the size of TripoSR's backbone self-attention, which runs on the phone's NPU.
ATTN_BUDGET = 16 * 3200 * 3200
# Feed-forward layers over more tokens than this run in slices (the GEGLU inner layer is 16x wider).
FF_CHUNK = 4096
FOREGROUND_RATIO = 0.85  # default of the official run.py

# Official default camera for a single input image (sf3d.utils.default_cond_c2w and SF3D.Config).
DEFAULT_FOVY_DEG = 40.0
DEFAULT_DISTANCE = 1.6

# Only for --random-weights (the real config.yaml comes with the gated weights). Class names and
# sizes follow the defaults in the public SF3D code and the paper; numbers marked "guess" are not
# known without the gated config and do not matter for a pipeline smoke test.
OFFLINE_CONFIG = {
    "cond_image_size": 512,
    "isosurface_resolution": 160,
    "isosurface_threshold": 10.0,
    "radius": 0.87,  # guess (the paper's TripoSR heritage)
    "background_color": [0.5, 0.5, 0.5],
    "default_fovy_deg": DEFAULT_FOVY_DEG,
    "default_distance": DEFAULT_DISTANCE,
    "camera_embedder_cls": "sf3d.models.camera.LinearCameraEmbedder",
    "camera_embedder": {"in_channels": 25, "out_channels": 768,
                        "conditions": ["c2w_cond", "intrinsic_normed_cond"]},
    "image_tokenizer_cls": "sf3d.models.tokenizers.image.DINOV2SingleImageTokenizer",
    "image_tokenizer": {"pretrained_model_name_or_path": "facebook/dinov2-large",
                        "width": 512, "height": 512, "modulation_cond_dim": 768},
    "tokenizer_cls": "sf3d.models.tokenizers.triplane.TriplaneLearnablePositionalEmbedding",
    "tokenizer": {"plane_size": 96, "num_channels": 1024},
    "backbone_cls": "sf3d.models.transformers.backbone.TwoStreamInterleaveTransformer",
    "backbone": {"num_attention_heads": 16, "attention_head_dim": 64, "raw_triplane_channels": 1024,
                 "triplane_channels": 1024, "raw_image_channels": 1024, "num_latents": 1792,
                 "num_blocks": 4, "num_basic_blocks": 3, "cross_attention_dim": 1024},
    "post_processor_cls": "sf3d.models.network.PixelShuffleUpsampleNetwork",
    "post_processor": {"in_channels": 1024, "out_channels": 40, "scale_factor": 4, "conv_layers": 4},
    "decoder_cls": "sf3d.models.network.MaterialMLP",
    "decoder": {"in_channels": 120, "n_neurons": 64, "activation": "silu", "heads": [  # guess
        {"name": "density", "out_channels": 1, "n_hidden_layers": 2,
         "output_activation": "trunc_exp", "out_bias": -1.0},
        {"name": "features", "out_channels": 3, "n_hidden_layers": 3, "output_activation": "sigmoid"},
        {"name": "perturb_normal", "out_channels": 3, "n_hidden_layers": 3,
         "output_activation": "normalize_channel_last", "out_bias": 0.0},
        {"name": "vertex_offset", "out_channels": 3, "n_hidden_layers": 2},
    ]},
}

# DINOv2-large (facebook/dinov2-large config.json, Apache-2.0); --tiny shrinks it.
DINOV2_LARGE = dict(hidden_size=1024, num_hidden_layers=24, num_attention_heads=16, mlp_ratio=4,
                    patch_size=14, image_size=518, layerscale_value=1.0, use_swiglu_ffn=False)


def tiny_config():
    """Same structure at a fraction of the size, for a quick smoke test on a CPU runner."""
    import copy
    c = copy.deepcopy(OFFLINE_CONFIG)
    c["camera_embedder"]["out_channels"] = 32
    c["image_tokenizer"]["modulation_cond_dim"] = 32
    c["tokenizer"] = {"plane_size": 24, "num_channels": 64}
    c["backbone"].update(num_attention_heads=4, attention_head_dim=16, raw_triplane_channels=64,
                         triplane_channels=64, raw_image_channels=64, num_latents=128,
                         num_blocks=2, num_basic_blocks=1, cross_attention_dim=64)
    c["post_processor"]["in_channels"] = 64
    return c, dict(DINOV2_LARGE, hidden_size=64, num_hidden_layers=2, num_attention_heads=4)


# --------------------------------------------------------------------------------------------
# Sliced attention / feed-forward (exactly the same math as the originals, static slices).

def sliced_cross_attention(attn, x_q, x_kv, budget=None):
    """CrossAttention.forward of the SF3D backbone, with the queries in slices so that no
    attention matrix is larger than [budget] elements. Uses the module's own weights."""
    budget = budget or ATTN_BUDGET
    b, n_q, c = x_q.shape
    n_kv = x_kv.shape[1]
    h = attn.num_heads
    k = attn.wk(x_kv).reshape(b, n_kv, h, c // h).permute(0, 2, 3, 1)  # B H d Nkv
    v = attn.wv(x_kv).reshape(b, n_kv, h, c // h).permute(0, 2, 1, 3)  # B H Nkv d
    step = max(1, budget // (b * h * n_kv))
    outs = []
    for s in range(0, n_q, step):
        q = attn.wq(x_q[:, s:s + step])
        m = q.shape[1]
        q = q.reshape(b, m, h, c // h).permute(0, 2, 1, 3) * attn.scale
        w = torch.softmax(torch.matmul(q, k), dim=-1)
        outs.append(torch.matmul(w, v).permute(0, 2, 1, 3).reshape(b, m, c))
    x = outs[0] if len(outs) == 1 else torch.cat(outs, dim=1)
    return attn.proj_drop(attn.proj(x))


def sliced_feed_forward(ff_forward, module, x, chunk=None):
    chunk = chunk or FF_CHUNK
    n = x.shape[1]
    if n <= chunk:
        return ff_forward(module, x)
    return torch.cat([ff_forward(module, x[:, s:s + chunk]) for s in range(0, n, chunk)], dim=1)


def install_slicing(backbone_module):
    """Swap the backbone's CrossAttention / FeedForward forwards for the sliced ones."""
    cross, ff = backbone_module.CrossAttention, backbone_module.FeedForward
    if getattr(cross, "_sliced", False):
        return
    orig_ff = ff.forward
    cross.forward = lambda self, x_q, x_kv: sliced_cross_attention(self, x_q, x_kv)
    ff.forward = lambda self, x: sliced_feed_forward(orig_ff, self, x)
    cross._sliced = True


# --------------------------------------------------------------------------------------------
# Point decoder (shared by the real export and the self-test).

def density_mode(activation, out_bias):
    """How the app turns the exported density into inside/outside. Exponential activations are
    exported before the exp (fp16 on the NPU would overflow), and the threshold moves instead."""
    a = (activation or "none").lower()
    if a in ("exp", "trunc_exp"):
        return True, 0.0
    if a in ("shifted_exp", "shifted_trunc_exp"):
        return True, 1.0
    return False, 0.0


def spec_get(spec, key, default=None):
    """A head spec field, with HeadSpec's default when the config leaves it out."""
    v = spec.get(key, default) if hasattr(spec, "get") else getattr(spec, key, default)
    return default if v is None else v


class Head(nn.Module):
    """MaterialMLP heads used for a printable mesh: density, vertex offset, colour."""

    def __init__(self, decoder, get_activation):
        super().__init__()
        specs = {h.name: h for h in decoder.cfg.heads}
        missing = {"density", "features"} - set(specs)
        if missing:
            raise ValueError(f"decoder has no {missing} head; heads are {list(specs)}")
        self.heads = decoder.heads
        self.density_activation = spec_get(specs["density"], "output_activation")
        self.density_bias = float(spec_get(specs["density"], "out_bias", 0.0))
        self.density_is_logit, self.density_shift = density_mode(self.density_activation, self.density_bias)
        self.density_act = get_activation(self.density_activation)
        self.color_activation = spec_get(specs["features"], "output_activation")
        self.color_bias = float(spec_get(specs["features"], "out_bias", 0.0))
        self.color_act = get_activation(self.color_activation)
        self.has_offset = "vertex_offset" in specs
        if self.has_offset:
            self.offset_act = get_activation(spec_get(specs["vertex_offset"], "output_activation"))
            self.offset_bias = float(spec_get(specs["vertex_offset"], "out_bias", 0.0))

    def forward(self, feats):
        d = self.heads["density"](feats) + self.density_bias
        if not self.density_is_logit:
            d = self.density_act(d)
        color = self.color_act(self.heads["features"](feats) + self.color_bias)
        if self.has_offset:
            # Official isosurface: grid += (1 / resolution) * tanh(head output), in 0..1 grid units.
            off = torch.tanh(self.offset_act(self.heads["vertex_offset"](feats) + self.offset_bias))
        else:
            off = torch.zeros_like(color)
        return d, off, color[:, :3]


def sample_triplane(scene_codes, points, radius):
    """SF3D.query_triplane for one object: points in (-radius, radius) -> features [N, 3*C].
    Plane order (x,y), (x,z), (y,z); bilinear with align_corners=True (TripoSR used False)."""
    x = points / radius
    idx = torch.stack((x[:, [0, 1]], x[:, [0, 2]], x[:, [1, 2]]), dim=0)  # 3 N 2
    feats = F.grid_sample(scene_codes, idx[:, None], align_corners=True, mode="bilinear")  # 3 C 1 N
    p, c, _, n = feats.shape
    return feats[:, :, 0, :].permute(2, 0, 1).reshape(n, p * c)


class PointDecoder(nn.Module):
    def __init__(self, head, radius):
        super().__init__()
        self.head = head
        self.radius = radius

    def forward(self, scene_codes, points):
        return self.head(sample_triplane(scene_codes, points, self.radius))


# --------------------------------------------------------------------------------------------
# Loading the official model parts.

def import_sf3d(src):
    """Import only the SF3D modules the graphs need. The desktop-only extras (background removal,
    UV unwrapper, texture baker, CLIP) are stubbed: they are never called here."""
    sys.path.insert(0, os.path.abspath(src))
    for name in ("rembg", "texture_baker", "uv_unwrapper", "open_clip", "gpytoolbox", "pynanoinstantmeshes"):
        if name not in sys.modules:
            try:
                __import__(name)
            except ImportError:
                sys.modules[name] = types.ModuleType(name)
    import sf3d.models.network as network
    import sf3d.models.tokenizers.image as image_tok
    import sf3d.models.transformers.backbone as backbone
    import sf3d.models.utils as utils
    import sf3d.utils as sf3d_utils
    return types.SimpleNamespace(network=network, image_tok=image_tok, backbone=backbone,
                                 utils=utils, sf3d_utils=sf3d_utils)


class Parts(nn.Module):
    NAMES = ("camera_embedder", "image_tokenizer", "tokenizer", "backbone", "post_processor", "decoder")

    def __init__(self, cfg, mods):
        super().__init__()
        for n in self.NAMES:
            setattr(self, n, mods.utils.find_class(cfg[n + "_cls"])(cfg[n]))


def load(args):
    from omegaconf import OmegaConf
    from transformers import Dinov2Config

    mods = import_sf3d(args.sf3d_src)
    if args.random_weights:
        cfg_dict, dino = tiny_config() if args.tiny else (OFFLINE_CONFIG, DINOV2_LARGE)
        cfg = OmegaConf.create(cfg_dict)
        dino_cfg = lambda name: Dinov2Config(**dino)  # noqa: E731
    else:
        cfg = OmegaConf.load(os.path.join(args.weights, "config.yaml"))
        OmegaConf.resolve(cfg)
        dino_cfg = lambda name: Dinov2Config.from_pretrained(name)  # noqa: E731  (config.json only)
    print("config:\n" + OmegaConf.to_yaml(cfg), flush=True)

    # The checkpoint already holds DINOv2's weights: build it from its config, don't download it.
    mods.image_tok.Dinov2Model.from_pretrained = classmethod(lambda cls, name, **_: cls(dino_cfg(name)))
    torch.manual_seed(0)
    parts = Parts(cfg, mods).eval()
    if not args.random_weights:
        from safetensors.torch import load_model
        missing, unexpected = load_model(parts, os.path.join(args.weights, "model.safetensors"), strict=False)
        skipped = sorted({k.split(".")[0] for k in unexpected})
        print(f"weights loaded; not used here: {skipped}", flush=True)
        if missing:
            raise RuntimeError(f"weights missing for {len(missing)} tensors, e.g. {missing[:5]}")
    else:
        # Random init leaves the zero-initialised modulations and offsets inert; give every
        # parameter some signal so the export check compares something.
        with torch.no_grad():
            for p in parts.parameters():
                if p.abs().max() == 0:
                    p.normal_(0, 0.02)
    n = sum(p.numel() for p in parts.parameters())
    print(f"model parts: {n / 1e6:.1f}M parameters "
          + ", ".join(f"{k} {sum(p.numel() for p in getattr(parts, k).parameters()) / 1e6:.1f}M"
                      for k in Parts.NAMES), flush=True)
    return parts, cfg, mods


def camera_embedding(parts, cfg, mods):
    size = cfg.cond_image_size
    c2w = mods.sf3d_utils.default_cond_c2w(cfg.get("default_distance", DEFAULT_DISTANCE))
    intr, intr_n = mods.sf3d_utils.create_intrinsic_from_fov_deg(
        cfg.get("default_fovy_deg", DEFAULT_FOVY_DEG), size, size)
    batch = {"c2w_cond": c2w.view(1, 1, 4, 4), "intrinsic_cond": intr.view(1, 1, 3, 3),
             "intrinsic_normed_cond": intr_n.view(1, 1, 3, 3)}
    with torch.no_grad():
        return parts.camera_embedder(**batch)  # 1 1 Cc


def bake_position_embeddings(dino, size):
    """Resize DINOv2's position embeddings to the fixed input once (the resize doesn't trace)."""
    emb = dino.embeddings
    patch = dino.config.patch_size
    n = (size // patch) ** 2 + 1
    with torch.no_grad():
        dummy = torch.zeros(1, n, emb.position_embeddings.shape[-1])
        resized = emb.interpolate_pos_encoding(dummy, size, size)
    emb.position_embeddings = nn.Parameter(resized.clone())


# --------------------------------------------------------------------------------------------
# Encoder parts (mirror SF3D.get_scene_codes and TwoStreamInterleaveTransformer.forward).

class ImagePart(nn.Module):
    def __init__(self, parts, cam):
        super().__init__()
        self.tok = parts.image_tokenizer
        self.bb = parts.backbone
        self.register_buffer("cam", cam)

    def image_tokens(self, image):
        t = self.tok(image[:, None], modulation_cond=self.cam)  # B 1 C Nt
        return t[:, 0].permute(0, 2, 1)  # B Nt C

    def forward(self, image):
        img = self.image_tokens(image)
        bb = self.bb
        latents = bb.proj_latent(bb.norm_latent(bb.latent_init.expand(img.shape[0], -1, -1)))
        if bb.mix_latent:
            latents = torch.cat([bb.proj_image(bb.norm_image(img)), latents], dim=1)
        return img, latents


def start_triplane(parts):
    """Image-independent triplane tokens entering block 0, and the raw tokens for the residual."""
    bb = parts.backbone
    with torch.no_grad():
        raw = parts.tokenizer(1)  # 1 C N
        if isinstance(bb.norm_triplane, nn.GroupNorm):
            t = bb.norm_triplane(raw).permute(0, 2, 1)
        else:
            t = bb.norm_triplane(raw.permute(0, 2, 1))
        return raw, bb.proj_triplane(t)


class LatentPart(nn.Module):
    """First half of a two-stream block: the latents read the triplane, then think (fuse in +
    basic blocks)."""

    def __init__(self, parts, i):
        super().__init__()
        self.block = parts.backbone.main_blocks[i]

    def forward(self, latent, triplane, image_tokens):
        latent = self.block.fuse_block_in(latent, triplane)
        for b in self.block.transformer_block:
            latent = b(latent, image_tokens)
        return latent


class TriplanePart(nn.Module):
    """Second half: the triplane tokens read the latents (fuse out). Every token is independent,
    so the app runs this graph on slices of the triplane and joins the results."""

    def __init__(self, parts, i):
        super().__init__()
        self.block = parts.backbone.main_blocks[i]

    def forward(self, triplane, latent):
        return self.block.fuse_block_out(triplane, latent)


class PostPart(nn.Module):
    def __init__(self, parts, raw):
        super().__init__()
        self.bb = parts.backbone
        self.tokenizer = parts.tokenizer
        self.post = parts.post_processor
        self.register_buffer("raw", raw)

    def forward(self, triplane):
        t = self.bb.proj_out(triplane).permute(0, 2, 1) + self.raw
        return self.post(self.tokenizer.detokenize(t))[0]  # 3 C H W


def encoder_specs(parts, cam, slices):
    """[(file, module, input names, output names, slices)] in run order. A whole two-stream block
    in one graph does not fit the NPU (QNN error 1002 when compiling for SM8750), its two halves
    do, so each block is two graphs. slices = (input name, count): run per slice along axis 1."""
    raw, _ = start_triplane(parts)
    specs = [("sf3d_image.onnx", ImagePart(parts, cam), ["image"], ["image_tokens", "latent"], None)]
    for i in range(len(parts.backbone.main_blocks)):
        specs.append((f"sf3d_block{i}_latent.onnx", LatentPart(parts, i), ["latent", "triplane", "image_tokens"],
                      ["latent"], None))
        specs.append((f"sf3d_block{i}_triplane.onnx", TriplanePart(parts, i), ["triplane", "latent"],
                      ["triplane"], ("triplane", slices)))
    specs.append(("sf3d_post.onnx", PostPart(parts, raw), ["triplane"], ["scene_codes"], None))
    return specs


def slice_inputs(env, ins, sl):
    """Input tuples for every slice (one tuple when the part is not sliced)."""
    if sl is None:
        return [[env[k] for k in ins]]
    name, count = sl
    n = env[name].shape[1]
    assert n % count == 0, f"{name} has {n} tokens, not divisible by {count}"
    step = n // count
    return [[env[k][:, s:s + step] if k == name else env[k] for k in ins] for s in range(0, n, step)]


def run_part(fn, env, ins, outs, sl):
    results = [fn(*args) for args in slice_inputs(env, ins, sl)]
    results = [r if isinstance(r, (tuple, list)) else (r,) for r in results]
    joined = [torch.as_tensor(r[0]) if len(r) == 1 else torch.cat([torch.as_tensor(x) for x in r], dim=1)
              for r in zip(*results)]
    env.update(zip(outs, joined))


def run_chain(specs, env):
    with torch.no_grad():
        for _, mod, ins, outs, sl in specs:
            run_part(mod, env, ins, outs, sl)
    return env


def reference_scene_codes(parts, cam, image):
    """SF3D.get_scene_codes as in the official code, before the slicing is installed."""
    with torch.no_grad():
        tokens = parts.image_tokenizer(image[:, None], modulation_cond=cam)[:, 0].permute(0, 2, 1)
        t = parts.backbone(parts.tokenizer(1), encoder_hidden_states=tokens)
        return parts.post_processor(parts.tokenizer.detokenize(t))[0]


# --------------------------------------------------------------------------------------------
# ONNX helpers.

def export_onnx(module, inputs, path, in_names, out_names, opset):
    # Outputs that are also inputs (block i passes "latent" on) get a distinct graph name.
    graph_out = [n + "_out" if n in in_names else n for n in out_names]
    t0 = time.time()
    with torch.no_grad():
        torch.onnx.export(module, tuple(inputs), path, input_names=in_names, output_names=graph_out,
                          opset_version=opset, do_constant_folding=True, dynamo=False)
    print(f"  {os.path.basename(path)}: {os.path.getsize(path) / 2**20:.1f} MB in {time.time() - t0:.0f}s", flush=True)
    return graph_out


def ort_session(path):
    import onnxruntime as ort
    so = ort.SessionOptions()
    so.graph_optimization_level = ort.GraphOptimizationLevel.ORT_ENABLE_BASIC
    return ort.InferenceSession(path, so, providers=["CPUExecutionProvider"])


def rel(a, b):
    a, b = np.asarray(a, np.float64), np.asarray(b, np.float64)
    return float(np.abs(a - b).max() / max(np.abs(b).max(), 1e-12))


def export_decoder(head, radius, scene_shape, out_dir, opset, verify_ref=None):
    """sf3d_decoder.onnx (with grid sampling) and sf3d_head.onnx (MLP only)."""
    dec = PointDecoder(head, radius).eval()
    codes = torch.randn(*scene_shape)
    pts = (torch.rand(DECODER_CHUNK, 3) * 2 - 1) * radius
    feats = sample_triplane(codes, pts, radius)
    names = ["density_logit" if head.density_is_logit else "density", "offset", "color"]
    dpath, hpath = os.path.join(out_dir, "sf3d_decoder.onnx"), os.path.join(out_dir, "sf3d_head.onnx")
    export_onnx(dec, (codes, pts), dpath, ["scene_codes", "points"], names, opset)
    export_onnx(head, (feats,), hpath, ["features"], names, opset)
    if verify_ref is not None:
        with torch.no_grad():
            want = verify_ref(codes, pts)
        got = ort_session(dpath).run(None, {"scene_codes": codes.numpy(), "points": pts.numpy()})
        goth = ort_session(hpath).run(None, {"features": feats.numpy()})
        for n, g, gh, w in zip(names, got, goth, want):
            print(f"  decoder {n}: onnx vs reference rel diff {rel(g, w):.2e}, head-only {rel(gh, w):.2e}", flush=True)
            assert rel(g, w) < 1e-3 and rel(gh, w) < 1e-3, n
    return names


def convert_tets(npz_path, out_dir):
    t = np.load(npz_path, allow_pickle=False)
    v = np.ascontiguousarray(t["vertices"], dtype="<f4")
    i = np.ascontiguousarray(t["indices"], dtype="<i4")
    assert v.ndim == 2 and v.shape[1] == 3 and i.ndim == 2 and i.shape[1] == 4
    assert i.min() >= 0 and i.max() < len(v)
    name = os.path.splitext(os.path.basename(npz_path))[0].replace("_tets", "")
    out = os.path.join(out_dir, f"sf3d_tets_{name}.bin")
    with open(out, "wb") as f:
        f.write(v.tobytes())
        f.write(i.tobytes())
    print(f"  {os.path.basename(out)}: {len(v)} vertices, {len(i)} tets, {os.path.getsize(out) / 2**20:.1f} MB")
    return {"file": os.path.basename(out), "vertices": int(len(v)), "tets": int(len(i)),
            "layout": "float32 vertices [Nv,3] in 0..1, then int32 tets [Nt,4], little endian"}


def write_config(out_dir, cfg, head, parts_info, decoder_names, scene_shape, tets, constants=()):
    radius = float(cfg.get("radius", 1.0))
    iso = float(cfg.get("isosurface_threshold", 10.0))
    res = int(cfg.get("isosurface_resolution", 160))
    density = {"activation": head.density_activation, "threshold": iso,
               "exported_before_activation": head.density_is_logit}
    if head.density_is_logit:
        # inside <=> exp(logit - shift) > iso <=> logit > ln(iso) + shift
        density["threshold_logit"] = math.log(iso) + head.density_shift
    conf = {
        "engine": ENGINE_ID,
        "pack_version": PACK_VERSION,
        "test_only": True,
        "license": "Stability AI Community License (see sf3d_LICENSE.md and sf3d_NOTICE.txt in this pack)",
        "attribution": "Powered by Stability AI",
        "image": {"size": int(cfg.cond_image_size), "layout": "NCHW float32 RGB 0..1",
                  "background": list(cfg.get("background_color", [0.5, 0.5, 0.5])),
                  "foreground_ratio": FOREGROUND_RATIO,
                  "normalization": "inside the graph (ImageNet mean/std)",
                  "camera": {"fovy_deg": float(cfg.get("default_fovy_deg", DEFAULT_FOVY_DEG)),
                             "distance": float(cfg.get("default_distance", DEFAULT_DISTANCE)),
                             "note": "baked into sf3d_image.onnx"}},
        "encoder_constants": list(constants),
        "encoder_parts": parts_info,
        "encoder_note": "keep a map name -> tensor; start with the image and encoder_constants, run the "
                        "parts in order, each reading its inputs and writing its outputs (graph name -> map "
                        "name); a part with slices runs once per equal slice of that input along the axis, "
                        "and its outputs are joined along the same axis",
        "scene_codes_shape": list(scene_shape),
        "decoder": {"file": "sf3d_decoder.onnx", "chunk": DECODER_CHUNK, "inputs": ["scene_codes", "points"],
                    "outputs": decoder_names},
        "head": {"file": "sf3d_head.onnx", "chunk": DECODER_CHUNK, "inputs": ["features"],
                 "features": scene_shape[0] * scene_shape[1], "outputs": decoder_names},
        "radius": radius,
        "triplane_sampling": {"planes": [[0, 1], [0, 2], [1, 2]], "coords": "points / radius",
                              "align_corners": True, "feature_order": "plane-major (plane0 C, plane1 C, plane2 C)"},
        "density": density,
        "offset": {"scale": 2.0 * radius / res,
                   "note": "world offset = scale * offset, for marching-tetrahedra grid vertices"},
        "color": {"activation": head.color_activation, "space": "albedo (delit)"},
        "isosurface": {"method": "marching_tetrahedra", "resolution": res, "points_range": [0.0, 1.0],
                       "to_world": "p * 2 * radius - radius", "tets": tets,
                       "fallback": "regular grid + the app's surface extraction at the same threshold, no offsets"},
        "orientation": "official output turns the mesh -90 deg about X, then 90 deg about Y, and flips the "
                       "faces; the same turn as TripoSR's gradio orientation",
        "npu_files": "the workflow compiles every X.onnx into X_sm8750_ctx.onnx + X_sm8750_ctx_qnn.bin "
                     "(Snapdragon 8 Elite, keep the two together); sf3d_npu_report.txt says which compiled",
        "dropped": ["uv unwrap", "texture baking", "material (roughness/metallic) estimator",
                    "illumination estimator", "normal-map head", "remeshing"],
    }
    path = os.path.join(out_dir, "sf3d_config.json")
    with open(path, "w") as f:
        json.dump(conf, f, indent=2)
    print("  sf3d_config.json written", flush=True)
    return conf


# --------------------------------------------------------------------------------------------

def real_export(args):
    parts, cfg, mods = load(args)
    os.makedirs(args.out, exist_ok=True)
    size = int(cfg.cond_image_size)
    bake_position_embeddings(parts.image_tokenizer.model, size)
    cam = camera_embedding(parts, cfg, mods)

    torch.manual_seed(1)
    image = torch.rand(1, 3, size, size)
    ref = None
    if args.verify:
        t0 = time.time()
        ref = reference_scene_codes(parts, cam, image)
        print(f"reference scene codes {tuple(ref.shape)} in {time.time() - t0:.0f}s", flush=True)

    install_slicing(mods.backbone)
    specs = encoder_specs(parts, cam, args.triplane_slices)
    _, triplane0 = start_triplane(parts)
    t0_file = "sf3d_triplane0.bin"
    triplane0.numpy().astype("<f4").tofile(os.path.join(args.out, t0_file))
    constants = [{"name": "triplane", "file": t0_file, "shape": list(triplane0.shape), "dtype": "float32"}]
    print(f"  {t0_file}: {os.path.getsize(os.path.join(args.out, t0_file)) / 2**20:.1f} MB (start triplane)", flush=True)
    env = run_chain(specs, {"image": image, "triplane": triplane0})
    scene_shape = tuple(env["scene_codes"].shape)
    if ref is not None:
        d = rel(env["scene_codes"], ref)
        print(f"split + sliced torch vs official forward: rel diff {d:.2e}", flush=True)
        assert d < 1e-4, d

    print("exporting encoder parts:", flush=True)
    parts_info = []
    onnx_env = {"image": image, "triplane": triplane0}
    for fname, mod, ins, outs, sl in specs:
        path = os.path.join(args.out, fname)
        example = slice_inputs(env, ins, sl)[0]  # shapes only
        graph_out = export_onnx(mod, example, path, ins, outs, args.opset)
        info = {"file": fname, "inputs": ins, "outputs": dict(zip(graph_out, outs))}
        if sl is not None:
            info["slices"] = {"input": sl[0], "count": sl[1], "axis": 1}
        parts_info.append(info)
        if args.verify:
            # Same inputs into PyTorch and ONNX Runtime; the ONNX outputs feed the next part.
            sess = ort_session(path)
            t_env = run_chain([(fname, mod, ins, outs, sl)], dict(onnx_env))
            run_part(lambda *a: sess.run(None, {k: np.ascontiguousarray(v.numpy()) for k, v in zip(ins, a)}),
                     onnx_env, ins, outs, sl)
            for n in outs:
                d = rel(onnx_env[n], t_env[n])
                print(f"    {n}: onnx vs torch rel diff {d:.2e}", flush=True)
                assert d < 1e-3, (fname, n, d)
    if args.verify:
        print(f"whole ONNX chain vs official forward: rel diff {rel(onnx_env['scene_codes'], ref):.2e}", flush=True)

    head = Head(parts.decoder, mods.network.get_activation).eval()
    radius = float(cfg.get("radius", 1.0))

    def reference(codes, pts):
        # SF3D.query_triplane + MaterialMLP, written as in the official code.
        from einops import rearrange
        p = pts[None] / radius
        idx = torch.stack((p[..., [0, 1]], p[..., [0, 2]], p[..., [1, 2]]), dim=-3)
        out = F.grid_sample(codes, rearrange(idx, "B Np N Nd -> (B Np) () N Nd", Np=3),
                            align_corners=True, mode="bilinear")
        feats = rearrange(out, "(B Np) Cp () N -> B N (Np Cp)", Np=3)[0]
        dec = parts.decoder(feats, include=["density", "features", "vertex_offset"])
        d = dec["density"]
        if head.density_is_logit:  # compare in the exported (pre-exp) space
            d = parts.decoder.heads["density"](feats) + head.density_bias
        off = torch.tanh(dec["vertex_offset"]) if "vertex_offset" in dec else torch.zeros_like(dec["features"])
        return d, off, dec["features"][:, :3]

    print("exporting point decoder:", flush=True)
    names = export_decoder(head, radius, scene_shape, args.out, args.opset, reference if args.verify else None)
    tets = convert_tets(args.tets, args.out) if args.tets else None
    write_config(args.out, cfg, head, parts_info, names, scene_shape, tets, constants)


def self_test(args):
    """Checks this file's own pieces without the SF3D code: the sliced attention and feed-forward
    against plain attention, and the point decoder export against PyTorch."""
    torch.manual_seed(0)

    class Attn(nn.Module):  # the attribute layout of SF3D's CrossAttention
        def __init__(self, dim, kv_dim, heads):
            super().__init__()
            self.num_heads, self.scale = heads, (dim // heads) ** -0.5
            self.wq, self.wk, self.wv = nn.Linear(dim, dim, bias=False), nn.Linear(kv_dim, dim, bias=False), nn.Linear(kv_dim, dim, bias=False)
            self.proj, self.proj_drop = nn.Linear(dim, dim), nn.Dropout(0.0)

        def plain(self, x_q, x_kv):
            b, nq, c = x_q.shape
            q = self.wq(x_q).reshape(b, nq, self.num_heads, -1).permute(0, 2, 1, 3)
            k = self.wk(x_kv).reshape(b, -1, self.num_heads, c // self.num_heads).permute(0, 2, 1, 3)
            v = self.wv(x_kv).reshape(b, -1, self.num_heads, c // self.num_heads).permute(0, 2, 1, 3)
            x = F.scaled_dot_product_attention(q, k, v, scale=self.scale).permute(0, 2, 1, 3).reshape(b, nq, c)
            return self.proj(x)

    a = Attn(64, 48, 4).eval()
    xq, xkv = torch.randn(1, 1000, 64), torch.randn(1, 777, 48)
    with torch.no_grad():
        for budget in (4 * 1000 * 777, 4 * 100 * 777, 4 * 777):  # 1 slice, 10 slices, 1 query per slice
            d = rel(sliced_cross_attention(a, xq, xkv, budget), a.plain(xq, xkv))
            print(f"sliced attention (budget {budget}): rel diff {d:.2e}")
            assert d < 1e-5
        ff = nn.Sequential(nn.Linear(64, 256), nn.GELU(), nn.Linear(256, 64))
        d = rel(sliced_feed_forward(lambda m, x: m(x), ff, xq, 300), ff(xq))
        print(f"sliced feed-forward: rel diff {d:.2e}")
        assert d < 1e-6

    # A part run on token slices gives the same as one run over all tokens.
    lin = nn.Linear(64, 64)
    env = {"t": torch.randn(1, 1000, 64), "o": torch.randn(1, 5, 64)}
    run_part(lambda t, o: (lin(t) + o.mean(1, keepdim=True), t * 2), env, ["t", "o"], ["y", "z"], ("t", 4))
    with torch.no_grad():
        assert rel(env["y"], lin(env["t"]) + env["o"].mean(1, keepdim=True)) < 1e-6 and env["z"].shape == env["t"].shape
    print("sliced part runner: ok")

    # Sliced attention survives ONNX export with the same numbers.
    class Wrap(nn.Module):
        def __init__(self, a):
            super().__init__()
            self.a = a

        def forward(self, q, kv):
            return sliced_cross_attention(self.a, q, kv, 4 * 100 * 777)

    os.makedirs(args.out, exist_ok=True)
    p = os.path.join(args.out, "selftest_attn.onnx")
    export_onnx(Wrap(a).eval(), (xq, xkv), p, ["q", "kv"], ["y"], args.opset)
    got = ort_session(p).run(None, {"q": xq.numpy(), "kv": xkv.numpy()})[0]
    with torch.no_grad():
        d = rel(got, a.plain(xq, xkv))
    print(f"sliced attention onnx vs plain: rel diff {d:.2e}")
    assert d < 1e-5

    # Decoder: a stand-in with MaterialMLP's layout (cfg.heads, heads ModuleDict) at SF3D's sizes.
    class Spec:
        def __init__(self, name, out, act, bias=0.0):
            self.name, self.out_channels, self.output_activation, self.out_bias = name, out, act, bias

    acts = {None: lambda x: x, "sigmoid": torch.sigmoid, "trunc_exp": torch.exp, "shifted_trunc_exp": lambda x: torch.exp(x - 1)}
    specs = [Spec("density", 1, "shifted_trunc_exp", -1.0), Spec("features", 3, "sigmoid"), Spec("vertex_offset", 3, None)]
    dec = types.SimpleNamespace(cfg=types.SimpleNamespace(heads=specs), heads=nn.ModuleDict({
        s.name: nn.Sequential(nn.Linear(120, 64), nn.SiLU(), nn.Linear(64, 64), nn.SiLU(), nn.Linear(64, s.out_channels))
        for s in specs}))
    head = Head(dec, lambda n: acts[n]).eval()
    assert head.density_is_logit and head.density_shift == 1.0
    radius = 0.87

    def reference(codes, pts):  # written independently of sample_triplane, with explicit bilinear maths
        n = pts.shape[0]
        x = (pts / radius).numpy()
        c = codes.numpy()
        planes = [(0, 1), (0, 2), (1, 2)]
        out = []
        for pi, (u, v) in enumerate(planes):
            hgt, wid = c.shape[2], c.shape[3]
            fx, fy = (x[:, u] + 1) / 2 * (wid - 1), (x[:, v] + 1) / 2 * (hgt - 1)
            x0, y0 = np.floor(fx).astype(int), np.floor(fy).astype(int)
            x1, y1 = np.minimum(x0 + 1, wid - 1), np.minimum(y0 + 1, hgt - 1)
            ax, ay = (fx - x0)[None], (fy - y0)[None]
            p = c[pi]
            out.append(p[:, y0, x0] * (1 - ax) * (1 - ay) + p[:, y0, x1] * ax * (1 - ay)
                       + p[:, y1, x0] * (1 - ax) * ay + p[:, y1, x1] * ax * ay)
        feats = torch.from_numpy(np.concatenate(out, 0).T.reshape(n, -1).astype(np.float32))
        d = dec.heads["density"](feats) - 1.0
        return d, torch.tanh(dec.heads["vertex_offset"](feats)), torch.sigmoid(dec.heads["features"](feats))

    names = export_decoder(head, radius, (3, 40, 384, 384), args.out, args.opset, reference)
    print("decoder outputs:", names)

    # Config + tets round trip with a small synthetic grid.
    tmp = tempfile.mkdtemp()
    npz = os.path.join(tmp, "4_tets.npz")
    np.savez(npz, vertices=np.random.rand(10, 3), indices=np.random.randint(0, 10, (7, 4)))
    tets = convert_tets(npz, args.out)
    raw = np.fromfile(os.path.join(args.out, tets["file"]), dtype="<f4", count=30)
    assert np.allclose(raw.reshape(10, 3), np.load(npz)["vertices"].astype(np.float32))
    from types import SimpleNamespace as NS
    values = {"cond_image_size": 512, "radius": radius, "isosurface_threshold": 10.0, "isosurface_resolution": 160}
    cfg = NS(get=lambda k, d=None: values.get(k, d), **values)
    conf = write_config(args.out, cfg, head, [], names, (3, 40, 384, 384), tets)
    want = math.log(10.0) + 1.0
    assert abs(conf["density"]["threshold_logit"] - want) < 1e-9
    shutil.rmtree(tmp)
    print("self-test passed")


def main():
    global ATTN_BUDGET, FF_CHUNK, DECODER_CHUNK
    p = argparse.ArgumentParser()
    p.add_argument("--sf3d-src", help="folder of the official SF3D code (github.com/Stability-AI/stable-fast-3d)")
    p.add_argument("--weights", help="folder with config.yaml and model.safetensors")
    p.add_argument("--out", required=True)
    p.add_argument("--opset", type=int, default=17)
    p.add_argument("--tets", help="the official load/tets/<res>_tets.npz, to include as sf3d_tets_<res>.bin")
    p.add_argument("--chunk", type=int, default=DECODER_CHUNK, help="points per decoder call")
    p.add_argument("--attn-budget", type=int, default=ATTN_BUDGET)
    p.add_argument("--ff-chunk", type=int, default=FF_CHUNK)
    p.add_argument("--triplane-slices", type=int, default=4,
                   help="the triplane half of each block runs on this many token slices (NPU memory)")
    p.add_argument("--random-weights", action="store_true", help="smoke test without the gated weights")
    p.add_argument("--tiny", action="store_true", help="with --random-weights: a much smaller model")
    p.add_argument("--verify", action="store_true", help="compare every graph with PyTorch")
    p.add_argument("--self-test", action="store_true", help="test this file's own parts; no SF3D code needed")
    args = p.parse_args()
    ATTN_BUDGET, FF_CHUNK, DECODER_CHUNK = args.attn_budget, args.ff_chunk, args.chunk

    if args.self_test:
        self_test(args)
        return
    if not args.sf3d_src or not (args.weights or args.random_weights):
        p.error("--sf3d-src and one of --weights / --random-weights are required")
    real_export(args)


if __name__ == "__main__":
    main()
