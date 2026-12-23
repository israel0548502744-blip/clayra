"""Export Hunyuan3D-2mini (Tencent) to ONNX graphs the phone can run on the NPU. TEST ONLY.

LICENSE: the weights are under the Tencent Hunyuan 3D 2.0 Community License (not MIT/Apache):
no use in the EU, UK or South Korea, a separate licence above 1M monthly users, the licence
text and a Notice file must go with every copy, and the use restrictions must be passed on.
This conflicts with the project rule (permissive licences only), so the pack built from this
script is for an on-device feasibility test and must not ship in the app unless the owner
decides otherwise. The terms in short (read the license itself, hunyuan_LICENSE.txt in the pack):
  - territory: worldwide except the EU, UK and South Korea (use, copies and outputs alike);
  - every copy (the pack is a modified copy) needs the license text, a "Notice" file with the
    sentence given in section 3d, and notices that the files were changed;
  - the use restrictions (section 5 + Acceptable Use Policy) must be in the app's terms;
  - end users must be told who provides the service and that Tencent is not affiliated (3e);
  - outputs may not be used to improve other AI models (5b);
  - above 1M monthly active users a separate licence from Tencent is needed (section 4).

The model (config files of tencent/Hunyuan3D-2mini):
  image encoder  DINOv2-giant (40 layers, 1536 wide, SwiGLU), 518x518 -> 1370 tokens
  denoiser       0.6B flow-matching transformer, 1024 wide, 16 heads: 8 two-stream blocks
                 (latents and image tokens, joint attention) + 16 one-stream blocks; 512
                 latent tokens x 64 channels; no positional encoding; CFG with zero image
                 tokens (the "fast" / "turbo" variants embed the guidance strength instead)
  decoder        16 self-attention blocks over the 512 latents, then a cross-attention from
                 frequency-embedded points to an occupancy logit

Graphs (engine "hunyuan_mini"; every shape static, batch 1):
  hn_dino{i}     image [1,3,518,518] -> ... -> cond [1,1370,1536]   (split by layers)
  hn_dit{i}      denoiser split at block boundaries; part 0 also outputs `vec` (timestep
                 modulation vector) which every later part takes as input
  hn_vae_kv      latents [1,512,64] -> kv [1,512,1024]   (once; 1/scale_factor inside)
  hn_vae_query   kv, embedded points [1,Q,51] -> logits [1,Q,1]   (many times)

The query output is negated (positive = outside), the same convention as the TripoSG pack's
sg_vae_query, so the app's field code can treat both the same way.
Sin/cos embeddings (timestep, guidance, point frequencies) are computed by the app in fp32
and fed in, as for TripoSG. Everything the app needs goes into hn_config.json.

The model code is this project's own (hn_model.py); nothing from the Hunyuan3D-2 repository
is used.

  python export_hunyuan_mini.py --weights W --out out --parts config,dino0,dit0,vae
  python export_hunyuan_mini.py --weights W --out ref --parts "" --reference img.png --isnet isnet.onnx
  python export_hunyuan_mini.py --random-tiny --out /tmp/t --parts config,dino0,dit0,dit1,vae   # no weights
"""

import argparse
import json
import math
import os
import sys
import time

import numpy as np
import torch
from torch import nn

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import hn_model  # noqa: E402
# Generic helpers only (ONNX export with external data, ONNX-vs-PyTorch check, activation
# peaks, background removal); nothing TripoSG-specific is taken from there.
from export_triposg import activation_ranges, check, export, matte  # noqa: E402

ENGINE = "hunyuan_mini"
QUERY_CHUNK = int(os.environ.get("HN_QUERY_CHUNK", "16384"))
BOUNDS = 1.01                 # box_v of the original pipeline
GUIDANCE = 5.0                # default guidance_scale of the original pipeline
DEFAULT_STEPS = 30            # model card example (the last step of this schedule is a no-op)
BORDER_RATIO = 0.15
IMAGE_MEAN = [0.485, 0.456, 0.406]
IMAGE_STD = [0.229, 0.224, 0.225]
# Denoiser split: part boundaries in the flat block list (8 two-stream + 16 one-stream).
# Default parts: two-stream 0-3, 4-7, one-stream 0-7, 8-15 (~150M / ~126M params each,
# smaller than a TripoSG part, which loads on the S25 Ultra's NPU).
DIT_SPLIT = [int(x) for x in os.environ.get("HN_DIT_SPLIT", "4,8,16").split(",")]
DINO_LAYERS_PER_PART = int(os.environ.get("HN_DINO_LAYERS_PER_PART", "8"))


