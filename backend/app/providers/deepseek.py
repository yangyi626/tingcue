import httpx

from ..config import Settings
from ..errors import APIError
from .ai import ProviderHTTP


class DeepSeek(ProviderHTTP):
    def __init__(self, client: httpx.AsyncClient, settings: Settings) -> None:
        super().__init__(client)
        self.model = settings.deepseek_model

    async def transcribe(self, wav: bytes) -> str:
        response = await self.post("tools/asr", files={"file": ("turn.wav", wav, "audio/wav")})
        try:
            text = response.json()["text"]
            if not isinstance(text, str):
                raise ValueError("Missing transcript")
            return text.strip()
        except (ValueError, KeyError, TypeError) as exc:
            raise APIError(502, "provider") from exc

    async def speak(self, text: str) -> bytes:
        response = await self.post("tools/tts", json={"text": text, "format": "wav"})
        return response.content

    async def complete(self, instruction: str, prompt: str, max_tokens: int) -> str:
        response = await self.post(
            "chat/completions",
            json={
                "model": self.model,
                "messages": [
                    {"role": "system", "content": instruction},
                    {"role": "user", "content": prompt},
                ],
                "thinking": {"type": "disabled"},
                "max_tokens": max_tokens,
            },
        )
        try:
            content = response.json()["choices"][0]["message"]["content"]
            if not isinstance(content, str) or not content.strip():
                raise ValueError("Missing completion")
            return content.strip()
        except (ValueError, KeyError, TypeError, IndexError) as exc:
            raise APIError(502, "provider") from exc

    async def extract(self, instruction: str, transcript: str) -> str:
        return await self.complete(instruction, transcript, 900)
