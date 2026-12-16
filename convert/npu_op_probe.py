"""Which ONNX operators does the phone's NPU (QNN HTP, Snapdragon 8 Elite) take?

Builds one tiny ONNX graph per operator pattern found in DiT / shape-VAE / triplane models,
compiles each for the HTP exactly like compile_npu.py does (offline, on x86, CPU fallback
allowed), and reports what is left outside the NPU: every node that is not inside an EPContext
node of the compiled model would run on the CPU. With --run it also runs the graph on the x86
HTP simulator that ships with onnxruntime-qnn and compares it with the CPU (fp16 error).

  pip install onnxruntime-qnn==2.7.0 onnx
  python npu_op_probe.py [--run] [--only gridsample,rmsnorm] [--md out.md]

The simulator result is a hint, not a phone measurement: speed means nothing there, and memory
limits (QNN error 1002) only show on the phone.
"""

import argparse
import os
import shutil
import tempfile
import time

import numpy as np
import onnx
import onnx.helper as h
from onnx import TensorProto as T
from onnx import numpy_helper as nh

F = T.FLOAT


def vi(name, shape, dtype=F):
    return h.make_tensor_value_info(name, dtype, shape)


def const(name, arr):
    return nh.from_array(np.asarray(arr), name)


def model(nodes, inputs, outputs, inits=(), opset=17, domains=()):
    g = h.make_graph(nodes, "probe", inputs, outputs, initializer=list(inits))
    ops = [h.make_opsetid("", opset)] + [h.make_opsetid(d, 1) for d in domains]
    m = h.make_model(g, opset_imports=ops)
    m.ir_version = min(m.ir_version, 10)
    return m


rng = np.random.default_rng(0)


def w(*shape, s=0.05):
    return (rng.standard_normal(shape) * s).astype(np.float32)


# ------------------------------------------------------------------ cases
# Each returns (onnx model, feeds). Sizes follow the real models where it is cheap enough
# for the simulator: 2048 shape tokens, width 1024 (TripoSG / Hunyuan3D DiT), a 40-channel
# 64x64 triplane (TripoSR).

def layernorm():
    x = rng.standard_normal((1, 2048, 1024)).astype(np.float32)
    n = h.make_node("LayerNormalization", ["x", "g", "b"], ["y"], axis=-1, epsilon=1e-6)
    return model([n], [vi("x", x.shape)], [vi("y", x.shape)],
                 [const("g", w(1024, s=1) + 1), const("b", w(1024))]), {"x": x}


def rmsnorm_decomposed():
    """What torch.onnx exports for nn.RMSNorm / a hand-written RMSNorm (opset 17)."""
    x = rng.standard_normal((1, 2048, 1024)).astype(np.float32)
    nodes = [h.make_node("Mul", ["x", "x"], ["sq"]),
             h.make_node("ReduceMean", ["sq"], ["ms"], axes=[-1], keepdims=1),
             h.make_node("Add", ["ms", "eps"], ["mse"]),
             h.make_node("Sqrt", ["mse"], ["rms"]),
             h.make_node("Div", ["x", "rms"], ["xn"]),
             h.make_node("Mul", ["xn", "g"], ["y"])]
    return model(nodes, [vi("x", x.shape)], [vi("y", x.shape)],
                 [const("eps", np.float32(1e-6)), const("g", w(1024, s=1) + 1)]), {"x": x}


def rmsnorm_op():
    """The opset-23 RMSNormalization operator (newer exporters emit it)."""
    x = rng.standard_normal((1, 2048, 1024)).astype(np.float32)
    n = h.make_node("RMSNormalization", ["x", "g"], ["y"], axis=-1, epsilon=1e-6)
    return model([n], [vi("x", x.shape)], [vi("y", x.shape)], [const("g", w(1024, s=1) + 1)], opset=23), {"x": x}


