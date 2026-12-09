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
