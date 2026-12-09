import asyncio
import json
import unittest
from contextlib import asynccontextmanager
from pathlib import Path
from unittest.mock import AsyncMock
from uuid import uuid4

import httpx
from pydantic import SecretStr

from app.config import Settings
from app.main import create_app
from app.providers.deepseek import DeepSeek
from app.providers.openai import OpenAI
from app.providers.weknora import WeKnora


@asynccontextmanager
async def client_for(
    provider="deepseek",
    *,
    ai=None,
    kb=None,
    key="test",
    local=None,
    voice=None,
    profile=Path("/nonexistent/tingcue-test-profile"),
):
    # The suite is hermetic, including on a workstation with real local credentials.
    settings = Settings.model_construct(
        tingcue_hermes_home=profile,
        ai_provider=provider,
        deepseek_api_key=SecretStr(key),
        openai_api_key=SecretStr(key),
        weknora_url="http://example.invalid",
        weknora_kb_id="test",
        weknora_api_key=SecretStr("kb"),
    )
    app = create_app(settings)

    def unexpected(request):
        raise AssertionError(f"Unexpected upstream {request.method} {request.url.path}")

    async with (
        app.router.lifespan_context(app),
        httpx.AsyncClient(
            base_url="https://ai.invalid/v1/", transport=httpx.MockTransport(ai or unexpected)
        ) as upstream,
        httpx.AsyncClient(
            base_url="http://kb.invalid/api/v1/", transport=httpx.MockTransport(kb or unexpected)
        ) as knowledge,
        httpx.AsyncClient(base_url="http://test", transport=httpx.ASGITransport(app=app)) as client,
    ):
        adapter = DeepSeek if provider == "deepseek" else OpenAI
        app.state.ai = adapter(upstream, settings)
        app.state.knowledge = WeKnora(knowledge, settings)
        app.state.local_speech = local
        app.state.voice = voice
        yield client