def simplified_layernorm():
    """SimplifiedLayerNormalization (ORT's own fused RMSNorm, registered in the ONNX domain)."""
    x = rng.standard_normal((1, 2048, 1024)).astype(np.float32)
    n = h.make_node("SimplifiedLayerNormalization", ["x", "g"], ["y"], axis=-1, epsilon=1e-6)
    return model([n], [vi("x", x.shape)], [vi("y", x.shape)], [const("g", w(1024, s=1) + 1)]), {"x": x}


def gelu_erf():
    """Exact GELU as torch.onnx exports it at opset 17: 0.5 x (1 + erf(x / sqrt 2))."""
    x = rng.standard_normal((1, 2048, 4096)).astype(np.float32)
    nodes = [h.make_node("Div", ["x", "s2"], ["a"]), h.make_node("Erf", ["a"], ["e"]),
             h.make_node("Add", ["e", "one"], ["b"]), h.make_node("Mul", ["x", "b"], ["c"]),
             h.make_node("Mul", ["c", "half"], ["y"])]
    return model(nodes, [vi("x", x.shape)], [vi("y", x.shape)],
                 [const("s2", np.float32(np.sqrt(2))), const("one", np.float32(1)), const("half", np.float32(0.5))]), {"x": x}


def gelu_op():
    x = rng.standard_normal((1, 2048, 4096)).astype(np.float32)
    return model([h.make_node("Gelu", ["x"], ["y"])], [vi("x", x.shape)], [vi("y", x.shape)], opset=20), {"x": x}


def gelu_tanh_op():
    x = rng.standard_normal((1, 2048, 4096)).astype(np.float32)
    return model([h.make_node("Gelu", ["x"], ["y"], approximate="tanh")], [vi("x", x.shape)], [vi("y", x.shape)],
                 opset=20), {"x": x}


def silu():
    x = rng.standard_normal((1, 2048, 1024)).astype(np.float32)
    nodes = [h.make_node("Sigmoid", ["x"], ["s"]), h.make_node("Mul", ["x", "s"], ["y"])]
    return model(nodes, [vi("x", x.shape)], [vi("y", x.shape)]), {"x": x}


def attention_2048():
    """softmax(Q K^T / 8) V over 2048 tokens, 16 heads of 64 (the DiT self-attention core)."""
    q = rng.standard_normal((1, 16, 2048, 64)).astype(np.float32)
    k = rng.standard_normal((1, 16, 2048, 64)).astype(np.float32)
    v = rng.standard_normal((1, 16, 2048, 64)).astype(np.float32)
    nodes = [h.make_node("Transpose", ["k"], ["kt"], perm=[0, 1, 3, 2]),
             h.make_node("MatMul", ["q", "kt"], ["s"]), h.make_node("Mul", ["s", "sc"], ["ss"]),
             h.make_node("Softmax", ["ss"], ["p"], axis=-1), h.make_node("MatMul", ["p", "v"], ["y"])]
    return model(nodes, [vi("q", q.shape), vi("k", k.shape), vi("v", v.shape)], [vi("y", q.shape)],
                 [const("sc", np.float32(0.125))]), {"q": q, "k": k, "v": v}


def attention_op():
    """The opset-23 Attention operator."""
    q = rng.standard_normal((1, 16, 2048, 64)).astype(np.float32)
    n = h.make_node("Attention", ["q", "q", "q"], ["y"])
    return model([n], [vi("q", q.shape)], [vi("y", q.shape)], opset=23), {"q": q}


def matmul_large_k():
    """A 16384-long inner dimension (e.g. a flattened triplane feature or a wide MLP)."""
    x = rng.standard_normal((1, 512, 16384)).astype(np.float32)
    n = h.make_node("MatMul", ["x", "W"], ["y"])
    return model([n], [vi("x", x.shape)], [vi("y", [1, 512, 1024])], [const("W", w(16384, 1024, s=0.01))]), {"x": x}


def matmul_mlp():
    x = rng.standard_normal((1, 2048, 1024)).astype(np.float32)
    n = h.make_node("MatMul", ["x", "W"], ["y"])
    return model([n], [vi("x", x.shape)], [vi("y", [1, 2048, 4096])], [const("W", w(1024, 4096, s=0.03))]), {"x": x}


