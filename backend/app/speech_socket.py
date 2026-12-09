from fastapi import APIRouter, WebSocket, WebSocketDisconnect

router = APIRouter()


@router.websocket("/speech/stream")
async def speech_stream(ws: WebSocket) -> None:
    service = ws.app.state.streaming_speech
    origin = ws.headers.get("origin")
    host = ws.headers.get("host")
    if not service or (origin and origin not in (f"http://{host}", f"https://{host}")):
        await ws.close(code=1008)
        return
    await ws.accept()
    await ws.send_json({"type": "ready"})
    turn = 0
    stream = None
    # Retain at most one turn for a mid-sentence pause that invalidates a preview.
    history = bytearray()
    candidate = None
    attempt = 0
    previous = ""

    async def finalize() -> str:
        # The offline second pass restores punctuation and corrects tentative words.
        if local := ws.app.state.local_speech:
            return await local.finalize_pcm(bytes(history)) if history else ""
        return await service.decode(stream, b"", finish=True)

    try:
        while True:
            msg = await ws.receive()
            if msg["type"] == "websocket.disconnect":
                return
            control = msg.get("text")
            pcm = msg.get("bytes")
            if control == "start" and stream is None:
                turn += 1
                stream = service.model.create_stream()
                history.clear()
                candidate = None
                previous = ""
                attempt = 0
            elif stream is None:
                break
            elif pcm is not None:
                if not pcm or len(pcm) % 2 or len(pcm) > 16384 or len(history) + len(pcm) > 650000:
                    break
                history.extend(pcm)
                if candidate is not None and not ws.app.state.local_speech:
                    continue  # Only trailing silence until resume or end.
                text = await service.decode(stream, pcm)
                if candidate is None and text and text != previous:
                    await ws.send_json({"type": "partial", "turn": turn, "text": text})
                    previous = text
            elif control == "preview" and candidate is None and attempt < 2:
                attempt += 1
                candidate = await finalize()
                await ws.send_json(
                    {"type": "candidate", "turn": turn, "attempt": attempt, "text": candidate}
                )
            elif control == "resume" and candidate is not None:
                candidate = None
                if not ws.app.state.local_speech:
                    stream = service.model.create_stream()
                    previous = await service.decode(stream, bytes(history))
            elif control == "end":
                text = candidate if candidate is not None else await finalize()
                await ws.send_json({"type": "final", "turn": turn, "text": text})
                stream = None
                history.clear()
            else:
                break
        await ws.close(code=1008)
    except WebSocketDisconnect:
        return
