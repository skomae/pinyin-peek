"""Turns PP-OCRv5 into what the NPU can run: fixed sizes, with the weights in one shared file."""
import hashlib, os, sys
import numpy as np, onnx, yaml
from onnx import TensorProto as T, helper as h, numpy_helper as N
from onnxsim import simplify

src, out = sys.argv[1], sys.argv[2]
os.makedirs(out, exist_ok=True)
weights = open(f"{out}/weights.bin", "wb")
places = {}


def share(graph):
    """Moves the big weights to the file that every size uses."""
    for t in graph.initializer:
        raw = N.to_array(t).tobytes()
        if len(raw) < 1024:
            continue
        key = hashlib.sha256(raw).digest()
        if key not in places:
            weights.write(b"\0" * (-weights.tell() % 4096))
            places[key] = weights.tell()
            weights.write(raw)
        for f in ("raw_data", "float_data", "int32_data", "int64_data"):
            t.ClearField(f)
        t.data_location = T.EXTERNAL
        del t.external_data[:]
        for k, v in (("location", "weights.bin"), ("offset", places[key]), ("length", len(raw))):
            e = t.external_data.add(); e.key, e.value = k, str(v)


def fix(kind, name, height, width):
    m = onnx.load(f"{src}/{kind}.onnx")
    m.ir_version = 8
    m, ok = simplify(m, overwrite_input_shapes={"x": [1, 3, height, width]})
    assert ok
    g = m.graph
    for n in [n for n in g.node if n.op_type == "Constant"]:
        t = n.attribute[0].t
        t.name = n.output[0]
        g.initializer.append(t)
        g.node.remove(n)
    mean, std = ([.485, .456, .406], [.229, .224, .225]) if kind == "det" else ([.5] * 3, [.5] * 3)
    mean, std = np.array(mean), np.array(std)
    # Takes pixels as an Android bitmap holds them, RGBA bytes; the model wants BGR.
    del g.input[:]
    g.input.append(h.make_tensor_value_info("px", T.UINT8, [1, height, width, 4]))
    const = lambda n, a: g.initializer.append(N.from_array(a, n))
    # One convolution swaps the colours, scales and shifts: on the NPU four times quicker than
    # doing each in turn. Bytes go to float by way of int: straight there, the NPU makes every
    # pixel 0 or 1.
    swap = np.zeros((3, 4, 1, 1), np.float32)
    for i in range(3):
        swap[i, 2 - i] = 1 / 255 / std[i]
    const("pp_swap", swap)
    const("pp_shift", (-mean / std).astype(np.float32))
    for i, n in enumerate([
        h.make_node("Cast", ["px"], ["pp0"], to=T.INT32), h.make_node("Cast", ["pp0"], ["pp1"], to=T.FLOAT),
        h.make_node("Transpose", ["pp1"], ["pp2"], perm=[0, 3, 1, 2]),
        h.make_node("Conv", ["pp2", "pp_swap", "pp_shift"], ["x"], kernel_shape=[1, 1])]):
        g.node.insert(i, n)
    # Averaging 3x2 blocks took the NPU most of its time. Split in two it is exact and quick:
    # a mean down the height, and pairs as an ordinary convolution.
    shapes = {v.name: [d.dim_value for d in v.type.tensor_type.shape.dim] for v in onnx.shape_inference.infer_shapes(m).graph.value_info}
    for n in [n for n in g.node if n.op_type == "AveragePool"]:
        a = {a.name: list(a.ints) for a in n.attribute if a.ints}
        tall, wide = a["kernel_shape"]
        ch = shapes[n.input[0]][1]
        assert not any(a.get("pads", [0])) and a["strides"] == [tall, wide] and shapes[n.input[0]][2] == tall
        pair = np.zeros((ch, ch, 1, wide), np.float32)
        pair[np.arange(ch), np.arange(ch)] = 1 / wide
        const("pool_pair", pair)
        at = list(g.node).index(n)
        g.node.remove(n)
        g.node.insert(at, h.make_node("ReduceMean", [n.input[0]], ["pool_tall"], axes=[2], keepdims=1))
        g.node.insert(at + 1, h.make_node("Conv", ["pool_tall", "pool_pair"], list(n.output), kernel_shape=[1, wide], strides=[1, wide]))
    if kind == "rec":
        # Only the best character of each step, not the odds of all 18,385.
        o = g.output[0].name
        steps = g.output[0].type.tensor_type.shape.dim[1].dim_value
        del g.output[:]
        g.node.extend([h.make_node("ArgMax", [o], ["best64"], axis=2, keepdims=0), h.make_node("Cast", ["best64"], ["best"], to=T.INT32),
                       h.make_node("ReduceMax", [o], ["sure"], axes=[2], keepdims=0)])
        g.output.extend([h.make_tensor_value_info("best", T.INT32, [1, steps]), h.make_tensor_value_info("sure", T.FLOAT, [1, steps])])
    del g.value_info[:]
    onnx.checker.check_model(m)
    share(g)
    with open(f"{out}/{name}.onnx", "wb") as f:
        f.write(m.SerializeToString())


# A phone's narrow screen, and an unfolded one. Sizes must match NpuOcr.kt.
fix("det", "find_576", 1280, 576)
fix("det", "find_1184", 1280, 1184)
for w in (320, 640, 960, 1280):
    fix("rec", f"read_{w}", 48, w)
weights.close()
chars = yaml.safe_load(open(f"{src}/rec.yml"))["PostProcess"]["character_dict"]
open(f"{out}/chars.txt", "w").write("\n".join(chars))