def _gridsample(opset, mode, pad="zeros", align=0, n=32768, raw_grid=False):
    """The grid is built inside the graph (Unsqueeze of [3,N,2]), as in TripoSR's exported decoder.
    raw_grid=True feeds the 4D grid straight from a graph input instead."""
    x = rng.standard_normal((3, 40, 64, 64)).astype(np.float32)
    g = (rng.random((3, n, 2)) * 2 - 1).astype(np.float32)
    gs = h.make_node("GridSample", ["x", "g4"], ["y"], align_corners=align, mode=mode, padding_mode=pad)
    if raw_grid:
        g = g[:, None]
        return model([gs], [vi("x", x.shape), vi("g4", g.shape)], [vi("y", [3, 40, 1, n])], opset=opset), {"x": x, "g4": g}
    nodes = [h.make_node("Unsqueeze", ["g", "ax"], ["g4"]), gs]
    return model(nodes, [vi("x", x.shape), vi("g", g.shape)], [vi("y", [3, 40, 1, n])],
                 [const("ax", np.array([1], np.int64))], opset=opset), {"x": x, "g": g}


def gridsample_triposr():
    """Exactly TripoSR's decoder sampling: 3 planes x 40 ch x 64², 32768 points, bilinear, zeros."""
    return _gridsample(17, "bilinear")


def gridsample_raw_grid_input():
    """Same, but the grid is a graph input: on the x86 simulator planes 1 and 2 come out wrong at
    32768 points (fine up to 16384, and fine with the Unsqueeze in between)."""
    return _gridsample(17, "bilinear", raw_grid=True)


def gridsample_opset20():
    return _gridsample(20, "linear")


def gridsample_border():
    return _gridsample(17, "bilinear", pad="border")


def gridsample_align():
    return _gridsample(17, "bilinear", align=1)


def gridsample_nearest():
    return _gridsample(17, "nearest")


def gridsample_bicubic():
    return _gridsample(17, "bicubic")


def gridsample_big_plane():
    """A larger triplane: 3 x 40 x 384² (SF3D-like resolution), 16384 points."""
    x = rng.standard_normal((3, 40, 384, 384)).astype(np.float32)
    g = (rng.random((3, 16384, 2)) * 2 - 1).astype(np.float32)
    nodes = [h.make_node("Unsqueeze", ["g", "ax"], ["g4"]),
             h.make_node("GridSample", ["x", "g4"], ["y"], align_corners=0, mode="bilinear", padding_mode="zeros")]
    return model(nodes, [vi("x", x.shape), vi("g", g.shape)], [vi("y", [3, 40, 1, 16384])],
                 [const("ax", np.array([1], np.int64))]), {"x": x, "g": g}


def gridsample_5d():
    """Volumetric (3D) GridSample, opset 20."""
    x = rng.standard_normal((1, 8, 32, 32, 32)).astype(np.float32)
    g = (rng.random((1, 1, 1, 4096, 3)) * 2 - 1).astype(np.float32)
    nd = h.make_node("GridSample", ["x", "g"], ["y"], align_corners=0, mode="linear", padding_mode="zeros")
    return model([nd], [vi("x", x.shape), vi("g", g.shape)], [vi("y", [1, 8, 1, 1, 4096])], opset=20), {"x": x, "g": g}


def einsum_qk():
    q = rng.standard_normal((1, 16, 512, 64)).astype(np.float32)
    n = h.make_node("Einsum", ["q", "q"], ["y"], equation="bhqd,bhkd->bhqk")
    return model([n], [vi("q", q.shape)], [vi("y", [1, 16, 512, 512])]), {"q": q}


def einsum_proj():
    x = rng.standard_normal((1, 2048, 64)).astype(np.float32)
    n = h.make_node("Einsum", ["x", "W"], ["y"], equation="bnd,de->bne")
    return model([n], [vi("x", x.shape)], [vi("y", [1, 2048, 1024])], [const("W", w(64, 1024))]), {"x": x}


