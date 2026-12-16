"""Hunyuan3D-2mini shape model (denoiser + occupancy decoder), written for this project.

Loads the published Hunyuan3D-2mini weights without the original repository's code (that
code is under the Tencent Hunyuan 3D 2.0 Community License, like the weights). Only what the
NPU export needs is here. The structure is read from the published config files and the
paper (arXiv 2501.12202):

  denoiser   a two-stream / one-stream flow-matching transformer: the latent tokens and the
             image tokens each get their own weights in the first `depth` blocks (joint
             attention over both), then share weights in `depth_single_blocks` blocks
             (attention and MLP in parallel). Every block is modulated (shift, scale, gate)
             from one vector made of the timestep (and, for distilled variants, the guidance
             strength). No positional encoding: the latent set is unordered.
  decoder    16 self-attention blocks over the latent set, then one cross-attention from
             frequency-embedded query points to an occupancy logit (positive = inside).

Weight names match the checkpoint files so they load directly with load_state_dict.
"""
import math
import os

import torch
import torch.nn.functional as F
from torch import nn


# ---------------------------------------------------------------------------- small pieces

def gelu_tanh(x):
    return F.gelu(x, approximate="tanh")


class Rms(nn.Module):
    """RMS norm over the last axis with a learned gain (named `scale` in the checkpoint)."""

    def __init__(self, dim, eps=1e-6):
        super().__init__()
        self.eps = eps
        self.scale = nn.Parameter(torch.ones(dim))

    def forward(self, x):
        return x * torch.rsqrt(x.pow(2).mean(-1, keepdim=True) + self.eps) * self.scale


class QkNorm(nn.Module):
    def __init__(self, dim):
        super().__init__()
        self.query_norm = Rms(dim)
        self.key_norm = Rms(dim)


def plain_norm(x, eps=1e-6):
    """LayerNorm without learned parameters."""
    return F.layer_norm(x, x.shape[-1:], eps=eps)


def split_qkv(qkv, heads):
    """[B, L, 3*H*D] laid out as (q | k | v), each head-major -> three [B, H, L, D]."""
    b, n, c = qkv.shape
    d = c // (3 * heads)
    q, k, v = qkv.view(b, n, 3, heads, d).permute(2, 0, 3, 1, 4).unbind(0)
    return q, k, v


def merge_heads(y):
    b, h, n, d = y.shape
    return y.transpose(1, 2).reshape(b, n, h * d)


class Mod(nn.Module):
    """vec -> n chunks of [B, 1, W] (shift, scale, gate, ...)."""

    def __init__(self, dim, n):
        super().__init__()
        self.n = n
        self.lin = nn.Linear(dim, n * dim)

    def forward(self, vec):
        return self.lin(F.silu(vec))[:, None].chunk(self.n, -1)


