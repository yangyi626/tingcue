import json
import unittest
from pathlib import Path
from unittest.mock import patch

import httpx
from test_contract import client_for

from app.errors import APIError
from app.providers.hermes import Hermes, validate_draft
from app.schemas import Reference


class PreparationTests(unittest.IsolatedAsyncioTestCase):
    source = Reference(id="one", title="排期", text="周五回收数据。")
    item = {"text": "周五回收数据后谁汇总？", "source": 1, "quote": "回收数据"}
    request = {"lang": "zh", "scene": "briefing", "topic": "排期"}

    def test_rejects_unknown_sources_and_fabricated_quotes(self):
        for patch_item in [{"source": 2}, {"quote": "周二发布"}]:
            with self.subTest(patch_item=patch_item), self.assertRaises(APIError):
                validate_draft(
                    json.dumps(
                        {"opening": self.item | patch_item, "questions": [self.item, self.item]}
                    ).encode(),
                    [self.source],
                )

    async def test_recalls_sources_and_binds_excerpt_to_note(self):
        def kb(request):
            self.assertEqual(request.url.params["keyword"], "排期")
            return httpx.Response(
                200,
                json={
                    "data": [
                        {
                            "id": "one",
                            "title": "TingCue · briefing · 排期",
                            "metadata": {"content": self.source.text},
                        }
                    ]
                },
            )

        async def prepare(_self, data, sources, preferences):
            return validate_draft(
                json.dumps({"opening": self.item, "questions": [self.item, self.item]}).encode(),
                sources,
            )

        async with client_for(kb=kb) as client:
            with patch.object(Hermes, "prepare", prepare):
                response = await client.post("/api/preparation", json=self.request)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.json()["sources"][0]["id"], "one")

    async def test_missing_agent_isolated_from_live_cues(self):
        def ai(request):
            return httpx.Response(200, json={"choices": [{"message": {"content": "先说目标。"}}]})

        async with client_for(ai=ai) as client:
            with patch("app.providers.hermes.PYTHON", Path("/missing/tingcue/hermes")):
                prep = await client.post(
                    "/api/preparation", json=self.request | {"selected": self.source.model_dump()}
                )
                self.assertEqual((prep.status_code, prep.json()["error"]), (503, "hermesOffline"))
                cue = await client.post(
                    "/api/cue", json=self.request | {"transcript": "怎么开始？"}
                )
                self.assertEqual(cue.json(), {"cue": "先说目标。"})

    async def test_empty_recall_skips_agent(self):
        async with client_for(kb=lambda req: httpx.Response(200, json={"data": []})) as client:
            result = await client.post("/api/preparation", json=self.request)
            self.assertEqual((result.status_code, result.json()["error"]), (404, "noPrepNotes"))
