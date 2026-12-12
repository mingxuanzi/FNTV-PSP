"""Export the ZipDepth NPU checkpoint for the PICO stereo renderer.

Use the upstream checkout at 91f3fd21e131641f51e8d35736d1958350180e3a.
Run with Python 3.11, torch 2.15.0+cpu, onnx 1.23.2, onnxsim 0.8.1,
onnxruntime 1.32.0, numpy 2.4.6 and opencv-python-headless 5.1.0.95.
"""

import argparse
import hashlib
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from unittest.mock import patch

import cv2
import numpy as np
import onnx
import onnxruntime as ort
import onnxsim
import torch


WIDTH, HEIGHT = 896, 512
CHECKPOINT_SHA256 = "627c04fda584133ead4310074884a4a037061b4c01ba86e73e492ea30fab570d"


def weighted_context(self, x):
    # Equivalent to the original bmm over spatial positions. Keeping the
    # softmax weights explicit avoids incorrect FP16 MatMul results on HTP V81.
    batch, _, height, width = x.shape
    mask = self.context_weight(x).reshape(batch, 1, height * width)
    mask = torch.softmax(mask, dim=-1).reshape(batch, 1, height, width)
    context = (x * mask).sum(dim=(2, 3), keepdim=True)
    return x + self.transform(context)


@torch.no_grad()
def export_checked(repo, output):
    checkpoint = repo / "checkpoints/zipdepth_base_npu.pth"
    if hashlib.sha256(checkpoint.read_bytes()).hexdigest() != CHECKPOINT_SHA256:
        raise ValueError("Unexpected ZipDepth checkpoint")

    sys.path.insert(0, str(repo.resolve()))
    from scripts.export import load_model
    from zipdepth.model.architecture import GlobalContextBlock

    torch.set_num_threads(6)
    model = load_model(str(checkpoint), "base", "balanced", "cpu", upsample_unfold=False)
    sample = torch.rand(1, 3, HEIGHT, WIDTH)
    with TemporaryDirectory() as tmp:
        raw = Path(tmp) / "raw.onnx"
        with patch.object(GlobalContextBlock, "forward", weighted_context):
            torch.onnx.export(
                model, sample, str(raw), input_names=["image"], output_names=["depth"],
                opset_version=17, dynamo=False,
            )
        graph, ok = onnxsim.simplify(onnx.load(raw))
        if not ok:
            raise ValueError("ONNX simplification failed validation")
        onnx.checker.check_model(graph)
        data = graph.SerializeToString()

    # Compare with the unmodified PyTorch forward, including the learned attention.
    session = ort.InferenceSession(data, providers=["CPUExecutionProvider"])
    frames = [repo / "assets/examples/im0.jpg", *sorted((repo / "assets/qualitative").glob("*_rgb.jpg"))]
    for path in frames:
        bgr = cv2.resize(cv2.imread(str(path)), (WIDTH, HEIGHT), interpolation=cv2.INTER_AREA)
        rgb = torch.from_numpy(bgr[:, :, ::-1].copy()).float().permute(2, 0, 1).unsqueeze(0) / 255
        reference = model(rgb).numpy()
        actual = session.run(["depth"], {"image": rgb.numpy()})[0]
        np.testing.assert_allclose(actual, reference, rtol=1e-4, atol=5e-6, equal_nan=False)
        print(path.name, "maximum absolute error", np.max(np.abs(actual - reference)))

    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(data)
    print("ONNX SHA256", hashlib.sha256(data).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("upstream", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    export_checked(args.upstream, args.output)
