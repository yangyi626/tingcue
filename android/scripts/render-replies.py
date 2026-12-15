#!/usr/bin/env python3
# SPDX-License-Identifier: AGPL-3.0-only
"""Optional developer build step. Only send the checked-in public script and generated weekdays."""
import argparse
import hashlib
import io
import json
import os
from pathlib import Path
import re
import shutil
import tempfile
import wave

ROOT = Path(__file__).resolve().parents[2]
SCRIPT = ROOT / "android/voice/replies.json"
DEST = ROOT / "backend/.runtime/stock-voice"


def sentences():
    entries = json.loads(SCRIPT.read_text(encoding="utf-8"))
    for i, (zh, en) in enumerate(zip("一二三四五六日", "Monday Tuesday Wednesday Thursday Friday Saturday Sunday".split())):
        entries[f"day{i}"] = {"zh": f"最新日期是周{zh}。", "en": f"The new date is {en}."}
    for name, variants in entries.items():
        assert re.fullmatch("[a-z]+[0-6]?", name) and set(variants) == {"zh", "en"}
        for lang, text in variants.items():
            assert 1 <= len(text) <= 120 and "\n" not in text
            yield name, lang, text


def canonical(text):
    return "".join(c for c in text.casefold() if c.isalnum())


def digest(data):
    return hashlib.sha256(data).hexdigest()


def render(client, text):
    response = client.post("tts", json={"text": text, "voice_id": "stella", "format": "pcm"})
    response.raise_for_status()
    pcm = response.content
    if (not response.headers.get("content-type", "").startswith("audio/pcm")
            or len(pcm) % 2 or not 4800 <= len(pcm) <= 48000 * 10):
        raise ValueError("invalid PCM response")
    buf = io.BytesIO()
    with wave.open(buf, "wb") as wav:
        wav.setparams((1, 2, 24000, 0, "NONE", "NONE"))
        wav.writeframes(pcm)
    check = client.post("asr", files={"file": ("public.wav", buf.getvalue(), "audio/wav")})
    check.raise_for_status()
    heard = check.json()["text"]
    if canonical(heard) != canonical(text):
        print("Skipped ambiguous readback", repr(text), repr(heard), flush=True)
        return None
    return pcm


def save(path, value):
    tmp = path.with_suffix(".tmp")
    tmp.write_text(json.dumps(value, ensure_ascii=False), encoding="utf-8")
    tmp.replace(path)


def package(verified):
    # Keep the build directory isolated from download caches and unrelated files.
    with tempfile.TemporaryDirectory(dir=DEST) as work:
        output = Path(work)
        manifest = []
        for item in verified:
            text = item["text"]
            data = (DEST / (digest(text.encode()) + ".pcm")).read_bytes()
            if digest(data) != item["sha256"]:
                raise ValueError("clip changed")
            key = digest(text.encode() + b"\0" + data)
            (output / (key + ".pcm")).write_bytes(data)
            manifest.append(dict(id=item["id"], lang=item["lang"], text=text, key=key))
        save(output / "manifest.json", manifest)
        ready = DEST / "verified"
        if ready.exists():
            shutil.rmtree(ready)
        output.rename(ready)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--render", action="store_true", help="Make billed TTS and ASR calls for missing public clips")
    args = parser.parse_args()
    if not args.render:
        for name, lang, text in sentences():
            print(name, lang, text)
        return
    import httpx

    DEST.mkdir(parents=True, exist_ok=True)
    cache = DEST / "index.json"
    existing = {x["text"]: x for x in json.loads(cache.read_text())} if cache.exists() else {}
    verified = []
    token = os.environ["DEEPSEEK_API_KEY"]
    with httpx.Client(base_url="https://api.deepseek.com/v1/tools/", timeout=20,
                      headers={"Authorization": "Bearer " + token}, follow_redirects=False) as client:
        for name, lang, text in sentences():
            path = DEST / (digest(text.encode()) + ".pcm")
            meta = existing.get(text, {})
            if path.is_file() and meta.get("sha256") == digest(path.read_bytes()):
                data = path.read_bytes()
            else:
                data = render(client, text)
                if data is None:
                    continue
                path.write_bytes(data)
            verified.append({"id": name, "lang": lang, "text": text, "sha256": digest(data)})
            print(name, lang, len(data), flush=True)
            # Save progress so interrupted builds never need to repay for checked clips.
            existing[text] = verified[-1]
            save(cache, list(existing.values()))
    save(cache, verified)
    package(verified)
    print(f"{len(verified)} verified clips")


if __name__ == "__main__":
    main()