class ContractTests(unittest.IsolatedAsyncioTestCase):
    async def test_invalid_input_errors_and_chunked_limit(self):
        async with client_for() as client:
            self.assertEqual(
                (await client.get("/api/status")).json(), {"ready": True, "provider": "deepseek"}
            )
            for path, args, status, code in [
                ("/api/cue", {"json": {"lang": "fr"}}, 400, "invalid"),
                ("/api/cue", {"content": "plain"}, 415, "invalid"),
                (
                    "/api/cue",
                    {"json": {}, "headers": {"Origin": "https://elsewhere.invalid"}},
                    403,
                    "origin",
                ),
                (
                    "/api/transcribe",
                    {"content": b"invalid", "headers": {"Content-Type": "audio/wav"}},
                    400,
                    "invalid",
                ),
            ]:
                with self.subTest(path=path, status=status):
                    result = await client.post(path, **args)
                    self.assertEqual((result.status_code, result.json()), (status, {"error": code}))

            async def chunks():
                for _ in range(3):
                    yield b" " * 100000

            r = await client.post(
                "/api/cue", content=chunks(), headers={"Content-Type": "application/json"}
            )
            self.assertEqual(r.status_code, 400)
            self.assertEqual(r.headers["cache-control"], "no-store")

    async def test_local_speech_routes_and_fallback(self):
        local = AsyncMock()
        local.transcribe.side_effect = ["你好", "", None]

        def cloud(request):
            if request.url.path.endswith("/tools/asr"):
                return httpx.Response(200, json={"text": "fallback"})
            return httpx.Response(200, content=b"cloud voice")

        voice = AsyncMock()
        voice.synthesize.side_effect = [b"local voice", None]
        async with client_for(ai=cloud, local=local, voice=voice) as client:
            for expected in ("你好", "", "fallback"):
                result = await client.post(
                    "/api/transcribe",
                    content=b"RIFF" + bytes(4) + b"WAVE" + bytes(32),
                    headers={"Content-Type": "audio/wav"},
                )
                self.assertEqual(result.json(), {"text": expected})
            for expected in (b"local voice", b"cloud voice"):
                result = await client.post("/api/speak", json={"lang": "zh", "text": "你好"})
                self.assertEqual(result.content, expected)
                voice.synthesize.assert_called_with("你好", "zh")

    async def test_no_key(self):
        async with client_for(key="") as client:
            r = await client.post("/api/speak", json={"lang": "en", "text": "test"})
            self.assertEqual((r.status_code, r.json()), (503, {"error": "noKey"}))

    async def test_stale_background_knowledge_does_not_block_cue(self):
        started, unblock = asyncio.Event(), asyncio.Event()

        async def knowledge(request):
            started.set()
            await unblock.wait()
            return httpx.Response(503)

        def answer(request):
            data = json.loads(request.content)
            self.assertIn("Mandarin Chinese", data["messages"][0]["content"])
            self.assertEqual(json.loads(data["messages"][1]["content"])["reference"], "reference")
            return httpx.Response(200, json={"choices": [{"message": {"content": "[WAIT]"}}]})

        async with client_for(ai=answer, kb=knowledge) as client:
            recall = asyncio.create_task(
                client.post("/api/knowledge/recall", json={"topic": "", "scene": "speech"})
            )
            try:
                await asyncio.wait_for(started.wait(), 2)
                cue = await asyncio.wait_for(
                    client.post(
                        "/api/cue",
                        json={
                            "lang": "zh",
                            "scene": "briefing",
                            "transcript": "你好",
                            "context": "reference",
                        },
                    ),
                    2,
                )
                self.assertEqual(cue.json(), {"cue": ""})
                self.assertFalse(recall.done())
            finally:
                unblock.set()
                result = await recall
            self.assertEqual(
                (result.status_code, result.json()), (503, {"error": "knowledgeOffline"})
            )

    async def test_library_page_returns_full_notes_and_session_identity(self):
        session_id = str(uuid4())
        title = f"TingCue · discussion · Roadmap · June · 2026-06-12 · {session_id}"
        text = "决定先做语音。" * 300

        def serve(request):
            if request.url.path.endswith("/knowledge"):
                self.assertEqual(request.url.params["page"], "2")
                return httpx.Response(
                    200,
                    json={
                        "data": [
                            {"id": "archived", "title": title},
                            {"id": "unrelated", "title": "Another document"},
                        ]
                    },
                )
            self.assertTrue(request.url.path.endswith("/knowledge/archived"))
            return httpx.Response(200, json={"data": {"metadata": {"content": text}}})

        async with client_for(kb=serve) as client:
            r = await client.get("/api/knowledge/notes?page=2")
            self.assertEqual(
                r.json(),
                {
                    "notes": [
                        {
                            "session_id": session_id,
                            "knowledge_id": "archived",
                            "scene": "discussion",
                            "topic": "Roadmap · June",
                            "day": "2026-06-12",
                            "note": text,
                        }
                    ],
                    "next_page": None,
                },
            )
            self.assertEqual((await client.get("/api/knowledge/notes?page=0")).status_code, 400)

    async def test_concurrent_save_and_recall(self):
        docs = []

        async def serve(request):
            await asyncio.sleep(0.005)
            if request.method == "POST":
                payload = json.loads(request.content)
                docs.append(
                    {
                        "id": "saved",
                        "title": payload["title"],
                        "metadata": {"content": payload["content"]},
                    }
                )
                return httpx.Response(201, json={"data": docs[0]})
            return httpx.Response(200, json={"data": docs})

        async with client_for(kb=serve) as client:
            note = {
                "id": str(uuid4()),
                "topic": "testing",
                "scene": "discussion",
                "started": 0,
                "note": "note",
            }
            saved = await asyncio.gather(
                *(client.post("/api/knowledge/save", json=note) for _ in range(3))
            )
            self.assertTrue(all(r.json() == {"id": "saved"} for r in saved))
            self.assertEqual(len(docs), 1)
            refs = (
                await client.post(
                    "/api/knowledge/recall", json={"topic": "testing", "scene": "speech"}
                )
            ).json()["notes"]
            self.assertEqual(
                refs,
                [
                    {
                        "id": "saved",
                        "title": "TingCue · discussion · testing · 1970-01-01",
                        "text": "note",
                    }
                ],
            )

    async def test_openai_session_and_extract(self):
        def serve(request):
            if request.url.path.endswith("/calls"):
                self.assertIn("multipart/form-data", request.headers["content-type"])
                self.assertIn(b'name="sdp"', request.content)
                self.assertIn(b"English", request.content)
                return httpx.Response(200, text="v=0 answer")
            self.assertFalse(json.loads(request.content)["store"])
            return httpx.Response(
                200, json={"output": [{"content": [{"type": "output_text", "text": "Note"}]}]}
            )

        async with client_for("openai", ai=serve) as client:
            r = await client.post(
                "/api/session", json={"scene": "speech", "lang": "en", "sdp": "v=0 offer"}
            )
            self.assertEqual((r.text, r.headers["content-type"]), ("v=0 answer", "application/sdp"))
            self.assertEqual(
                (await client.post("/api/extract", json={"lang": "en", "transcript": "Hi"})).json(),
                {"note": "Note"},
            )
            self.assertEqual((await client.post("/api/cue", json={})).status_code, 404)

    async def test_ai_failure_codes(self):
        for status, code in [
            (401, "keyDenied"),
            (402, "balance"),
            (429, "busy"),
            (500, "provider"),
        ]:

            def fail(request, status=status):
                return httpx.Response(status)

            async with client_for(ai=fail) as client:
                r = await client.post("/api/speak", json={"text": "test", "lang": "en"})
                self.assertEqual((r.status_code, r.json()), (502, {"error": code}))