class StreamAttn(nn.Module):
    def __init__(self, dim, heads, bias):
        super().__init__()
        self.qkv = nn.Linear(dim, 3 * dim, bias=bias)
        self.norm = QkNorm(dim // heads)
        self.proj = nn.Linear(dim, dim)


def mlp(dim, ratio):
    hidden = int(dim * ratio)
    return nn.Sequential(nn.Linear(dim, hidden), nn.GELU(approximate="tanh"), nn.Linear(hidden, dim))


class TwoStreamBlock(nn.Module):
    """Latent stream (`img`) and image-token stream (`txt`), joint attention [txt, img]."""

    def __init__(self, dim, heads, ratio, bias):
        super().__init__()
        self.heads = heads
        for s in ("img", "txt"):
            setattr(self, f"{s}_mod", Mod(dim, 6))
            setattr(self, f"{s}_attn", StreamAttn(dim, heads, bias))
            setattr(self, f"{s}_mlp", mlp(dim, ratio))

    def _qkv(self, x, mod, attn):
        shift, scale = mod[0], mod[1]
        q, k, v = split_qkv(attn.qkv((1 + scale) * plain_norm(x) + shift), self.heads)
        return attn.norm.query_norm(q), attn.norm.key_norm(k), v

    def forward(self, img, txt, vec):
        mi, mt = self.img_mod(vec), self.txt_mod(vec)
        qi, ki, vi = self._qkv(img, mi, self.img_attn)
        qt, kt, vt = self._qkv(txt, mt, self.txt_attn)
        y = merge_heads(F.scaled_dot_product_attention(torch.cat([qt, qi], 2), torch.cat([kt, ki], 2),
                                                       torch.cat([vt, vi], 2)))
        n = txt.shape[1]
        out = []
        for x, m, a, f, y_s in ((img, mi, self.img_attn, self.img_mlp, y[:, n:]),
                                (txt, mt, self.txt_attn, self.txt_mlp, y[:, :n])):
            x = x + m[2] * a.proj(y_s)
            x = x + m[5] * f((1 + m[4]) * plain_norm(x) + m[3])
            out.append(x)
        return out[0], out[1]


class OneStreamBlock(nn.Module):
    """Shared weights for all tokens; attention and MLP from one input projection."""

    def __init__(self, dim, heads, ratio):
        super().__init__()
        self.heads, self.dim = heads, dim
        self.hidden = int(dim * ratio)
        self.linear1 = nn.Linear(dim, 3 * dim + self.hidden)
        self.linear2 = nn.Linear(dim + self.hidden, dim)
        self.norm = QkNorm(dim // heads)
        self.modulation = Mod(dim, 3)

    def forward(self, x, vec):
        shift, scale, gate = self.modulation(vec)
        h = self.linear1((1 + scale) * plain_norm(x) + shift)
        qkv, m = h[..., :3 * self.dim], h[..., 3 * self.dim:]
        q, k, v = split_qkv(qkv, self.heads)
        y = merge_heads(F.scaled_dot_product_attention(self.norm.query_norm(q), self.norm.key_norm(k), v))
        return x + gate * self.linear2(torch.cat([y, gelu_tanh(m)], -1))


class Embedder(nn.Module):
    def __init__(self, n_in, dim):
        super().__init__()
        self.in_layer = nn.Linear(n_in, dim)
        self.out_layer = nn.Linear(dim, dim)

    def forward(self, x):
        return self.out_layer(F.silu(self.in_layer(x)))


class FinalLayer(nn.Module):
    def __init__(self, dim, out):
        super().__init__()
        self.linear = nn.Linear(dim, out)
        self.adaLN_modulation = nn.Sequential(nn.SiLU(), nn.Linear(dim, 2 * dim))

    def forward(self, x, vec):
        shift, scale = self.adaLN_modulation(vec)[:, None].chunk(2, -1)
        return self.linear((1 + scale) * plain_norm(x) + shift)


# ---------------------------------------------------------------------------- denoiser

TIME_DIM = 256
TIME_FACTOR = 1000.0
# The original calls timestep_embedding(t, 256, self.time_factor), which passes time_factor (1000)
# as the third argument, max_period, while time_factor keeps its default of 1000. The weights
# were trained that way, so the frequencies are 1000^(-i/half), not the usual 10000^(-i/half).
# Found by the block-by-block check against the original code (convert/hn_layer_check.py).
TIME_MAX_PERIOD = 1000.0


def time_embedding(t, dim=TIME_DIM, factor=TIME_FACTOR, max_period=TIME_MAX_PERIOD):
    """Sinusoidal embedding of factor*t: [cos, sin] halves, frequencies max_period^(-i/half)."""
    half = dim // 2
    f = torch.exp(-math.log(max_period) * torch.arange(half, dtype=torch.float32) / half)
    a = (factor * t.float())[:, None] * f[None]
    return torch.cat([torch.cos(a), torch.sin(a)], -1)


class Denoiser(nn.Module):
    """Predicts the flow velocity for latents [B, N, C] at time t in [0, 1] (0 = noise)."""

    def __init__(self, cfg):
        super().__init__()
        self.config = cfg
        w, heads, ratio = cfg["hidden_size"], cfg["num_heads"], cfg["mlp_ratio"]
        self.latent_in = nn.Linear(cfg["in_channels"], w)
        self.time_in = Embedder(TIME_DIM, w)
        self.cond_in = nn.Linear(cfg["context_in_dim"], w)
        self.guidance_in = Embedder(TIME_DIM, w) if cfg.get("guidance_embed") else None
        self.double_blocks = nn.ModuleList([TwoStreamBlock(w, heads, ratio, cfg.get("qkv_bias", True))
                                            for _ in range(cfg["depth"])])
        self.single_blocks = nn.ModuleList([OneStreamBlock(w, heads, ratio) for _ in range(cfg["depth_single_blocks"])])
        self.final_layer = FinalLayer(w, cfg["in_channels"])

    # The export splits the network into parts at block boundaries; these three pieces are
    # what the parts are made of.
    def embed(self, latents, temb, cond, gemb=None):
        vec = self.time_in(temb)
        if self.guidance_in is not None:
            vec = vec + self.guidance_in(gemb)
        return self.latent_in(latents), self.cond_in(cond), vec

    def block(self, i, state, vec):
        """Block i of the flat list (two-stream first). state = (img, txt) or the joined x."""
        nd = len(self.double_blocks)
        if i < nd:
            return self.double_blocks[i](state[0], state[1], vec)
        if isinstance(state, tuple):
            state = torch.cat([state[1], state[0]], 1)
        return self.single_blocks[i - nd](state, vec)

    def head(self, x, vec, n_latents):
        return self.final_layer(x[:, -n_latents:], vec)

    @property
    def n_blocks(self):
        return len(self.double_blocks) + len(self.single_blocks)

    def forward(self, latents, t, cond, guidance=None):
        gemb = time_embedding(guidance) if guidance is not None else None
        img, txt, vec = self.embed(latents, time_embedding(t), cond, gemb)
        state = (img, txt)
        for i in range(self.n_blocks):
            state = self.block(i, state, vec)
        return self.head(state, vec, latents.shape[1])


# ---------------------------------------------------------------------------- decoder

def point_embedding(xyz, num_freqs):
    """[x, sin(2^k x), cos(2^k x)] for k < num_freqs, frequencies grouped per coordinate."""
    f = 2.0 ** torch.arange(num_freqs, dtype=torch.float32)
    e = (xyz[..., None] * f).flatten(-2)
    return torch.cat([xyz, torch.sin(e), torch.cos(e)], -1)


class HeadNorms(nn.Module):
    def __init__(self, d, on):
        super().__init__()
        self.q_norm = nn.LayerNorm(d, eps=1e-6) if on else nn.Identity()
        self.k_norm = nn.LayerNorm(d, eps=1e-6) if on else nn.Identity()


class SelfAttn(nn.Module):
    def __init__(self, w, heads, bias, qk_norm):
        super().__init__()
        self.heads = heads
        self.c_qkv = nn.Linear(w, 3 * w, bias=bias)
        self.c_proj = nn.Linear(w, w)
        self.attention = HeadNorms(w // heads, qk_norm)

    def forward(self, x):
        b, n, _ = x.shape
        # Packed per head: [q_h | k_h | v_h] for h = 0..H-1.
        q, k, v = self.c_qkv(x).view(b, n, self.heads, -1).chunk(3, -1)
        q, k = self.attention.q_norm(q), self.attention.k_norm(k)
        y = F.scaled_dot_product_attention(q.transpose(1, 2), k.transpose(1, 2), v.transpose(1, 2))
        return self.c_proj(merge_heads(y))


class CrossAttn(nn.Module):
    def __init__(self, w, heads, bias, qk_norm):
        super().__init__()
        self.heads = heads
        self.c_q = nn.Linear(w, w, bias=bias)
        self.c_kv = nn.Linear(w, 2 * w, bias=bias)
        self.c_proj = nn.Linear(w, w)
        self.attention = HeadNorms(w // heads, qk_norm)

    def forward(self, x, data):
        b, n, _ = x.shape
        m = data.shape[1]
        q = self.c_q(x).view(b, n, self.heads, -1)
        k, v = self.c_kv(data).view(b, m, self.heads, -1).chunk(2, -1)
        q, k = self.attention.q_norm(q), self.attention.k_norm(k)
        y = F.scaled_dot_product_attention(q.transpose(1, 2), k.transpose(1, 2), v.transpose(1, 2))
        return self.c_proj(merge_heads(y))


class Mlp(nn.Module):
    def __init__(self, w, ratio):
        super().__init__()
        self.c_fc = nn.Linear(w, w * ratio)
        self.c_proj = nn.Linear(w * ratio, w)

    def forward(self, x):
        return self.c_proj(F.gelu(self.c_fc(x)))


class LatentBlock(nn.Module):
    def __init__(self, w, heads, bias, qk_norm):
        super().__init__()
        self.ln_1 = nn.LayerNorm(w, eps=1e-6)
        self.attn = SelfAttn(w, heads, bias, qk_norm)
        self.ln_2 = nn.LayerNorm(w, eps=1e-6)
        self.mlp = Mlp(w, 4)

    def forward(self, x):
        x = x + self.attn(self.ln_1(x))
        return x + self.mlp(self.ln_2(x))


class Latents(nn.Module):
    def __init__(self, w, heads, layers, bias, qk_norm):
        super().__init__()
        self.resblocks = nn.ModuleList([LatentBlock(w, heads, bias, qk_norm) for _ in range(layers)])

    def forward(self, x):
        for b in self.resblocks:
            x = b(x)
        return x


class QueryBlock(nn.Module):
    def __init__(self, w, heads, ratio, bias, qk_norm):
        super().__init__()
        self.ln_1 = nn.LayerNorm(w, eps=1e-6)
        self.ln_2 = nn.LayerNorm(w, eps=1e-6)
        self.ln_3 = nn.LayerNorm(w, eps=1e-6)
        self.attn = CrossAttn(w, heads, bias, qk_norm)
        self.mlp = Mlp(w, ratio)

    def forward(self, q, data):
        q = q + self.attn(self.ln_1(q), self.ln_2(data))
        return q + self.mlp(self.ln_3(q))


class GeoDecoder(nn.Module):
    def __init__(self, cfg):
        super().__init__()
        ds = cfg.get("geo_decoder_downsample_ratio", 1)
        ln_post = cfg.get("geo_decoder_ln_post", True)
        w, heads = cfg["width"] // ds, cfg["heads"] // ds
        qdim = 3 * (2 * cfg["num_freqs"] + 1)
        self.query_proj = nn.Linear(qdim, w)
        self.latents_proj = nn.Linear(w * ds, w) if ds != 1 else None
        self.cross_attn_decoder = QueryBlock(w, heads, cfg.get("geo_decoder_mlp_expand_ratio", 4),
                                             cfg.get("qkv_bias", True), cfg.get("qk_norm", False) and ln_post)
        self.ln_post = nn.LayerNorm(w) if ln_post else None
        self.output_proj = nn.Linear(w, 1)

    def forward(self, embedded_points, latents):
        if self.latents_proj is not None:
            latents = self.latents_proj(latents)
        h = self.cross_attn_decoder(self.query_proj(embedded_points), latents)
        if self.ln_post is not None:
            h = self.ln_post(h)
        return self.output_proj(h)


class ShapeDecoder(nn.Module):
    def __init__(self, cfg):
        super().__init__()
        self.config = cfg
        if cfg.get("include_pi", False):
            raise SystemExit("include_pi=True is not supported")
        self.post_kl = nn.Linear(cfg["embed_dim"], cfg["width"])
        self.transformer = Latents(cfg["width"], cfg["heads"], cfg["num_decoder_layers"],
                                   cfg.get("qkv_bias", True), cfg.get("qk_norm", False))
        self.geo_decoder = GeoDecoder(cfg)

    def kv(self, latents):
        """Sampled latents (already divided by scale_factor) -> decoded latent set."""
        return self.transformer(self.post_kl(latents))

    def query(self, kv, embedded_points):
        return self.geo_decoder(embedded_points, kv)

    def forward(self, latents, xyz):
        return self.query(self.kv(latents), point_embedding(xyz, self.config["num_freqs"]))


# ---------------------------------------------------------------------------- loading

def read_yaml(path):
    import yaml
    with open(path) as f:
        return yaml.safe_load(f)


def _load_prefixed(path, prefix):
    """Tensors under `prefix` from a safetensors file, without reading the rest into memory."""
    from safetensors import safe_open
    out = {}
    with safe_open(path, framework="pt") as f:
        for k in f.keys():
            if k.startswith(prefix):
                out[k[len(prefix):]] = f.get_tensor(k).float()
    return out


def _weights(folder):
    for name in ("model.fp16.safetensors", "model.safetensors"):
        p = os.path.join(folder, name)
        if os.path.exists(p):
            return p
    raise FileNotFoundError(f"no safetensors weights in {folder}")


def load(weights, variant="hunyuan3d-dit-v2-mini", vae_folder=None):
    """Denoiser, decoder, image encoder and the full config of one model variant.

    The DiT checkpoint holds three prefixes: model. (denoiser), vae. and conditioner. (DINOv2).
    The decoder comes from that file unless vae_folder (e.g. the turbo decoder) is given."""
    folder = os.path.join(weights, variant)
    cfg = read_yaml(os.path.join(folder, "config.yaml"))
    ckpt = _weights(folder)

    den = Denoiser(cfg["model"]["params"])
    den.load_state_dict(_load_prefixed(ckpt, "model."), strict=True)

    if vae_folder:
        vcfg = read_yaml(os.path.join(weights, vae_folder, "config.yaml"))["params"]
        vsd = _load_prefixed(_weights(os.path.join(weights, vae_folder)), "")
    else:
        vcfg = dict(cfg["vae"]["params"])
        vsd = _load_prefixed(ckpt, "vae.")
    dec = ShapeDecoder(vcfg)
    keep = {k: v for k, v in vsd.items() if k.startswith(("post_kl.", "transformer.", "geo_decoder."))}
    dec.load_state_dict(keep, strict=True)

    enc_cfg = cfg["conditioner"]["params"]["main_image_encoder"]
    from transformers import Dinov2Config, Dinov2Model
    dino = Dinov2Model(Dinov2Config(**enc_cfg["kwargs"]["config"]))
    dsd = _load_prefixed(ckpt, "conditioner.main_image_encoder.model.")
    missing, unexpected = dino.load_state_dict(dsd, strict=False)
    if [m for m in missing if "mask_token" not in m] or unexpected:
        raise SystemExit(f"image encoder weights do not match: missing {missing[:5]}, unexpected {unexpected[:5]}")

    for m in (den, dec, dino):
        m.float().eval().requires_grad_(False)
    return den, dec, dino, cfg, vcfg
