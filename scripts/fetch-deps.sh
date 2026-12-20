#!/usr/bin/env bash
# Tải thư viện sherpa-onnx (nghe từ khoá + nhận dạng giọng) trước khi build.
set -euo pipefail
cd "$(dirname "$0")/.."
V=1.13.8
mkdir -p app/libs
[ -f app/libs/sherpa-onnx-$V.aar ] || curl -fL -o app/libs/sherpa-onnx-$V.aar \
  https://github.com/k2-fsa/sherpa-onnx/releases/download/v$V/sherpa-onnx-$V.aar
