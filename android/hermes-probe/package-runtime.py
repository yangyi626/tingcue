"""Bundle tracked Hermes runtime files, Python dependencies and Android extensions."""
import importlib.metadata as md
import os
import re
from pathlib import Path
import subprocess
import sys
import zipfile

source, dest = map(Path, sys.argv[1:])
roots = set(
    "agent acp_adapter cron gateway hermes hermes_cli hermes_platform tui_gateway "
    "tools providers plugins skills optional-skills locales".split()
)
files = subprocess.check_output(["git", "-C", source, "ls-files", "-z"]).decode().split("\0")
data_types = {".py", ".json", ".yaml", ".yml", ".toml", ".txt", ".pem", ".dat", ".typed"}
data_names = {"METADATA", "LICENSE", "NOTICE", "COPYING", "WHEEL", "VERSION"}
with zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED, compresslevel=3) as out:
    for name in filter(None, files):
        path = Path(name)
        if path.parts[0] in roots or (len(path.parts) == 1 and path.suffix == ".py"):
            out.write(source / path, "upstream/" + name)
    for name in ["LICENSE", "SOUL.md", "pyproject.toml", "cli-config.yaml.example"]:
        out.write(source / name, "upstream/" + name)
    for dist in md.distributions():
        if dist.metadata["Name"].lower() in {"pip", "setuptools", "hermes-agent"}:
            continue
        for file in dist.files or []:
            if file.is_absolute() or ".." in file.parts or file.parts[0].startswith("__"):
                continue
            if "__pycache__" in file.parts or (file.suffix not in data_types and file.name not in data_names):
                continue
            # SDK documentation examples include credential-shaped placeholders. They are
            # not runtime models, and should never look like user secrets in an APK audit.
            if file.parts[:2] == ("botocore", "data") and file.name == "examples-1.json":
                continue
            real = dist.locate_file(file)
            if real.is_file():
                out.write(real, "deps/" + str(file))

    native = os.environ.get("TINGCUE_HERMES_NATIVE")
    if native:
        for library in sorted(Path(native).rglob("*.so")):
            with library.open("rb") as binary:
                header = binary.read(20)
            if header[:6] != b"\x7fELF\x02\x01" or int.from_bytes(header[18:20], "little") != 183:
                raise ValueError(f"Expected an arm64 ELF library: {library}")
            # Include compiler diagnostics and Rust panic strings in the privacy check.
            # A stale build can still carry a local username even without debug symbols.
            if re.search(rb"/(?:Users|home)/[^/\x00\r\n]{1,96}/|/var/folders/", library.read_bytes()):
                raise ValueError(
                    f"Local build path in {library.name}. Rebuild with hermes-probe/build-native.sh"
                )
            out.write(library, "deps/" + library.relative_to(native).as_posix())
