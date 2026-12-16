# SPDX-License-Identifier: AGPL-3.0-only
"""Check the private learning interpreter's import tree against the signed app before use."""
import hashlib
import os
from pathlib import Path
import shutil
import stat
import sys
import tempfile
import zipfile


def _digest(stream):
    # Avoid allocating a 256 KiB scratch buffer per small Python module.
    digest = hashlib.sha256()
    while chunk := stream.read(128 * 1024):
        digest.update(chunk)
    return digest.hexdigest()


def _tree(entries):
    digest = hashlib.sha256()
    for name, value in sorted(entries):
        digest.update(name.encode("utf-8") + b"\0" + value.encode("ascii"))
    return digest.hexdigest()


def _manifest(archive, destination):
    """Executed only by stage.py. Neither expected digest lives in writable Hermes storage."""
    with archive.open("rb") as stream:
        version = _digest(stream)
    with zipfile.ZipFile(archive) as payload:
        names = payload.namelist()
        if len(set(names)) != len(names):
            raise ValueError("Duplicate runtime entries")
        entries = []
        for name in names:
            if not name.startswith(("upstream/", "deps/")) or ".." in Path(name).parts:
                raise ValueError("Invalid runtime entry")
            with payload.open(name) as stream:
                entries.append((name, _digest(stream)))
    destination.write_text(f'ARCHIVE = "{version}"\nTREE = "{_tree(entries)}"\n', encoding="utf-8")


def _matches(root, expected):
    if root.is_symlink() or not root.is_dir():
        return False
    entries = []
    for folder, directories, files in os.walk(root, followlinks=False):
        if any(os.path.islink(os.path.join(folder, name)) for name in directories):
            return False
        for name in files:
            path = os.path.join(folder, name)
            if not stat.S_ISREG(os.lstat(path).st_mode):
                return False
            with open(path, "rb") as stream:
                entries.append((os.path.relpath(path, root), _digest(stream)))
    return _tree(entries) == expected


def _remove(path):
    if path.is_symlink() or not path.is_dir():
        path.unlink(missing_ok=True)
    else:
        shutil.rmtree(path)


def prepare(apk, directory):
    from tc_release import ARCHIVE, TREE

    # Never import cached bytecode from a previous job. Files in this directory contain code
    # only, separate from every user and from the original style extractor's interpreter.
    sys.dont_write_bytecode = True
    base = Path(str(directory))
    if base.name != "hermes-engine" or base.is_symlink():
        raise ValueError("Invalid runtime root")
    base.mkdir(exist_ok=True)
    runtime = base / ("runtime-" + ARCHIVE)
    for child in base.iterdir():
        if child.name.startswith(".install-"):
            _remove(child)
    if not _matches(runtime, TREE):
        _remove(runtime)
        with tempfile.TemporaryDirectory(prefix=".install-", dir=base) as temp:
            new = Path(temp) / "runtime"
            # An anonymous seekable file avoids both a full in-memory copy and a persistent
            # archive on cancellation. Any interrupted extraction is reaped above.
            with tempfile.TemporaryFile(dir=temp) as archive:
                with zipfile.ZipFile(str(apk)) as package:
                    with package.open("assets/hermes-runtime.zip") as asset:
                        shutil.copyfileobj(asset, archive, length=128 * 1024)
                archive.seek(0)
                if _digest(archive) != ARCHIVE:
                    raise ValueError("Incorrect learning runtime")
                with zipfile.ZipFile(archive) as payload:
                    payload.extractall(new)
            if not _matches(new, TREE):
                raise ValueError("Incomplete learning runtime")
            for library in new.rglob("*.so"):
                library.chmod(0o444)
            new.rename(runtime)
    for child in base.iterdir():
        if child != runtime and child.name.startswith("runtime-"):
            _remove(child)
    return str(runtime)


if __name__ == "__main__":
    _manifest(Path(sys.argv[1]), Path(sys.argv[2]))
