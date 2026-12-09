import asyncio
from typing import Any, Protocol

import httpx

from ..errors import APIError


class NoteGenerator(Protocol):
    async def extract(self, instruction: str, transcript: str) -> str: ...


class SpeechCoach(NoteGenerator, Protocol):
    async def transcribe(self, wav: bytes) -> str: ...
    async def speak(self, text: str) -> bytes: ...
    async def complete(self, instruction: str, prompt: str, max_tokens: int) -> str: ...


class RealtimeCoach(NoteGenerator, Protocol):
    async def realtime(self, sdp: str, instruction: str) -> str: ...


class ProviderHTTP:
    def __init__(self, client: httpx.AsyncClient) -> None:
        self.client = client

    async def post(self, path: str, *, timeout: float = 30, **kwargs: Any) -> httpx.Response:
        try:
            async with asyncio.timeout(timeout):
                response = await self.client.post(path, timeout=timeout, **kwargs)
            response.raise_for_status()
        except httpx.HTTPStatusError as exc:
            codes = {401: "keyDenied", 403: "keyDenied", 402: "balance", 429: "busy"}
            raise APIError(502, codes.get(exc.response.status_code, "provider")) from exc
        except (httpx.RequestError, TimeoutError) as exc:
            raise APIError(502, "provider") from exc
        return response
