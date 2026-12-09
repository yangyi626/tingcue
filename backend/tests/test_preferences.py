import json
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

import httpx
from test_contract import client_for

from app.providers.hermes import PYTHON


@unittest.skipUnless(PYTHON.is_file(), "optional Hermes runtime required for native memory tests")
class PreferenceTests(unittest.IsolatedAsyncioTestCase):
    async def test_profile_survives_restart_and_is_separate_from_notes(self):
        style, new_style = "先讲结论。", "我习惯用短句。"
        fact = "灯塔试点在周五启动。"
        requests = []

        def ai(request):
            requests.append(json.loads(request.content)["messages"])
            return httpx.Response(200, json={"choices": [{"message": {"content": "好"}}]})

        cue = {"scene": "briefing", "lang": "zh", "transcript": "何时启动？", "context": fact}
        with TemporaryDirectory() as tmp:
            profile = Path(tmp)
            async with client_for(ai=ai, profile=profile) as first:
                self.assertEqual((await first.get("/api/preferences")).json(), [])
                await first.post("/api/preferences/suggest", json={"lang": "zh", "text": fact})
                self.assertEqual((await first.get("/api/preferences")).json(), [])
                saved = await first.post("/api/preferences", json={"text": style})
                self.assertEqual(saved.json(), [style])
                self.assertEqual((await first.post("/api/cue", json=cue)).status_code, 200)
            async with client_for(ai=ai, profile=profile) as second:
                await second.post("/api/cue", json=cue)
                payload = json.loads(requests[-1][1]["content"])
                self.assertIn(style, payload["speaking_preferences"])
                self.assertEqual(payload["reference"], fact)
                await second.post("/api/extract", json={"lang": "zh", "transcript": fact})
                self.assertNotIn(style, str(requests[-1]))
                changed = await second.post(
                    "/api/preferences", json={"previous": style, "text": new_style}
                )
                self.assertEqual(changed.json(), [new_style])
                stale = await second.post("/api/preferences", json={"previous": style})
                self.assertEqual(stale.status_code, 409)
                self.assertEqual((profile / "memories/USER.md").read_text().strip(), new_style)
            async with client_for(
                provider="openai",
                profile=profile,
                ai=lambda req: self.realtime(req, new_style, style),
            ) as third:
                result = await third.post(
                    "/api/session",
                    json={"scene": "briefing", "lang": "en", "sdp": "v=0", "context": fact},
                )
                self.assertEqual(result.status_code, 200)
                self.assertEqual(
                    (await third.post("/api/preferences", json={"previous": new_style})).json(), []
                )
            async with client_for(ai=ai, profile=profile) as fourth:
                await fourth.post("/api/cue", json=cue)
                self.assertNotIn("speaking_preferences", json.loads(requests[-1][1]["content"]))

    def realtime(self, req, wanted, removed):
        body = req.content.decode()
        self.assertIn(wanted, body)
        self.assertNotIn(removed, body)
        return httpx.Response(200, text="sdp-answer")