class Pipe:
    def __init__(self, den, dec, dino, cfg, vcfg, image_size):
        self.den, self.dec, self.dino, self.cfg, self.vcfg = den, dec, dino, cfg, vcfg
        self.image_size = image_size
        self.n_latents = int(cfg["vae"]["params"]["num_latents"])
        self.channels = int(den.config["in_channels"])
        self.scale_factor = float(vcfg.get("scale_factor", 1.0))
        self.cond_tokens = (image_size // 14) ** 2 + 1
        self.guidance_embed = den.guidance_in is not None
        # The latent set has no positional encoding, so its size is free; the turbo checkpoint
        # was distilled at 3072 (regular mini: 512). HN_LATENTS overrides it for experiments.
        if os.environ.get("HN_LATENTS"):
            self.n_latents = int(os.environ["HN_LATENTS"])
        self.scheduler = (cfg.get("scheduler") or {})
        self.consistency = "Consistency" in str(self.scheduler.get("target", ""))
        self.pcm_timesteps = int((self.scheduler.get("params") or {}).get("pcm_timesteps", 50))
        self.default_steps = 5 if self.consistency else DEFAULT_STEPS


def load_pipeline(weights, variant, vae_folder=None):
    den, dec, dino, cfg, vcfg = hn_model.load(weights, variant, vae_folder)
    size = int(cfg["conditioner"]["params"]["main_image_encoder"]["kwargs"].get("image_size", 518))
    # The turbo checkpoint asks for 1022 (5330 image tokens); its image encoder weights are the
    # regular mini's (same sha256), so HN_DINO_SIZE=518 lets it reuse the regular pack's hn_dino*.
    if os.environ.get("HN_DINO_SIZE"):
        size = int(os.environ["HN_DINO_SIZE"])
    return Pipe(den, dec, dino, cfg, vcfg, size)


# Published config of hunyuan3d-dit-v2-mini (config.yaml), for the weight-free full-size test.
MINI_CONFIG = {
    "model": {"params": dict(in_channels=64, context_in_dim=1536, hidden_size=1024, mlp_ratio=4.0, num_heads=16,
                             depth=8, depth_single_blocks=16, qkv_bias=True, guidance_embed=False)},
    "vae": {"params": dict(num_latents=512, embed_dim=64, num_freqs=8, include_pi=False, heads=16, width=1024,
                           num_decoder_layers=16, qkv_bias=False, qk_norm=True, scale_factor=1.0188137142395404)},
    "conditioner": {"params": {"main_image_encoder": {"kwargs": {"image_size": 518, "config": dict(
        hidden_size=1536, num_hidden_layers=40, num_attention_heads=24, mlp_ratio=4, image_size=518, patch_size=14,
        use_swiglu_ffn=True, layerscale_value=1.0, qkv_bias=True, layer_norm_eps=1e-6)}}}},
}


def random_full_pipeline():
    """Random weights at the real size (no download): for size and NPU-compile tests only.
    The image encoder is shrunk to 2 layers to save memory (its layers are standard DINOv2)."""
    import copy
    from transformers import Dinov2Config, Dinov2Model
    cfg = copy.deepcopy(MINI_CONFIG)
    torch.manual_seed(0)
    den = hn_model.Denoiser(cfg["model"]["params"])
    dec = hn_model.ShapeDecoder(cfg["vae"]["params"])
    dcfg = dict(cfg["conditioner"]["params"]["main_image_encoder"]["kwargs"]["config"], num_hidden_layers=2)
    dino = Dinov2Model(Dinov2Config(**dcfg))
    for m in (den, dec, dino):
        m.float().eval().requires_grad_(False)
    return Pipe(den, dec, dino, cfg, cfg["vae"]["params"], 518)


def tiny_pipeline():
    """Random weights at a tiny size with the real structure, for testing the export locally."""
    from transformers import Dinov2Config, Dinov2Model
    cfg = {
        "model": {"params": dict(in_channels=8, context_in_dim=48, hidden_size=64, mlp_ratio=4.0, num_heads=4,
                                 depth=2, depth_single_blocks=3, qkv_bias=True, guidance_embed=False)},
        "vae": {"params": dict(num_latents=16, embed_dim=8, num_freqs=8, include_pi=False, heads=4, width=64,
                               num_decoder_layers=2, qkv_bias=False, qk_norm=True, scale_factor=1.0188)},
        "conditioner": {"params": {"main_image_encoder": {"kwargs": {"image_size": 56, "config": dict(
            hidden_size=48, num_hidden_layers=4, num_attention_heads=4, mlp_ratio=4, image_size=56, patch_size=14,
            use_swiglu_ffn=True, layerscale_value=1.0, qkv_bias=True, layer_norm_eps=1e-6)}}}},
        "scheduler": {"target": "FlowMatchEulerDiscreteScheduler", "params": {"num_train_timesteps": 1000}},
    }
    torch.manual_seed(0)
    den = hn_model.Denoiser(cfg["model"]["params"])
    dec = hn_model.ShapeDecoder(cfg["vae"]["params"])
    dino = Dinov2Model(Dinov2Config(**cfg["conditioner"]["params"]["main_image_encoder"]["kwargs"]["config"]))
    with torch.no_grad():  # non-trivial norm gains and modulation, so mistakes show up
        for m in (den, dec):
            for n, p in m.named_parameters():
                if n.endswith(("scale", "norm.weight", "ln_1.weight", "ln_2.weight", "ln_3.weight")):
                    p.copy_(1 + 0.3 * torch.randn_like(p))
    for m in (den, dec, dino):
        m.float().eval().requires_grad_(False)
    return Pipe(den, dec, dino, cfg, cfg["vae"]["params"], 56)


# ---------------------------------------------------------------------------- embeddings (app side)

def time_sin(t, dim=hn_model.TIME_DIM, factor=hn_model.TIME_FACTOR, max_period=hn_model.TIME_MAX_PERIOD):
    """What the app computes in fp32 for the `temb` / `gemb` inputs: [cos, sin] of factor*t."""
    half = dim // 2
    freqs = np.exp(-math.log(max_period) * np.arange(half, dtype=np.float64) / half)
    a = factor * np.asarray(t, dtype=np.float64)[:, None] * freqs[None]
    return np.concatenate([np.cos(a), np.sin(a)], 1).astype(np.float32)


def point_embed(xyz, num_freqs=8):
    """[x, sin(f x), cos(f x)], f = 2^k, grouped per coordinate (same as TripoSG's)."""
    f = 2.0 ** np.arange(num_freqs, dtype=np.float64)
    x = np.asarray(xyz, dtype=np.float64)
    e = (x[..., None] * f).reshape(*x.shape[:-1], -1)
    return np.concatenate([x, np.sin(e), np.cos(e)], -1).astype(np.float32)


def sigmas_for(steps, pipe=None):
    """Time grid of the original sampler (0 = noise, 1 = shape); update x += (s[i+1] - s[i]) * v.

    Regular / fast: linspace(0, 1, steps) then 1, so the last step (1 -> 1) does nothing and the
    app skips it: steps-1 denoiser calls.
    Turbo (ConsistencyFlowMatchEulerDiscreteScheduler, step distilled): a grid of pcm_timesteps
    points taken from linspace(0, 1, 1000), every one of the `steps` steps is used, then 1.
    5 steps, pcm 100: 0, 199/999, 399/999, 599/999, 799/999, 1 -> 5 denoiser calls."""
    if pipe is not None and pipe.consistency:
        n_train, pcm = 1000, pipe.pcm_timesteps
        grid = np.linspace(0, 1, n_train)
        ratio = n_train // pcm
        euler = np.asarray([0] + list((np.arange(1, pcm) * ratio).round().astype(np.int64) - 1))
        idx = np.floor(np.linspace(0, pcm, num=steps, endpoint=False)).astype(np.int64)
        return np.append(grid[euler][idx].astype(np.float32).astype(np.float64), 1.0)
    return np.append(np.linspace(0.0, 1.0, steps), 1.0)


def denoise_steps(sig):
    """Indices i whose update (sig[i] -> sig[i+1]) changes the latents."""
    return [i for i in range(len(sig) - 1) if sig[i + 1] != sig[i]]


# ---------------------------------------------------------------------------- graph wrappers

class DinoPart(nn.Module):
    def __init__(self, dino, lo, hi):
        super().__init__()
        self.dino, self.lo, self.hi = dino, lo, hi
        self.last = len(dino.encoder.layer) - 1

    def embed(self, x):
        """Patch + class token + position embeddings. At the trained size the position table is
        added as is; transformers' own path always interpolates it while tracing (a Resize op)."""
        e = self.dino.embeddings
        p = e.patch_embeddings(x)
        if p.shape[1] + 1 != e.position_embeddings.shape[1]:
            return e(x)
        return torch.cat([e.cls_token.expand(x.shape[0], -1, -1), p], 1) + e.position_embeddings

    def forward(self, x):
        if self.lo == 0:
            x = self.embed(x)
        for layer in self.dino.encoder.layer[self.lo:self.hi + 1]:
            x = layer(x)
            x = x[0] if isinstance(x, tuple) else x
        if self.hi == self.last:
            x = self.dino.layernorm(x)
        return x

    def input_names(self):
        return ["image"] if self.lo == 0 else ["hidden_in"]

    def output_names(self):
        return ["cond"] if self.hi == self.last else ["hidden"]


def dino_parts(pipe):
    n = len(pipe.dino.encoder.layer)
    per = min(DINO_LAYERS_PER_PART, n)
    return [(i, min(i + per - 1, n - 1)) for i in range(0, n, per)]


def dit_ranges(pipe):
    n = pipe.den.n_blocks
    cuts = [0] + [c for c in DIT_SPLIT if 0 < c < n] + [n]
    return [(cuts[i], cuts[i + 1] - 1) for i in range(len(cuts) - 1)]


class DitPart(nn.Module):
    """Blocks lo..hi of the flat list. Between parts the state is (img, txt) while inside the
    two-stream blocks and the joined x = [txt, img] after them; `vec` comes from part 0."""

    def __init__(self, pipe, lo, hi):
        super().__init__()
        self.den, self.lo, self.hi = pipe.den, lo, hi
        self.nd = len(pipe.den.double_blocks)
        self.n = pipe.den.n_blocks
        self.n_latents = pipe.n_latents
        self.gemb = pipe.guidance_embed

    def _state_names(self, after):
        """Names of the state after block `after` (-1 = before any block)."""
        return ["img", "txt"] if after <= self.nd - 1 else ["x"]

    def input_names(self):
        if self.lo == 0:
            return ["latents", "temb"] + (["gemb"] if self.gemb else []) + ["cond"]
        return [f"{s}_in" for s in self._state_names(self.lo - 1)] + ["vec"]

    def output_names(self):
        if self.hi == self.n - 1:
            return ["velocity"]
        return self._state_names(self.hi) + (["vec"] if self.lo == 0 else [])

    def forward(self, *inputs):
        d = self.den
        if self.lo == 0:
            if self.gemb:
                lat, temb, gemb, cond = inputs
            else:
                (lat, temb, cond), gemb = inputs, None
            img, txt, vec = d.embed(lat, temb, cond, gemb)
            state = (img, txt)
        else:
            *st, vec = inputs
            state = tuple(st) if len(st) == 2 else st[0]
        for i in range(self.lo, self.hi + 1):
            state = d.block(i, state, vec)
        if self.hi == self.n - 1:
            return d.head(state, vec, self.n_latents)
        out = list(state) if isinstance(state, tuple) else [state]
        return tuple(out + ([vec] if self.lo == 0 else []))


class VaeKv(nn.Module):
    def __init__(self, pipe):
        super().__init__()
        self.dec, self.inv = pipe.dec, 1.0 / pipe.scale_factor

    def forward(self, latents):
        return self.dec.kv(latents * self.inv)


class VaeQuery(nn.Module):
    def __init__(self, pipe):
        super().__init__()
        self.dec = pipe.dec

    def forward(self, kv, points):
        return -self.dec.query(kv, points)


# ---------------------------------------------------------------------------- config

def write_config(pipe, out, variant=""):
    """hn_config.json. Keys shared with sg_config.json (TripoSG) keep their names and meaning
    where the meaning is the same; the rest is new and described in place."""
    den = pipe.den.config
    dparts = [DinoPart(pipe.dino, lo, hi) for lo, hi in dino_parts(pipe)]
    tparts = [DitPart(pipe, lo, hi) for lo, hi in dit_ranges(pipe)]
    cfg = {
        "engine": ENGINE,
        "model": "Hunyuan3D-2mini" + (f" ({variant})" if variant else ""),
        "license": "Tencent Hunyuan 3D 2.0 Community License (NOT permissive; test only)",
        "license_territory_excludes": ["EU", "UK", "KR"],
        "graphs": [f"hn_dino{i}" for i in range(len(dparts))] + [f"hn_dit{i}" for i in range(len(tparts))]
                  + ["hn_vae_kv", "hn_vae_query"],
        "tokens": pipe.n_latents,
        # Where the hn_dino* graphs come from when this pack has none of its own (same weights).
        "dino_pack": os.environ.get("HN_DINO_FROM") or None,
        "latent_channels": pipe.channels,
        "width": int(den["hidden_size"]),
        "cond_tokens": pipe.cond_tokens,
        "cond_dim": int(den["context_in_dim"]),
        "batch": 1,
        # cfg: two denoiser calls per step, v = v_uncond + scale * (v_cond - v_uncond), the
        # unconditional branch with cond = zeros. embedded: one call, the scale goes in as gemb.
        "guidance_mode": "embedded" if pipe.guidance_embed else "cfg",
        "guidance_scale": GUIDANCE,
        "default_steps": pipe.default_steps,
        "scheduler": {
            "class": ("ConsistencyFlowMatchEuler (step distilled), " if pipe.consistency else "FlowMatchEuler, ")
                     + "time 0 = noise -> 1 = shape (opposite of TripoSG)",
            "kind": "consistency" if pipe.consistency else "linear",
            # The app (SgEngine) reads the time direction from this; without it, it guesses from the
            # "sigmas" text, which only works for the linspace schedule.
            "ascending": True,
            "sigmas": ("grid of pcm_timesteps points of linspace(0, 1, 1000), see sigma_list" if pipe.consistency
                       else "linspace(0, 1, steps) followed by 1.0"),
            # The exact list for default_steps; with it the app needs no formula. Every step i with
            # sigma[i+1] != sigma[i] is one denoiser call.
            "sigma_list": [float(x) for x in sigmas_for(pipe.default_steps, pipe)],
            "pcm_timesteps": pipe.pcm_timesteps if pipe.consistency else None,
            "update": "latents += (sigma[i+1] - sigma[i]) * velocity",
            "skip_last_step": not pipe.consistency,
            "init": "standard normal latents [1, tokens, latent_channels]",
            "shift": 1.0,
        },
        "time_embedding": {"inputs": ["temb"] + (["gemb"] if pipe.guidance_embed else []),
                           "dim": hn_model.TIME_DIM, "factor": hn_model.TIME_FACTOR, "order": "cos, sin",
                           "max_period": hn_model.TIME_MAX_PERIOD,
                           "of": "temb: sigma of the step; gemb: guidance_scale; both multiplied by factor"},
        "dino": {"resize_shortest": pipe.image_size, "crop": pipe.image_size, "do_center_crop": True,
                 "rescale": 1.0 / 255, "mean": IMAGE_MEAN, "std": IMAGE_STD},
        "preprocess": {"border_ratio": BORDER_RATIO, "background": [1.0, 1.0, 1.0],
                       "note": "object's longer side = (1 - border_ratio) of a white square, then resized"},
        "dino_parts": [{"file": f"hn_dino{i}", "layers": [p.lo, p.hi], "inputs": p.input_names(),
                        "outputs": p.output_names()} for i, p in enumerate(dparts)],
        "dit_parts": [{"file": f"hn_dit{i}", "blocks": [p.lo, p.hi], "inputs": p.input_names(),
                       "outputs": p.output_names()} for i, p in enumerate(tparts)],
        "dit_parts_note": "part 0 outputs vec; every later part takes it as input 'vec'. "
                          "An output named n feeds the next part's input n + '_in'.",
        "vae": {"kv": "hn_vae_kv", "query": "hn_vae_query", "query_chunk": QUERY_CHUNK,
                "embed_freqs": int(pipe.vcfg["num_freqs"]), "width": int(pipe.dec.post_kl.out_features),
                "bounds": BOUNDS, "octree_resolution": 384, "scale_factor_inside_kv": pipe.scale_factor,
                "output": "negated occupancy logit (positive = outside), same as TripoSG sg_vae_query"},
    }
    with open(os.path.join(out, "hn_config.json"), "w") as f:
        json.dump(cfg, f, indent=1)
    print(json.dumps(cfg, indent=1), flush=True)
    return cfg


# ---------------------------------------------------------------------------- inputs + checks

def cond_like(pipe, rng):
    c = pipe.den.config["context_in_dim"]
    return torch.from_numpy(rng.standard_normal((1, pipe.cond_tokens, c)).astype(np.float32))


def head_inputs(pipe, rng, t=0.3):
    lat = torch.from_numpy(rng.standard_normal((1, pipe.n_latents, pipe.channels)).astype(np.float32))
    x = [lat, torch.from_numpy(time_sin([t]))]
    if pipe.guidance_embed:
        x.append(torch.from_numpy(time_sin([GUIDANCE])))
    return x + [cond_like(pipe, rng)]


def run_chain(parts, head, stop=None):
    """Runs the parts in order. With [stop], returns the inputs of that part."""
    args, vec = list(head), None
    for j, p in enumerate(parts):
        if j == stop:
            return args
        with torch.no_grad():
            y = p(*args)
        if p.hi == p.n - 1:
            return y
        y = list(y)
        if p.lo == 0:
            vec = y.pop()
        args = y + [vec]


def dit_inputs(pipe, idx, rng):
    parts = [DitPart(pipe, lo, hi) for lo, hi in dit_ranges(pipe)]
    return run_chain(parts, head_inputs(pipe, rng), stop=idx)


def verify(pipe, rng):
    t = torch.tensor([0.0, 0.37, 1.0])
    err = float(np.abs(hn_model.time_embedding(t).numpy() - time_sin(t.numpy())).max())
    print(f"check app-side time embedding: max abs diff {err:.2e}", flush=True)
    if err > 1e-4:
        raise SystemExit("time embedding mismatch")
    x = head_inputs(pipe, rng)
    with torch.no_grad():
        g = torch.tensor([GUIDANCE]) if pipe.guidance_embed else None
        ref = pipe.den(x[0], torch.tensor([0.3]), x[-1], g)
        got = run_chain([DitPart(pipe, lo, hi) for lo, hi in dit_ranges(pipe)], x)
    err = float((got - ref).abs().max() / ref.abs().max())
    print(f"check split denoiser vs whole: max relative error {err:.2e}", flush=True)
    if err > 1e-4:
        raise SystemExit("denoiser split mismatch")
    img = torch.randn(1, 3, pipe.image_size, pipe.image_size)
    with torch.no_grad():
        ref = pipe.dino(img).last_hidden_state
        h = img
        for lo, hi in dino_parts(pipe):
            h = DinoPart(pipe.dino, lo, hi)(h)
    err = float((h - ref).abs().max() / ref.abs().max())
    print(f"check split image encoder vs whole: max relative error {err:.2e}, tokens {ref.shape[1]}", flush=True)
    if err > 1e-4 or ref.shape[1] != pipe.cond_tokens:
        raise SystemExit("image encoder split mismatch")


# ---------------------------------------------------------------------------- parts

def export_dino(pipe, i, out):
    lo, hi = dino_parts(pipe)[i]
    x = torch.randn(1, 3, pipe.image_size, pipe.image_size)
    for a, b in dino_parts(pipe)[:i]:
        with torch.no_grad():
            x = DinoPart(pipe.dino, a, b)(x)
    m = DinoPart(pipe.dino, lo, hi)
    with torch.no_grad():
        y = m(x)
    peak = activation_ranges(m, lambda: m(x))
    print(f"  dino{i}: peak activation {peak:.0f} (fp16 max 65504)", flush=True)
    p = os.path.join(out, f"hn_dino{i}.onnx")
    export(m, [x], m.input_names(), m.output_names(), p)
    check(p, [x], m.input_names(), [y], f"dino{i}")


def export_dit(pipe, i, out, rng):
    lo, hi = dit_ranges(pipe)[i]
    m = DitPart(pipe, lo, hi)
    x = dit_inputs(pipe, i, rng)
    with torch.no_grad():
        y = m(*x)
    y = list(y) if isinstance(y, tuple) else [y]
    peak = activation_ranges(m, lambda: m(*x))
    print(f"  dit{i} (blocks {lo}-{hi}): peak activation {peak:.0f} (fp16 max 65504)", flush=True)
    p = os.path.join(out, f"hn_dit{i}.onnx")
    export(m, x, m.input_names(), m.output_names(), p)
    check(p, x, m.input_names(), y, f"dit{i}")


def export_vae(pipe, out, rng):
    lat = torch.from_numpy(rng.standard_normal((1, pipe.n_latents, pipe.channels)).astype(np.float32))
    kv_m = VaeKv(pipe)
    with torch.no_grad():
        kv = kv_m(lat)
    activation_ranges(kv_m, lambda: kv_m(lat))
    p = os.path.join(out, "hn_vae_kv.onnx")
    export(kv_m, [lat], ["latents"], ["kv"], p)
    check(p, [lat], ["latents"], [kv], "vae_kv")

    pts = rng.uniform(-BOUNDS, BOUNDS, (1, QUERY_CHUNK, 3))
    emb = torch.from_numpy(point_embed(pts, pipe.vcfg["num_freqs"]))
    q_m = VaeQuery(pipe)
    with torch.no_grad():
        ref = -pipe.dec(lat / pipe.scale_factor, torch.from_numpy(pts.astype(np.float32)))
        got = q_m(kv, emb)
    err = float((got - ref).abs().max())
    print(f"check app-side point embedding vs torch decoder: max abs diff {err:.2e}", flush=True)
    if err > 1e-3:
        raise SystemExit("point embedding mismatch")
    activation_ranges(q_m, lambda: q_m(kv, emb))
    p = os.path.join(out, "hn_vae_query.onnx")
    export(q_m, [kv, emb], ["kv", "points"], ["logits"], p)
    check(p, [kv, emb], ["kv", "points"], [got], "vae_query")


# ---------------------------------------------------------------------------- CPU reference

def preprocess(path, size, isnet=None):
    """Crop to the object, scale it to (1 - border) of a white square, resize to the encoder size."""
    from PIL import Image
    im = Image.open(path).convert("RGBA")
    if np.asarray(im)[..., 3].min() == 255:
        if not isnet:
            raise SystemExit("opaque reference image: pass --isnet for background removal")
        im = matte(im, isnet)
    a = np.asarray(im)[..., 3]
    ys, xs = np.nonzero(a > 127)
    rgb = np.asarray(im)[..., :3].astype(np.float32) / 255
    al = a.astype(np.float32)[..., None] / 255
    img = (rgb * al + (1 - al))[ys.min():ys.max() + 1, xs.min():xs.max() + 1]
    h, w = img.shape[:2]
    side = int(round(max(h, w) / (1 - BORDER_RATIO)))
    canvas = np.ones((side, side, 3), np.float32)
    y0, x0 = (side - h) // 2, (side - w) // 2
    canvas[y0:y0 + h, x0:x0 + w] = img
    return Image.fromarray((canvas * 255).astype(np.uint8)).resize((size, size), Image.BICUBIC)


def encode(pipe, image, isnet=None):
    img = preprocess(image, pipe.image_size, isnet)
    x = (np.asarray(img, np.float32) / 255 - IMAGE_MEAN) / IMAGE_STD
    x = torch.from_numpy(x.transpose(2, 0, 1)[None].astype(np.float32))
    with torch.no_grad():
        return pipe.dino(x).last_hidden_state, img


TIMES = {}


def tick(key, t0):
    TIMES.setdefault(key, []).append(time.time() - t0)


def sample(pipe, cond, steps, seed=0, guidance=GUIDANCE, parts=None, log=True):
    """The app's sampling loop on the CPU (batch 1, the two guidance branches one after the other)."""
    parts = parts or [DitPart(pipe, lo, hi) for lo, hi in dit_ranges(pipe)]
    sig = sigmas_for(steps, pipe)
    lat = torch.from_numpy(np.random.default_rng(seed).standard_normal((1, pipe.n_latents, pipe.channels)).astype(np.float32))
    zeros = torch.zeros_like(cond)
    t0 = time.time()
    run = denoise_steps(sig)
    for n, i in enumerate(run):
        temb = torch.from_numpy(time_sin([sig[i]]))
        g = [torch.from_numpy(time_sin([guidance]))] if pipe.guidance_embed else []
        tc = time.time()
        v = run_chain(parts, [lat, temb, *g, cond])
        tick("dit_call", tc)
        if not pipe.guidance_embed:
            tc = time.time()
            vu = run_chain(parts, [lat, temb, zeros])
            tick("dit_call", tc)
            v = vu + guidance * (v - vu)
        lat = lat + float(sig[i + 1] - sig[i]) * v
        if log:
            print(f"step {n + 1}/{len(run)} sigma {sig[i]:.4f}->{sig[i + 1]:.4f} {time.time() - t0:.0f}s", flush=True)
    return lat


def extract(query, res0=64, levels=2):
    """Coarse grid, then refine only near the surface (as the app does). Returns the grid and its size."""
    from scipy.ndimage import binary_dilation, zoom

    def grid(r):
        return np.linspace(-BOUNDS, BOUNDS, r + 1, dtype=np.float32)
    r = res0
    g = grid(r)
    vals = query(np.stack(np.meshgrid(g, g, g, indexing="ij"), -1).reshape(-1, 3)).reshape(r + 1, r + 1, r + 1)
    for _ in range(levels):
        s = vals > 0
        near = np.abs(vals) < 0.95
        for ax in range(3):
            for d in (1, -1):
                near |= s != np.roll(s, d, ax)
        near = binary_dilation(near, iterations=1)
        fine = zoom(vals, (2 * r + 1) / (r + 1), order=1)
        mask = binary_dilation(zoom(near.astype(np.uint8), (2 * r + 1) / (r + 1), order=0).astype(bool), iterations=1)
        r *= 2
        fine[mask] = query(grid(r)[np.argwhere(mask)])
        vals = fine
    return vals, r


def reference(pipe, image, steps, out, isnet=None, seed=0):
    from skimage import measure
    import trimesh
    TIMES.clear()
    tc = time.time()
    cond, img = encode(pipe, image, isnet)
    tick("dino", tc)
    img.save(os.path.join(out, "reference_input.png"))
    lat = sample(pipe, cond, steps, seed)
    tc = time.time()
    with torch.no_grad():
        kv = VaeKv(pipe)(lat)
    tick("vae_kv", tc)
    q = VaeQuery(pipe)
    counted = [0]

    def query(p):
        res = []
        for s in range(0, len(p), QUERY_CHUNK):
            e = torch.from_numpy(point_embed(p[None, s:s + QUERY_CHUNK], pipe.vcfg["num_freqs"]))
            tc = time.time()
            with torch.no_grad():
                res.append(q(kv, e)[0, :, 0].numpy())
            tick("query_chunk", tc)
            counted[0] += 1
        return np.concatenate(res)

    vals, r = extract(query)
    summary = {k: {"calls": len(v), "total_s": round(sum(v), 2), "each_s": round(sum(v) / len(v), 3)}
               for k, v in TIMES.items()}
    summary["query_chunk_points"] = QUERY_CHUNK
    summary["latents"] = pipe.n_latents
    summary["steps"] = steps
    print("CPU timing:", json.dumps(summary), flush=True)
    with open(os.path.join(out, "timing.json"), "w") as f:
        json.dump(summary, f, indent=1)
    inside = float((vals < 0).mean())
    print(f"grid {r + 1}^3, inside fraction {inside:.3f}", flush=True)
    v, f, _, _ = measure.marching_cubes(-vals, 0.0)   # positive inside for marching cubes
    v = v / r * 2 * BOUNDS - BOUNDS
    trimesh.Trimesh(v, f).export(os.path.join(out, "reference.glb"))
    np.save(os.path.join(out, "reference_latents.npy"), lat.numpy())
    print(f"reference mesh: {len(v)} vertices, {len(f)} faces", flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--weights")
    ap.add_argument("--variant", default="hunyuan3d-dit-v2-mini",
                    help="sub-folder: hunyuan3d-dit-v2-mini, -fast (guidance distilled) or -turbo")
    ap.add_argument("--vae", default="", help="decoder sub-folder (e.g. hunyuan3d-vae-v2-mini-turbo); "
                                              "default: the decoder inside the DiT checkpoint")
    ap.add_argument("--random-tiny", action="store_true", help="tiny random model, no weights (local test)")
    ap.add_argument("--random-full", action="store_true", help="real-size random model, no weights (size test)")
    ap.add_argument("--out", required=True)
    ap.add_argument("--parts", default="config")
    ap.add_argument("--reference")
    ap.add_argument("--steps", type=int, default=0, help="0 = the variant's default (30, turbo 5)")
    ap.add_argument("--isnet")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    torch.manual_seed(0)
    rng = np.random.default_rng(0)
    if a.random_tiny or a.random_full:
        pipe = tiny_pipeline() if a.random_tiny else random_full_pipeline()
    else:
        pipe = load_pipeline(a.weights, a.variant, a.vae or None)
    print({k: round(sum(p.numel() for p in m.parameters()) / 1e6, 1) for k, m in
           [("dit", pipe.den), ("vae_decoder", pipe.dec), ("dino", pipe.dino)]}, "M params", flush=True)
    for part in filter(None, a.parts.split(",")):
        if part == "config":
            verify(pipe, rng)
            write_config(pipe, a.out, "" if a.random_tiny or a.random_full else a.variant)
        elif part.startswith("dino"):
            export_dino(pipe, int(part[4:]), a.out)
        elif part == "vae":
            export_vae(pipe, a.out, rng)
        elif part.startswith("dit"):
            export_dit(pipe, int(part[3:]), a.out, rng)
        else:
            raise SystemExit(f"unknown part {part}")
    if a.reference:
        reference(pipe, a.reference, a.steps or pipe.default_steps, a.out, a.isnet)


if __name__ == "__main__":
    main()
