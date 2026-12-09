import asyncio
import unittest
from types import SimpleNamespace

from fastapi import FastAPI
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect

from app.routes import cue
from app.schemas import CueRequest
from app.speech_socket import router


class FakeRecognizer:
    model = SimpleNamespace(create_stream=bytearray)

    async def decode(self, stream, pcm, *, finish=False):
        stream.extend(pcm)
        return str(len(stream))


class StreamProtocolTests(unittest.TestCase):
    def setUp(self):
        app = FastAPI()
        app.include_router(router, prefix="/api")
        app.state.streaming_speech = FakeRecognizer()
        app.state.local_speech = None
        self.client = TestClient(app)
        self.addCleanup(self.client.close)

    def test_revision_and_turn_boundaries(self):
        with self.client.websocket_connect("/api/speech/stream") as ws:
            self.assertEqual(ws.receive_json(), {"type": "ready"})
            ws.send_text("start")
            ws.send_bytes(bytes(80))
            self.assertEqual(ws.receive_json()["type"], "partial")
            ws.send_text("preview")
            self.assertEqual(
                ws.receive_json(), {"type": "candidate", "text": "80", "turn": 1, "attempt": 1}
            )
            ws.send_bytes(bytes(20))
            ws.send_text("resume")
            ws.send_bytes(bytes(60))
            self.assertEqual(ws.receive_json()["text"], "160")
            ws.send_text("preview")
            self.assertEqual(ws.receive_json()["attempt"], 2)
            ws.send_text("end")
            self.assertEqual(ws.receive_json(), {"type": "final", "text": "160", "turn": 1})
            ws.send_text("start")
            ws.send_bytes(bytes(30))
            self.assertEqual(ws.receive_json()["turn"], 2)
            ws.send_text("end")
            self.assertEqual(ws.receive_json(), {"type": "final", "text": "30", "turn": 2})

    def test_rejects_other_origins_and_malformed_pcm(self):
        with self.assertRaises(WebSocketDisconnect):
            with self.client.websocket_connect(
                "/api/speech/stream", headers={"origin": "http://elsewhere.invalid"}
            ):
                pass
        with self.client.websocket_connect("/api/speech/stream") as ws:
            ws.receive_json()
            ws.send_text("start")
            ws.send_bytes(b"x")
            with self.assertRaises(WebSocketDisconnect):
                ws.receive_json()


class SpeculativeCueTests(unittest.IsolatedAsyncioTestCase):
    async def test_disconnect_releases_model_request(self):
        generated, released = asyncio.Event(), asyncio.Event()

        async def complete(*_):
            generated.set()
            try:
                await asyncio.Future()
            finally:
                released.set()

        async def disconnected():
            await generated.wait()
            return {"type": "http.disconnect"}

        result = await asyncio.wait_for(
            cue(
                CueRequest(lang="zh", scene="discussion", transcript="问题"),
                SimpleNamespace(complete=complete),
                SimpleNamespace(
                    receive=disconnected,
                    app=SimpleNamespace(
                        state=SimpleNamespace(preferences=SimpleNamespace(snapshot=""))
                    ),
                ),
            ),
            timeout=1,
        )
        self.assertTrue(released.is_set())
        self.assertEqual(result.cue, "")