def rope_decomposed():
    """rotate-half rotary embedding as exported from PyTorch: x*cos + cat(-x2, x1)*sin."""
    x = rng.standard_normal((1, 16, 2048, 64)).astype(np.float32)
    ang = rng.random((1, 1, 2048, 64)).astype(np.float32) * 6
    nodes = [h.make_node("Split", ["x", "sp"], ["x1", "x2"], axis=-1),
             h.make_node("Neg", ["x2"], ["nx2"]),
             h.make_node("Concat", ["nx2", "x1"], ["rot"], axis=-1),
             h.make_node("Mul", ["x", "cos"], ["a"]), h.make_node("Mul", ["rot", "sin"], ["b"]),
             h.make_node("Add", ["a", "b"], ["y"])]
    return model(nodes, [vi("x", x.shape)], [vi("y", x.shape)],
                 [const("sp", np.array([32, 32], np.int64)), const("cos", np.cos(ang)), const("sin", np.sin(ang))]), {"x": x}


def rope_op():
    """The opset-23 RotaryEmbedding operator."""
    x = rng.standard_normal((1, 16, 2048, 64)).astype(np.float32)
    ang = rng.random((2048, 32)).astype(np.float32) * 6
    pos = np.arange(2048, dtype=np.int64)[None]
    n = h.make_node("RotaryEmbedding", ["x", "cos", "sin", "pos"], ["y"])
    return model([n], [vi("x", x.shape)], [vi("y", x.shape)],
                 [const("cos", np.cos(ang)), const("sin", np.sin(ang)), const("pos", pos)], opset=23), {"x": x}


def sin_cos():
    """Timestep / Fourier point embedding computed in the graph (fp16 loses sin(1000 t))."""
    x = (rng.random((1, 16384, 3)) * 2 - 1).astype(np.float32)
    nodes = [h.make_node("Unsqueeze", ["x", "ax"], ["xu"]), h.make_node("Mul", ["xu", "fr"], ["a"]),
             h.make_node("Sin", ["a"], ["s"]), h.make_node("Cos", ["a"], ["c"]),
             h.make_node("Concat", ["s", "c"], ["y"], axis=-1)]
    fr = (2.0 ** np.arange(8) * np.pi).astype(np.float32)
    return model(nodes, [vi("x", x.shape)], [vi("y", [1, 16384, 3, 16])],
                 [const("ax", np.array([-1], np.int64)), const("fr", fr)]), {"x": x}


def scatternd():
    d = rng.standard_normal((2048, 64)).astype(np.float32)
    u = rng.standard_normal((256, 64)).astype(np.float32)
    idx = rng.choice(2048, 256, replace=False).astype(np.int64)[:, None]
    n = h.make_node("ScatterND", ["d", "idx", "u"], ["y"])
    return model([n], [vi("d", d.shape), vi("u", u.shape)], [vi("y", d.shape)], [const("idx", idx)]), {"d": d, "u": u}


def topk_gather():
    """Mixture-of-experts style routing: TopK over 8 experts, then Gather of the chosen weights."""
    x = rng.standard_normal((2048, 8)).astype(np.float32)
    nodes = [h.make_node("TopK", ["x", "k"], ["v", "i"], axis=-1),
             h.make_node("Softmax", ["v"], ["y"], axis=-1)]
    return model(nodes, [vi("x", x.shape)], [vi("y", [2048, 2])], [const("k", np.array([2], np.int64))]), {"x": x}


def nonzero_dynamic():
    """Data-dependent output size (e.g. picking the tokens routed to one expert)."""
    x = rng.standard_normal((2048,)).astype(np.float32)
    nodes = [h.make_node("Greater", ["x", "z"], ["m"]), h.make_node("NonZero", ["m"], ["y"])]
    return model(nodes, [vi("x", x.shape)], [h.make_tensor_value_info("y", T.INT64, [1, "n"])],
                 [const("z", np.float32(0))]), {"x": x}


def dynamic_batch():
    """A symbolic input dimension ('N' points): QNN needs static shapes."""
    x = rng.standard_normal((4096, 64)).astype(np.float32)
    n = h.make_node("MatMul", ["x", "W"], ["y"])
    return model([n], [vi("x", ["N", 64])], [vi("y", ["N", 64])], [const("W", w(64, 64))]), {"x": x}


