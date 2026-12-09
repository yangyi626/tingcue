#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
mkdir -p android/app/libs backend/.runtime/zipformer
fetch() {
    target=$1 url=$2 digest=$3
    if [ -f "$target" ] && [ "$(shasum -a 256 "$target" | cut -d' ' -f1)" = "$digest" ]; then return; fi
    part=$(mktemp "${target}.XXXXXX")
    if curl -fLsS --retry 3 "$url" -o "$part" && [ "$(shasum -a 256 "$part" | cut -d' ' -f1)" = "$digest" ]; then
        mv "$part" "$target"
    else
        rm -f "$part"; exit 1
    fi
}
fetch android/app/libs/sherpa-onnx-2.0.3.aar https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.3/sherpa-onnx-2.0.3.aar 4c766e2e74c9d33d595338c21fe3b305c73ba45d47e96a235675c33142a2ec50
base=https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/98590b7ed6443e77b714204da2757d75e1a642f4
while read -r name digest; do
    fetch "backend/.runtime/zipformer/$name" "$base/$name" "$digest"
done <<'FILES'
encoder-epoch-99-avg-1.int8.onnx 8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b
decoder-epoch-99-avg-1.int8.onnx 1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa
joiner-epoch-99-avg-1.int8.onnx 1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0
tokens.txt a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3
FILES
