"""Fetch the exact source distributions for the arm64 build (Python 3.12)."""
import hashlib
import json
from pathlib import Path
import sys
import tarfile
from urllib.request import urlopen

work = Path(sys.argv[1]).resolve()
work.mkdir(parents=True, exist_ok=True)
sources = [
    ("psutil", "7.2.2", "0746f5f8d406af344fd547f1c8daa5f5c33dbc293bb8d6a16d80b4bb88f59372"),
    ("pydantic_core", "2.46.4", "62f875393d7f270851f20523dd2e29f082bcc82292d66db2b64ea71f64b6e1c1"),
    ("jiter", "0.19.0", "ba3064f8be276d7cfb83c2fb85c858be533da2c2f80f9b048c3781b45a57a195"),
    ("cryptography", "50.0.0", "eeac2acb5a20ed25e0ad6d1df9891a520b78b404266b6d11778f25d5d691a6c9"),
    ("cffi", "2.1.1", "dd31f52ea1086513bb9df30f8fcee9b8918323ae067a3d5b78bc826a000712be"),
    ("libffi", "3.4.8", "bc9842a18898bfacb0ed1252c4febcc7e78fa139fd27fdc7a3e30d9d9356119b"),
]
for name, version, digest in sources:
    filename = f"{name}-{version}.tar.gz"
    archive = work / filename
    if not archive.is_file():
        if name == "libffi":
            url = f"https://github.com/libffi/libffi/releases/download/v{version}/{filename}"
        else:
            with urlopen(f"https://pypi.org/pypi/{name}/{version}/json", timeout=30) as response:
                files = json.load(response)["urls"]
            url = next(item["url"] for item in files if item["filename"] == filename)
        with urlopen(url, timeout=60) as response:
            data = response.read()
        if hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(f"Checksum mismatch for {filename}")
        archive.write_bytes(data)
    with archive.open("rb") as stream:
        if hashlib.file_digest(stream, "sha256").hexdigest() != digest:
            raise ValueError(f"Checksum mismatch for cached {filename}")
    if not (work / f"{name}-{version}").is_dir():
        with tarfile.open(archive) as source:
            source.extractall(work, filter="data")