def conv_transpose():
    """Triplane upsampler (TripoSR/SF3D style ConvTranspose 2x)."""
    x = rng.standard_normal((3, 256, 32, 32)).astype(np.float32)
    n = h.make_node("ConvTranspose", ["x", "W", "B"], ["y"], kernel_shape=[2, 2], strides=[2, 2])
    return model([n], [vi("x", x.shape)], [vi("y", [3, 40, 64, 64])], [const("W", w(256, 40, 2, 2)), const("B", w(40))]), {"x": x}


def pixel_shuffle():
    x = rng.standard_normal((3, 160, 64, 64)).astype(np.float32)
    n = h.make_node("DepthToSpace", ["x"], ["y"], blocksize=2, mode="CRD")
    return model([n], [vi("x", x.shape)], [vi("y", [3, 40, 128, 128])]), {"x": x}


def resize_bilinear():
    x = rng.standard_normal((1, 40, 64, 64)).astype(np.float32)
    n = h.make_node("Resize", ["x", "", "sc"], ["y"], mode="linear")
    return model([n], [vi("x", x.shape)], [vi("y", [1, 40, 128, 128])], [const("sc", np.array([1, 1, 2, 2], np.float32))]), {"x": x}


def group_norm():
    x = rng.standard_normal((1, 128, 64, 64)).astype(np.float32)
    n = h.make_node("GroupNormalization", ["x", "g", "b"], ["y"], num_groups=32, epsilon=1e-5)
    return model([n], [vi("x", x.shape)], [vi("y", x.shape)], [const("g", w(128, s=1) + 1), const("b", w(128))],
                 opset=21), {"x": x}


def instance_norm():
    """GroupNorm as torch.onnx exports it at opset 17: Reshape + InstanceNormalization + Reshape."""
    x = rng.standard_normal((1, 128, 64, 64)).astype(np.float32)
    nodes = [h.make_node("Reshape", ["x", "s1"], ["r"]),
             h.make_node("InstanceNormalization", ["r", "g", "b"], ["n"], epsilon=1e-5),
             h.make_node("Reshape", ["n", "s2"], ["y"])]
    return model(nodes, [vi("x", x.shape)], [vi("y", x.shape)],
                 [const("s1", np.array([1, 32, -1], np.int64)), const("g", np.ones(32, np.float32)),
                  const("b", np.zeros(32, np.float32)), const("s2", np.array([1, 128, 64, 64], np.int64))]), {"x": x}


def cumsum():
    x = rng.standard_normal((1, 2048)).astype(np.float32)
    n = h.make_node("CumSum", ["x", "ax"], ["y"])
    return model([n], [vi("x", x.shape)], [vi("y", x.shape)], [const("ax", np.array(1, np.int64))]), {"x": x}


CASES = {f.__name__: f for f in [
    layernorm, rmsnorm_decomposed, rmsnorm_op, simplified_layernorm, gelu_erf, gelu_op, gelu_tanh_op, silu,
    attention_2048, attention_op, matmul_large_k, matmul_mlp,
    gridsample_triposr, gridsample_raw_grid_input, gridsample_opset20, gridsample_border, gridsample_align, gridsample_nearest,
    gridsample_bicubic, gridsample_big_plane, gridsample_5d,
    einsum_qk, einsum_proj, rope_decomposed, rope_op, sin_cos, scatternd, topk_gather, nonzero_dynamic,
    dynamic_batch, conv_transpose, pixel_shuffle, resize_bilinear, group_norm, instance_norm, cumsum,
]}


# ------------------------------------------------------------------ compile / run

def qnn():
    import onnxruntime as ort
    import onnxruntime_qnn
    if not getattr(qnn, "done", False):
        ort.register_execution_provider_library(onnxruntime_qnn.get_ep_name(), onnxruntime_qnn.get_library_path())
        qnn.done = True
    devices = [d for d in ort.get_ep_devices() if d.ep_name == onnxruntime_qnn.get_ep_name()]
    return ort, devices, onnxruntime_qnn.get_qnn_htp_path()


