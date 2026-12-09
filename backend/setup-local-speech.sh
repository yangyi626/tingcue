#!/bin/sh
# Install the optional local ASR profile into the backend virtualenv.
set -eu
cd "$(dirname "$0")"
.venv/bin/python -m pip install '.[local-speech]'
if [ "$(uname -s)" = Darwin ]; then
    mkdir -p .runtime
    swiftc -O native/voice.swift -o .runtime/tingcue-voice.new
    mv .runtime/tingcue-voice.new .runtime/tingcue-voice
fi
.venv/bin/python - <<'PY'
import hashlib
import os
import shutil
import tempfile
import urllib.request
from pathlib import Path

def install(directory,base,files):
    directory.mkdir(parents=True,exist_ok=True)
    for name, checksum in files.items():
        target = directory / name
        def valid(path):
            with path.open("rb") as stream:
                return checksum is None or hashlib.file_digest(stream, "sha256").hexdigest() == checksum
        if target.is_file() and valid(target):
            continue
        with tempfile.NamedTemporaryFile(dir=directory, delete=False) as temp:
            partial = Path(temp.name)
        try:
            with urllib.request.urlopen(base + name, timeout=120) as response, partial.open("wb") as out:
                shutil.copyfileobj(response, out)
            if not valid(partial):
                raise ValueError("Checksum mismatch: " + name)
            os.replace(partial, target)
        finally:
            partial.unlink(missing_ok=True)
directory = Path(".runtime/sensevoice")
base = ("https://huggingface.co/csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-2024-07-17"
        "/resolve/2365baeacb507f821a0c8120fcee3d484dba7a07/")
install(directory,base,{
    "model.int8.onnx": "c71f0ce00bec95b07744e116345e33d8cbbe08cef896382cf907bf4b51a2cd51",
    "tokens.txt": "f449eb28dc567533d7fa59be34e2abca8784f771850c78a47fb731a31429a1dc",
    "LICENSE": None,
})
stream=Path(".runtime/zipformer")
install(stream,"https://huggingface.co/csukuangfj/sherpa-onnx-streaming-zipformer-bilingual-zh-en-2023-02-20/resolve/98590b7ed6443e77b714204da2757d75e1a642f4/", {
    "encoder-epoch-99-avg-1.int8.onnx":"8fa764187a261844f859d7143ebaa563af5d10adfece4c18a8f414c88cba2a9b",
    "decoder-epoch-99-avg-1.int8.onnx":"1a70c593d71e53f023f5f55b0b4cfff5055abb786ee3992e5f63dc2e273cc4fa",
    "joiner-epoch-99-avg-1.int8.onnx":"1ed689c5ed19dbaa725d9d191bb4822b5f4855a39e1ffd28cbc1f340d25b2ee0",
    "tokens.txt":"a8e0e4ec53810e433789b54a5c0134a7eaa2ffca595a6334d54c00da858841d3",
})
print("Set LOCAL_STREAM_MODEL_DIR=" + str(stream.resolve()) + " in backend/.env for live transcription.")
print("Set LOCAL_SPEECH_MODEL_DIR=" + str(directory.resolve()) + " in backend/.env and restart.")
PY
