#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
mkdir -p android/app/libs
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
mkdir -p backend/.runtime/vad
fetch backend/.runtime/vad/silero_vad.onnx https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx 9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6
fetch backend/.runtime/vad/LICENSE https://raw.githubusercontent.com/snakers4/silero-vad/v5.1.2/LICENSE 2e63e9a38b6e8fc0c7bc37ce174caca1862870856c6daf5697cfb785e925520b

mkdir -p backend/.runtime/speaker
fetch backend/.runtime/speaker/campplus.onnx https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25

mkdir -p backend/.runtime/denoise
fetch backend/.runtime/denoise/gtcrn_simple.onnx https://github.com/k2-fsa/sherpa-onnx/releases/download/speech-enhancement-models/gtcrn_simple.onnx e77603ac0c23dac3227dd2d7135b3a585cbee2679048aecfa886657d3ae1b534
fetch backend/.runtime/denoise/LICENSE https://raw.githubusercontent.com/Xiaobin-Rong/gtcrn/502ebfab64da7c4a9af78dcb9c6ceef1ebb01c73/LICENSE c467165e5860b4a7494ef4a6e2788e4115d95b5b8989bb5f86287089adddf794

# Local overlap detection. Keep the ONNX Runtime already bundled with Sherpa.
overlap=backend/.runtime/overlap
mkdir -p "$overlap/jni/arm64-v8a"
fetch "$overlap/segment.onnx" https://huggingface.co/onnx-community/pyannote-segmentation-3.0/resolve/733a93b6473d019a773298e08cefa686894b1854/onnx/model.onnx 057ee564753071c0b09b5b611648b50ac188d50846bff5f01e9f7bbf1591ea25
fetch "$overlap/onnxruntime_c_api.h" https://raw.githubusercontent.com/microsoft/onnxruntime/v1.20.1/include/onnxruntime/core/session/onnxruntime_c_api.h 573a117ae6b83ead7f53da6cedaa0d7b7d9cdb45c0ba4726bac9081e67696a82
sh android/scripts/build-overlap.sh
