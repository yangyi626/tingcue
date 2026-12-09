import asyncio
import json
import os
from pathlib import Path
from tempfile import TemporaryDirectory

from ..config import Settings
from ..errors import APIError
from ..schemas import Preparation, PreparationDraft, PreparationRequest, Reference

BACKEND = Path(__file__).resolve().parents[2]
WORKER = BACKEND / "integrations/hermes/worker.py"
PYTHON = BACKEND / ".runtime/hermes/venv/bin/python"


class Hermes:
    def __init__(self, settings: Settings):
        self.settings = settings
        self.slot = asyncio.Lock()

    async def prepare(
        self, data: PreparationRequest, sources: list[Reference], preferences: str = ""
    ) -> Preparation:
        if not sources:
            raise APIError(404, "noPrepNotes")
        key = self.settings.deepseek_api_key.get_secret_value()
        if not key or not PYTHON.is_file():
            raise APIError(503, "hermesOffline")
        if self.slot.locked():
            raise APIError(429, "hermesBusy")
        async with self.slot:
            with TemporaryDirectory(prefix="tingcue-prep-") as folder:
                env = {
                    "PATH": os.defpath,
                    "HOME": folder,
                    "HERMES_HOME": folder,
                    "DEEPSEEK_API_KEY": key,
                    "TINGCUE_PREP_MODEL": self.settings.deepseek_model,
                    "PYTHONUTF8": "1",
                }
                try:
                    process = await asyncio.create_subprocess_exec(
                        str(PYTHON),
                        str(WORKER),
                        cwd=folder,
                        env=env,
                        stdin=asyncio.subprocess.PIPE,
                        stdout=asyncio.subprocess.PIPE,
                        stderr=asyncio.subprocess.DEVNULL,
                    )
                except OSError as exc:
                    raise APIError(503, "hermesOffline") from exc
                payload = {
                    "speaking_preferences": preferences,
                    "scene": data.scene,
                    "topic": data.topic,
                    "output_language": "中文" if data.lang == "zh" else "English",
                    "notes": [s.model_dump(include={"title", "text"}) for s in sources],
                }
                try:
                    async with asyncio.timeout(60):
                        output, _ = await process.communicate(json.dumps(payload).encode())
                except TimeoutError as exc:
                    raise APIError(504, "hermesTimeout") from exc
                finally:
                    if process.returncode is None:
                        try:
                            process.kill()
                        except ProcessLookupError:
                            pass
                        await process.wait()
        if process.returncode:
            raise APIError(502, "hermesFailed")
        return validate_draft(output, sources)


def validate_draft(output: bytes, sources: list[Reference]) -> Preparation:
    try:
        body = output.decode().strip()
        if body.startswith("```json") and body.endswith("```"):
            body = body[7:-3].strip()
        draft = PreparationDraft.model_validate_json(body)
        for item in [draft.opening, *draft.questions]:
            if item.source > len(sources) or item.quote not in sources[item.source - 1].text:
                raise ValueError("Invalid note citation")
        return Preparation(**draft.model_dump(), sources=sources)
    except ValueError as exc:
        raise APIError(502, "hermesFailed") from exc
