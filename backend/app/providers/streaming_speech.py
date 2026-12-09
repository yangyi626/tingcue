import asyncio
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


class StreamingSpeech:
    """Shared model weights, with independent Zipformer state for each utterance."""

    def __init__(self, directory: Path) -> None:
        import numpy as np
        import sherpa_onnx

        files = {
            k: directory / f"{k}-epoch-99-avg-1.int8.onnx" for k in ("encoder", "decoder", "joiner")
        }
        files["tokens"] = directory / "tokens.txt"
        for file in files.values():
            if not file.is_file():
                raise FileNotFoundError(file)
        self.model = sherpa_onnx.OnlineRecognizer.from_transducer(
            **{k: str(v) for k, v in files.items()}, num_threads=3
        )
        self.padding = np.zeros(12800, dtype=np.float32)
        self.worker = ThreadPoolExecutor(max_workers=1, thread_name_prefix="zipformer")
        self._decode(self.model.create_stream(), b"", True)

    def close(self) -> None:
        self.worker.shutdown(cancel_futures=True)

    def _decode(self, stream, pcm: bytes, finish: bool) -> str:
        import numpy as np

        if pcm:
            stream.accept_waveform(
                16000, np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768
            )
        if finish:
            stream.accept_waveform(16000, self.padding)
            stream.input_finished()
        while self.model.is_ready(stream):
            self.model.decode_stream(stream)
        return self.model.get_result(stream)

    async def decode(self, stream, pcm: bytes, *, finish: bool = False) -> str:
        return await asyncio.get_running_loop().run_in_executor(
            self.worker, self._decode, stream, pcm, finish
        )
