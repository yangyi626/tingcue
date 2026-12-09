import json

import httpx

from ..config import Settings
from ..errors import APIError
from .ai import ProviderHTTP


class OpenAI(ProviderHTTP):
    def __init__(self, client: httpx.AsyncClient, settings: Settings) -> None:
        super().__init__(client)
        self.realtime_model = settings.realtime_model
        self.notes_model = settings.notes_model

    async def realtime(self, sdp: str, instruction: str) -> str:
        session = {
            "type": "realtime",
            "model": self.realtime_model,
            "instructions": instruction,
            "audio": {
                "input": {
                    "transcription": {"model": "gpt-4o-mini-transcribe"},
                    "turn_detection": {
                        "type": "server_vad",
                        "silence_duration_ms": 550,
                        "interrupt_response": True,
                        "create_response": True,
                    },
                },
                "output": {"voice": "marin"},
            },
        }
        response = await self.post(
            "realtime/calls",
            timeout=25,
            files={
                "sdp": (None, sdp),
                "session": (None, json.dumps(session, ensure_ascii=False)),
            },
        )
        return response.text

    async def extract(self, instruction: str, transcript: str) -> str:
        response = await self.post(
            "responses",
            timeout=60,
            json={
                "model": self.notes_model,
                "store": False,
                "max_output_tokens": 900,
                "instructions": instruction,
                "input": transcript,
            },
        )
        try:
            texts = [
                part["text"]
                for item in response.json()["output"]
                for part in item.get("content", [])
                if part.get("type") == "output_text"
            ]
            note = "\n".join(texts).strip()
            if not note:
                raise ValueError("Missing note")
            return note
        except (ValueError, TypeError, KeyError, AttributeError) as exc:
            raise APIError(502, "provider") from exc
