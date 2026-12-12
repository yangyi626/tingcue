"""Keep Melo's compact weights, but avoid dynamically quantizing every vocoder frame."""

import hashlib
from pathlib import Path

import onnx
from onnx import TensorProto, helper

folder = Path(__file__).resolve().parents[2] / "backend/.runtime/melo"
src = folder / "model.int8.onnx"
dst = folder / "model.mobile.onnx"
if hashlib.sha256(src.read_bytes()).hexdigest() != "f085f5079e05f039b800aeb542f5253c26a303211b0c6465d0d9387977855a63":
    raise ValueError("Expected the pinned TingCue Melo model")
model = onnx.load(src)
graph = model.graph
producer = {out: node for node in graph.node for out in node.output}
consumers = {}
for node in graph.node:
    for key in node.input:
        consumers.setdefault(key, []).append(node)

def only_consumer(node, op):
    (child,) = consumers[node.output[0]]
    if child.op_type != op:
        raise ValueError(f"Unexpected {child.op_type} after {node.name}")
    return child

# Replace just the waveform decoder's dynamic quantization. All inputs to the
# weight conversion are constants, so ORT can fold it when opening the model.
nodes = []
count = 0
for node in graph.node:
    if node.op_type != "ConvInteger" or not node.name.startswith("/dec/"):
        nodes.append(node)
        continue
    act, weight, _, zero = node.input
    quant = producer[act]
    cast = only_consumer(node, "Cast")
    scaled = only_consumer(cast, "Mul")
    scales = producer[scaled.input[1]]
    if quant.op_type != "DynamicQuantizeLinear" or scales.op_type != "Mul" or scales.input[0] != quant.output[1]:
        raise ValueError(f"Unexpected activation scale for {node.name}")
    prefix = node.name + "_mobile"
    conv = helper.make_node("Conv", [quant.input[0], prefix], list(scaled.output), name=prefix)
    conv.attribute.extend(node.attribute)
    nodes.extend([
        helper.make_node("Cast", [weight], [prefix+"_w"], to=TensorProto.FLOAT),
        helper.make_node("Cast", [zero], [prefix+"_z"], to=TensorProto.FLOAT),
        helper.make_node("Sub", [prefix+"_w", prefix+"_z"], [prefix+"_center"]),
        helper.make_node("Mul", [prefix+"_center", scales.input[1]], [prefix]),
        conv,
    ])
    count += 1
    scaled.ClearField("output")
if count != 93:
    raise ValueError("Unexpected vocoder structure")
needed = {out.name for out in graph.output}
kept = []
for node in reversed(nodes):
    if needed.intersection(node.output):
        kept.append(node)
        needed.update(node.input)
del graph.node[:]
graph.node.extend(reversed(kept))
onnx.checker.check_model(model)
temp = dst.with_suffix(".tmp")
onnx.save(model, temp)
temp.replace(dst)
print(f"Optimized {count} vocoder convolutions in {dst.name}")
