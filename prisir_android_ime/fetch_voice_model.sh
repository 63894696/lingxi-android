#!/usr/bin/env bash
# 下载语音识别模型到 assets（模型 >100MB，不入库，由本脚本按需获取）。
#
# 用法：./fetch_voice_model.sh
# 数据源：sherpa-onnx 官方 SenseVoice int8（2024-07-17），支持 ITN 自动标点；
#        2025-09-09 版官方标注不支持标点，因此不用。
set -euo pipefail
cd "$(dirname "$0")"

MODEL_DIR="sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17"
ASSETS="app/src/main/assets/$MODEL_DIR"
TARBZ2="sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2024-07-17.tar.bz2"

if [ -f "$ASSETS/model.int8.onnx" ] && [ -f "$ASSETS/tokens.txt" ]; then
    echo "[i] 语音模型已存在，跳过下载：$ASSETS"
    exit 0
fi

URL="https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$TARBZ2"
MIRROR="https://hf-mirror.com/csukuangfj/sherpa-onnx-asr/resolve/main/asr-models/$TARBZ2"
TMP="${TMPDIR:-/tmp}/$TARBZ2"

echo "=== 下载 SenseVoice int8 模型（约 229MB，带 ITN 标点）==="
if [ ! -s "$TMP" ]; then
    curl -L --retry 3 -o "$TMP" "$URL" || curl -L --retry 3 -o "$TMP" "$MIRROR"
fi
ls -lh "$TMP"

echo "=== 解包到 assets ==="
mkdir -p "$ASSETS"
tar -xjf "$TMP" -C "app/src/main/assets"
ls -lh "$ASSETS"
echo "=== 完成：$ASSETS ==="
