import asyncio
import json
import os
from pathlib import Path

from ..errors import APIError
from ..schemas import PreferenceChange
from .hermes import BACKEND, PYTHON


class SpeakingPreferences:
    """One local TingCue profile. Native Hermes handles locking and atomic writes."""

    def __init__(self, home: Path):
        self.home = home.resolve()
        self.file = self.home / "memories/USER.md"
        self.snapshot = ""
        self.entries: list[str] = []
        self.lock = asyncio.Lock()
        self.stamp: tuple[int, int] | None = None

    def _stamp(self) -> tuple[int, int] | None:
        try:
            stat = self.file.stat()
        except FileNotFoundError:
            return None
        return stat.st_ino, stat.st_mtime_ns

    async def read(self, change: PreferenceChange | None = None) -> list[str]:
        async with self.lock:
            try:
                stamp = self._stamp()
                if change is None and stamp == self.stamp:
                    return self.entries
                if change is None and stamp is None:
                    self.entries, self.snapshot, self.stamp = [], "", None
                    return []
                self.home.mkdir(parents=True, mode=0o700, exist_ok=True)
                process = await asyncio.create_subprocess_exec(
                    str(PYTHON),
                    str(BACKEND / "integrations/hermes/preferences.py"),
                    cwd=self.home,
                    env={
                        "HERMES_HOME": str(self.home),
                        "HOME": str(self.home),
                        "PATH": os.defpath,
                        "PYTHONUTF8": "1",
                    },
                    stdin=asyncio.subprocess.PIPE,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.DEVNULL,
                )
                try:
                    async with asyncio.timeout(8):
                        output, _ = await process.communicate(
                            change.model_dump_json().encode() if change else b"{}"
                        )
                finally:
                    if process.returncode is None:
                        process.kill()
                        await process.wait()
                if process.returncode:
                    raise APIError(503, "memoryOffline")
                result = json.loads(output)
                if error := result.get("error"):
                    raise APIError(409 if error == "preferenceChanged" else 422, error)
                self.entries, self.snapshot = result["entries"], result["snapshot"]
                # On concurrent external writes, leave the cache dirty for the next read.
                self.stamp = stamp if change is None else (-1, -1)
                return self.entries
            except (OSError, TimeoutError, KeyError, ValueError) as exc:
                raise APIError(503, "memoryOffline") from exc

    async def warm(self) -> None:
        try:
            await self.read()
        except APIError:
            self.snapshot = ""
            self.stamp = (-1, -1)
