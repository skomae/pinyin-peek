#!/usr/bin/env bash
# Makes the text reading models for the NPU, in models/npu/ppocr (gitignored, about 22 MB).
# They are PaddleOCR's PP-OCRv5 mobile models (Apache 2.0), fetched from PaddlePaddle on
# Hugging Face. Without them the app builds and works, and reads with ML Kit. Needs uv.
set -euo pipefail
cd "$(dirname "$0")"
OUT=$(cd ../.. && pwd)/models/npu/ppocr
WORK=$(mktemp -d); trap 'rm -rf "$WORK"' EXIT
for m in det rec; do for f in onnx yml; do
  curl -sfL -o "$WORK/$m.$f" "https://huggingface.co/PaddlePaddle/PP-OCRv5_mobile_${m}_onnx/resolve/main/inference.$f"
done; done
uv run -q --no-project -p 3.12 --with onnx --with onnxruntime --with onnxsim --with pyyaml python convert.py "$WORK" "$OUT"
ls -l "$OUT"
