"""Adapt Nightfall's public, MIT-licensed wide EdgePad ONNX for Qualcomm HTP.

Input from https://github.com/tB0nE/nightfall/releases/tag/edgepad-models-2026-10-08
Use onnx 1.23.2, numpy 2.4.6 and onnxruntime 1.32.0.
"""

import argparse
import hashlib
from pathlib import Path

import numpy as np
import onnx
import onnxruntime as ort


SOURCE_SHA256 = "197d598f50ee3270b12831096dbab260c6bd5979bab13b87f01a28fad0268274"
STRIP = "/encoder/stage2/stage2.3/"
CHANNEL = "/encoder/stage3/stage3.6/"
CONTEXT = "/encoder/stage3/stage3.7/"


def optimize(model):
    # The mobile graph factors a row/column/global mean into non-overlapping
    # pooling steps, then tiles the result. HTP handles ReduceMean and implicit
    # broadcasting efficiently. Keep the entire convex reconstruction head.
    inferred = onnx.shape_inference.infer_shapes(model).graph
    shape = {
        value.name: tuple(d.dim_value for d in value.type.tensor_type.shape.dim)
        for value in list(inferred.input) + list(inferred.value_info)
    }
    graph = model.graph
    pool_inputs = {}
    nodes = []
    for node in graph.node:
        if node.name.startswith((STRIP, CHANNEL, CONTEXT)):
            if node.op_type == "AveragePool":
                attrs = {a.name: onnx.helper.get_attribute_value(a) for a in node.attribute}
                if attrs["kernel_shape"] != attrs["strides"] or any(attrs["pads"]):
                    raise ValueError("Expected non-overlapping unpadded pooling")
                source = pool_inputs.get(node.input[0], node.input[0])
                pool_inputs[node.output[0]] = source
                spatial = shape[node.output[0]][2:]
                if node.name.startswith(STRIP) and 1 in spatial:
                    axis = 2 if spatial[0] == 1 else 3
                    nodes.append(onnx.helper.make_node(
                        "ReduceMean", [source], node.output, axes=[axis], keepdims=1, name=node.name,
                    ))
                elif spatial == (1, 1):
                    nodes.append(onnx.helper.make_node(
                        "GlobalAveragePool", [source], node.output, name=node.name,
                    ))
                continue
            if node.op_type == "Resize":
                for other in graph.node:
                    for index, name in enumerate(other.input):
                        if name == node.output[0]:
                            other.input[index] = node.input[0]
                continue
        nodes.append(node)
    del graph.node[:]
    graph.node.extend(nodes)
    del graph.value_info[:]
    needed = {name for node in nodes for name in node.input}
    kept = [tensor for tensor in graph.initializer if tensor.name in needed]
    del graph.initializer[:]
    graph.initializer.extend(kept)
    onnx.checker.check_model(model)
    return model.SerializeToString()


def prepare(source, output):
    original = source.read_bytes()
    if hashlib.sha256(original).hexdigest() != SOURCE_SHA256:
        raise ValueError("Expected Nightfall's zipdepth_wide_512x288.onnx")
    data = optimize(onnx.load_model_from_string(original))
    provider = ["CPUExecutionProvider"]
    inputs = {"image": np.random.default_rng(7).random((1, 3, 288, 512), dtype=np.float32)}
    reference = ort.InferenceSession(original, providers=provider).run(["depth"], inputs)[0]
    actual = ort.InferenceSession(data, providers=provider).run(["depth"], inputs)[0]
    np.testing.assert_allclose(actual, reference, rtol=1e-4, atol=5e-6, equal_nan=False)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(data)
    print("ONNX SHA256", hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("source", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    prepare(args.source, args.output)