def options(arch, soc):
    _, _, htp = qnn()
    return {"backend_path": htp, "htp_arch": arch, "soc_model": soc,
            "enable_htp_fp16_precision": "1", "htp_graph_finalization_optimization_mode": "3"}


def compile_case(path, work, arch, soc):
    """Compiles like compile_npu.py but with CPU fallback allowed; returns (ops left outside the NPU, seconds)."""
    ort, devices, _ = qnn()
    out = os.path.join(work, "ctx.onnx")
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.add_session_config_entry("ep.context_enable", "1")
    so.add_session_config_entry("ep.context_embed_mode", "0")
    so.add_session_config_entry("ep.context_file_path", out)
    so.add_provider_for_devices(devices, options(arch, soc))
    t0 = time.time()
    ort.InferenceSession(path, sess_options=so)
    dt = time.time() - t0
    if not os.path.exists(out):  # nothing was taken by QNN: no context model is written
        return [n.op_type for n in onnx.load(path).graph.node], dt
    return [n.op_type for n in onnx.load(out, load_external_data=False).graph.node if n.op_type != "EPContext"], dt


def run_case(path, feeds, arch, soc):
    """Runs the graph on the x86 HTP simulator (no CPU fallback) and returns the max error vs the CPU."""
    ort, devices, _ = qnn()
    so = ort.SessionOptions()
    so.log_severity_level = 3
    so.add_session_config_entry("session.disable_cpu_ep_fallback", "1")
    so.add_provider_for_devices(devices, options(arch, soc))
    got = ort.InferenceSession(path, sess_options=so).run(None, feeds)
    ref = ort.InferenceSession(path, providers=["CPUExecutionProvider"]).run(None, feeds)
    worst = 0.0
    for g, r in zip(got, ref):
        if g.dtype.kind == "f":
            worst = max(worst, float(np.abs(g - r).max() / (np.abs(r).max() + 1e-6)))
        elif not np.array_equal(g, r):
            worst = max(worst, 1.0)
    return worst


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--only", default="", help="comma-separated case names")
    p.add_argument("--run", action="store_true", help="also run on the x86 HTP simulator and compare with the CPU")
    p.add_argument("--htp-arch", default="79")
    p.add_argument("--soc-model", default="69")
    p.add_argument("--md", help="write the table as markdown")
    a = p.parse_args()
    names = [n for n in a.only.split(",") if n] or list(CASES)
    rows = []
    for name in names:
        work = tempfile.mkdtemp(prefix=f"probe_{name}_")
        try:
            m, feeds = CASES[name]()
            path = os.path.join(work, f"{name}.onnx")
            onnx.save(m, path)
            try:
                cpu_ops, dt = compile_case(path, work, a.htp_arch, a.soc_model)
                verdict = "NPU" if not cpu_ops else ("CPU" if len(cpu_ops) == len(m.graph.node) else "split")
                detail = ",".join(sorted(set(cpu_ops)))
            except Exception as e:  # noqa: BLE001
                verdict, detail, dt = "error", str(e).replace("\n", " ")[:160], 0.0
            err = ""
            if a.run and verdict == "NPU":
                try:
                    err = f"{run_case(path, feeds, a.htp_arch, a.soc_model):.2e}"
                except Exception as e:  # noqa: BLE001
                    err = "run failed: " + str(e).replace("\n", " ")[:100]
            rows.append((name, verdict, detail, f"{dt:.1f}", err))
            print(f"{name:30s} {verdict:6s} cpu=[{detail}] compile={dt:.1f}s {('rel.err=' + err) if err else ''}", flush=True)
        finally:
            shutil.rmtree(work, ignore_errors=True)
    if a.md:
        with open(a.md, "w") as f:
            f.write("| case | where | ops left on CPU / error | compile s | simulator rel. error |\n|---|---|---|---|---|\n")
            for r in rows:
                f.write("| " + " | ".join(r) + " |\n")


if __name__ == "__main__":
    main()
