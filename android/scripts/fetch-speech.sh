#!/bin/sh
set -eu
cd "$(dirname "$0")/../.."
mkdir -p android/app/libs backend/.runtime/paraformer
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
base=https://huggingface.co/csukuangfj/sherpa-onnx-streaming-paraformer-bilingual-zh-en/resolve/8e40c43232a1c5c66c82111efc5820d3accca11b
while read -r name digest; do
    fetch "backend/.runtime/paraformer/$name" "$base/$name" "$digest"
done <<'ASR'
encoder.int8.onnx 81a70226a8934e6ed92aa1d4fc486b428b5398e2f2619ed4897b7294cab90e9a
decoder.int8.onnx f3cca9f77bb9d93c8fcbfb63ae617b6b1ee96818df3aa3b151c40658fe38594f
tokens.txt 59aba8873a2ed1e122c25fee421e25f283b63290efbde85c1f01a853d83cb6e6
README.md 16b56210f03531d00f5580b060ff6843461e618e5642c070a58df6f0a5c98875
ASR

mkdir -p backend/.runtime/asr-en
base=https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-en-20M-2023-02-17/resolve/d42f2d9f7ca24806fb667456a18a9f1b60f70d16
while read -r name digest; do
    fetch "backend/.runtime/asr-en/$name" "$base/$name" "$digest"
done <<'ASR_EN'
README.md 505f6b0e8a39f066a0794c4fb0b5689533d3bcd9d1dc5e5f47ccffeef1af9877
decoder-epoch-99-avg-1.int8.onnx 21e2a2acd961b3ac72f55be2f10f1a285e1b0b0ba010d7c0b6eab141411b163c
encoder-epoch-99-avg-1.int8.onnx 3810755ce7c3ab26b42a8bcf39d191308fa27fb0f53358823ba46141d03b7eb3
joiner-epoch-99-avg-1.int8.onnx e085d73b593cf9b0707f370dbd656d58327d3fe36d80d849202ef81df02cb01e
tokens.txt 49e3c2646595fd907228b3c6787069658f67b17377c60aeb8619c4551b2316fb
ASR_EN

mkdir -p backend/.runtime/vad
fetch backend/.runtime/vad/silero_vad.onnx https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/silero_vad.onnx 9e2449e1087496d8d4caba907f23e0bd3f78d91fa552479bb9c23ac09cbb1fd6
fetch backend/.runtime/vad/LICENSE https://raw.githubusercontent.com/snakers4/silero-vad/v5.1.2/LICENSE 2e63e9a38b6e8fc0c7bc37ce174caca1862870856c6daf5697cfb785e925520b

mkdir -p backend/.runtime/melo
base=https://huggingface.co/csukuangfj/vits-melo-tts-zh_en/resolve/a0d5c6a264c0ef92d70d8661d8cc502d79627cd6
while read -r name digest; do
    fetch "backend/.runtime/melo/$name" "$base/$name" "$digest"
done <<'VOICE'
LICENSE 88a50e5a02bbc2a5c2f084dc19da751aa97b1690f5fda76cd8005c8634d1ca70
date.fst eb8aa079ae3cb81d8f4404992f39d61a0cb990947512b5b8d1e54d1f6980e718
lexicon.txt 7236884b02435ac5d10cf69b4be40a61b45aa676b5300f0e412f185748fee528
model.int8.onnx f085f5079e05f039b800aeb542f5253c26a303211b0c6465d0d9387977855a63
new_heteronym.fst ca14b2127e27baa571664e4bb791e143e7425f56a6bc29db08d74f97e6aa4e29
number.fst 743f402181fcfebf76cc2f0546b71fa26476e626fbe4e460fb7b4c3a7a8bd5bd
phone.fst 1ac2b6fa56b1442320c4de7db08353bab8963a2b57f365eebcdd3a2d3562f8d7
tokens.txt d18664a7e12bd7ea1022ddaf951e534e136815016c5a809d6b64156bffb4369d
VOICE

mkdir -p backend/.runtime/voice-en
base=https://huggingface.co/csukuangfj/vits-ljs/resolve/7ac337c834f318e45a34037cb3371cc3929187ff
while read -r name digest; do
    fetch "backend/.runtime/voice-en/$name" "$base/$name" "$digest"
done <<'ENGLISH'
README.md 26711a83b9cfccab716b482512ee95f53de9aaf68c3a3c4400c789ab52892a3c
lexicon.txt bdccfc6da71c45c48e2e0056fcf0aab760577c5f959f6c1b5eb3e3e916fd5a0e
tokens.txt 5fee2c6b238d712287f2ecb08f34a8a8b413bcb7390862ef6fb6fd6f0f8d3a17
vits-ljs.int8.onnx b3aa88de0202a040d7d75bac9dbf1a59d81d60c7369046f32241afa7dec65cc1
ENGLISH

mkdir -p backend/.runtime/speaker
fetch backend/.runtime/speaker/campplus.onnx https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx e6af4d4c444f3dab01d991bb9b7d5af98eb979e329f6c8880a19d5553561ed25

# Build the mobile graph from the verified source once. Only the optimized graph ships.
mobile=backend/.runtime/melo/model.mobile.onnx
if [ ! -f "$mobile" ] || [ "$(shasum -a 256 "$mobile" | cut -d' ' -f1)" != "371c3a3654c262aff8b1caf14823ff373a9208a5079875c050277998582171ad" ]; then
    python=${TINGCUE_ONNX_PYTHON:-python3}
    if ! "$python" -c 'import onnx' >/dev/null 2>&1; then
        echo "Set TINGCUE_ONNX_PYTHON to a Python with onnx==1.18.0. See android/README.md." >&2
        exit 1
    fi
    "$python" android/scripts/optimize-melo.py
fi
