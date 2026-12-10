#!/usr/bin/env bash
# 下载手写识别模型到 assets（MIT 许可 ximeiorg/ochwpro，int8 ONNX 2.2MB）。
# 模型由 fetch 脚本分发、不入库；字符表一起下载（51KB）。
#
# 用法：./fetch_handwriting_model.sh
set -euo pipefail
cd "$(dirname "$0")"

ASSETS="app/src/main/assets/ochwpro"
BASE="https://www.modelscope.cn/api/v1/models/bikeand/ochwpro/repo?Revision=master&FilePath"

if [ -f "$ASSETS/ochwpro-int8.onnx" ] && [ -f "$ASSETS/char_index.json" ]; then
    echo "[i] 手写模型已存在，跳过下载：$ASSETS"
    exit 0
fi

echo "=== 下载 ochwpro int8 模型（约 2.2MB）+ 字符表（51KB）==="
mkdir -p "$ASSETS"
curl -sSL --retry 3 --noproxy '*' -o "$ASSETS/ochwpro-int8.onnx" "${BASE}=ochwpro-int8.onnx"
curl -sSL --retry 3 --noproxy '*' -o "$ASSETS/char_index.json" "${BASE}=char_index.json"
ls -lh "$ASSETS"
echo "=== 完成：$ASSETS ==="
