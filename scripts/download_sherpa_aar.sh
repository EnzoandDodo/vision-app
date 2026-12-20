#!/bin/sh
# 說話字幕用的 sherpa-onnx Android 程式庫（Apache-2.0），固定版本並檢查 SHA-256
set -e
cd "$(dirname "$0")/../app"
mkdir -p libs
F=libs/sherpa-onnx-1.12.40.aar
[ -f "$F" ] || curl -sfL -o "$F" https://github.com/k2-fsa/sherpa-onnx/releases/download/v1.12.40/sherpa-onnx-1.12.40.aar
echo "a7699d6a2e638a38791b2459cb0099c7577e6e5fca6b8ae916742c872a618b82  $F" | sha256sum -c -
