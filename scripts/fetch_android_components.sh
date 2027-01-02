#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Public Codex CLI and PP-OCRv6 tiny inputs for Android.
set -euo pipefail
umask 077
unset TAR_OPTIONS
root="$(cd "$(dirname "$0")/.." && pwd -P)"
usage() { echo 'Usage: bash scripts/fetch_android_components.sh [OUT] [--arm64-only]'; }
if [[ "${1:-}" == --help || "${1:-}" == -h ]]; then usage; exit 0; fi
out="$root/.gradle/sol-components"
if [[ $# -gt 0 && "$1" != -* ]]; then out="${1:-$out}"; shift; fi
arm_only=false
if [[ "${1:-}" == --arm64-only ]]; then arm_only=true; shift; fi
[[ $# == 0 ]] || { usage >&2; exit 2; }
mkdir -p "$out"
out="$(cd "$out" && pwd -P)"
tmp="$(mktemp -d "$out/.fetch.XXXXXXXX")"
trap 'rm -rf -- "$tmp"' EXIT

verify_component() {
  local digest=$1 file=$2 bits=${3:-256} actual
  if command -v "sha${bits}sum" >/dev/null; then
    actual="$(sha${bits}sum < "$file")" || return 1
  else
    actual="$(shasum -a "$bits" < "$file")" || return 1
  fi
  [[ "${actual%% *}" == "$digest" ]] || { echo "SHA-$bits mismatch: $file" >&2; return 1; }
}

download() {
  curl -qfsSL --proto '=https' --proto-redir '=https' --connect-timeout 20 \
    --max-time 600 --retry 3 --max-filesize "$3" -o "$2" "$1"
}

# Stage only missing or corrupt entries. Check npm's SHA-512 before extraction
# and the ELF SHA-256 used by the release verifier afterwards.
fetch_cli() {
  local abi=$1 arch=$2 triple=$3 sha=$4 integrity=$5
  local dst="runtime/$abi/libsol_agent_rt.so"
  if [[ -f "$out/$dst" ]] && verify_component "$sha" "$out/$dst"; then return; fi
  echo "Fetching Codex CLI for $abi"
  download "https://registry.npmjs.org/@openai/codex/-/codex-0.181.0-alpha.34-linux-$arch.tgz" "$tmp/$arch.tgz" 209715200
  verify_component "$integrity" "$tmp/$arch.tgz" 512
  mkdir -p "$tmp/runtime/$abi"
  tar -xOzf "$tmp/$arch.tgz" "package/vendor/$triple/bin/codex" > "$tmp/$dst"
  verify_component "$sha" "$tmp/$dst"
  chmod 755 "$tmp/$dst"
}

fetch_ocr() {
  local name=$1 url=$2 sha=$3
  if [[ -f "$out/ocr/$name" ]] && verify_component "$sha" "$out/ocr/$name"; then return; fi
  echo "Fetching PP-OCRv6 tiny $name"
  mkdir -p "$tmp/ocr"
  download "$url" "$tmp/ocr/$name" 5242880
  verify_component "$sha" "$tmp/ocr/$name"
  chmod 644 "$tmp/ocr/$name"
}

fetch_cli arm64-v8a arm64 aarch64-unknown-linux-musl \
  90c7e0b19e306abe608f05e006fa025b03641fc9dd7f7f7dd9ffe064e10c2151 \
  c4ede9c4739a89f4a79a2e98cefb239bba7ee7134e9a787c750dc5ec22568043e18bec8f5607e228070c28ff5705105090512ee37958b585b33f108337d57250
if [[ "$arm_only" == false ]]; then
  fetch_cli x86_64 x64 x86_64-unknown-linux-musl \
    edf7959c77c38d205e0e7c13740015bcc43c5109096aeaa99935c8782a50fe33 \
    d38b3bfc909fd58984244ddf3b35682fa405f8a7f38fde902556bedcccf5591a19f200969d48e51a4250021ae7c35decfb6c677c15811f6a0c04190866185fd4
fi
fetch_ocr det.onnx \
  'https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_det_onnx/resolve/2ba1506c0380b8f0b03dd142459aac66d4421f6c/inference.onnx' \
  193bab7a04fca699a6c82e6abb5b81bdb28177f0abd4062552b04908dafb19f8
fetch_ocr rec.onnx \
  'https://huggingface.co/PaddlePaddle/PP-OCRv6_tiny_rec_onnx/resolve/2612ab37152ae0a677521bae4e1e3d4fb4cf7c30/inference.onnx' \
  9ef676d6ed3c88256a2d92c640c44f25b0c40947e111b14b8be8f594091563e6
fetch_ocr ppocr_keys_v1.txt \
  'https://www.modelscope.cn/models/RapidAI/RapidOCR/resolve/v3.10.0/paddle/PP-OCRv6/rec/PP-OCRv6_rec_tiny/ppocrv6_tiny_dict.txt' \
  c5cbe34ef40c29c4df07ed012bf96569cb69a2d2a01a07027e9f13cb832bd9cd

# Publish only after every download and digest check succeeded.
for file in "$tmp"/runtime/*/libsol_agent_rt.so "$tmp"/ocr/*; do
  [[ -f "$file" ]] || continue
  dst="$out/${file#"$tmp"/}"
  [[ ! -d "$dst" ]] || { echo "Expected a file at $dst" >&2; exit 1; }
  mkdir -p "$(dirname "$dst")"
  mv -f -- "$file" "$dst"
done
printf 'Verified Android inputs\n-PsolAgentRtDir="%s/runtime" -PsolOcrDir="%s/ocr"\n' "$out" "$out"
