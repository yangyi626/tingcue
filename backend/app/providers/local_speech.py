import asyncio
import io
import json
import sys
import wave
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

from ..errors import APIError


class LocalSpeech:
    """A warm, serialized SenseVoice recognizer for microphone WAVs."""

    def __init__(self, directory: Path) -> None:
        import numpy as np
        import sherpa_onnx

        for name in ("model.int8.onnx", "tokens.txt"):
            if not (directory / name).is_file():
                raise FileNotFoundError(directory / name)
        self.recognizer = sherpa_onnx.OfflineRecognizer.from_sense_voice(
            model=str(directory / "model.int8.onnx"),
            tokens=str(directory / "tokens.txt"),
            num_threads=3,
            use_itn=True,
        )
        # Pay first-inference initialization before accepting the first microphone turn.
        warmup = self.recognizer.create_stream()
        warmup.accept_waveform(16000, np.zeros(16000, dtype=np.float32))
        self.recognizer.decode_stream(warmup)
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="sensevoice")

    def close(self) -> None:
        self.worker.shutdown(cancel_futures=True)

    async def transcribe(self, wav: bytes) -> str | None:
        return await asyncio.get_running_loop().run_in_executor(self.worker, self._decode, wav)

    def _decode(self, wav: bytes) -> str | None:
        try:
            with wave.open(io.BytesIO(wav)) as stream:
                if (stream.getnchannels(), stream.getsampwidth(), stream.getframerate()) != (
                    1,
                    2,
                    16000,
                ):
                    return None  # Other supported WAVs use the cloud adapter.
                pcm = stream.readframes(stream.getnframes())
        except (EOFError, wave.Error):
            return None
        return self._decode_pcm(pcm)

    async def finalize_pcm(self, pcm: bytes) -> str:
        return await asyncio.get_running_loop().run_in_executor(self.worker, self._decode_pcm, pcm)

    def _decode_pcm(self, pcm: bytes) -> str:
        import numpy as np

        if not pcm or len(pcm) % 2:
            raise APIError(400, "invalid")
        samples = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768
        audio = self.recognizer.create_stream()
        audio.accept_waveform(16000, samples)
        self.recognizer.decode_stream(audio)
        return audio.result.text.strip()


class MacVoice:
    """One warmed AVSpeechSynthesizer. Each request owns one framed response."""

    def __init__(self) -> None:
        self.binary = Path(__file__).resolve().parents[2] / ".runtime" / "tingcue-voice"
        self.process: asyncio.subprocess.Process | None = None
        self.lock = asyncio.Lock()

    async def start(self) -> bool:
        if sys.platform != "darwin" or not self.binary.is_file():
            return False
        if self.process and self.process.returncode is None:
            return True
        self.process = await asyncio.create_subprocess_exec(
            self.binary, stdin=asyncio.subprocess.PIPE, stdout=asyncio.subprocess.PIPE
        )
        assert self.process.stdout
        if await self.process.stdout.readexactly(4) != b"TCV1":
            raise OSError("Invalid local voice handshake")
        return True

    async def close(self) -> None:
        process, self.process = self.process, None
        if process:
            if process.returncode is None:
                try:
                    process.kill()
                except ProcessLookupError:
                    pass
            # Drain a partially written WAV if the caller cancelled during synthesis.
            await process.communicate()

    async def synthesize(self, text: str, lang: str) -> bytes | None:
        async with self.lock:
            try:
                async with asyncio.timeout(6):
                    if not await self.start():
                        return None
                    process = self.process
                    assert process and process.stdin and process.stdout
                    request = json.dumps({"text": text, "lang": lang}).encode() + b"\n"
                    process.stdin.write(request)
                    await process.stdin.drain()
                    size = int.from_bytes(await process.stdout.readexactly(4), "little")
                    if size > 16_000_000:
                        raise OSError("Oversized local voice response")
                    return await process.stdout.readexactly(size) or None
            except asyncio.CancelledError:
                await self.close()
                raise
            except (TimeoutError, OSError, asyncio.IncompleteReadError):
                await self.close()
                return None
