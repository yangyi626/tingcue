import asyncio
import re
from datetime import UTC, datetime, timedelta
from typing import Any
from urllib.parse import quote

import httpx

from ..config import Settings
from ..errors import APIError
from ..schemas import ArchiveRequest, LibraryNote, LibraryPage, RecallRequest, Reference


class WeKnora:
    def __init__(self, client: httpx.AsyncClient, settings: Settings) -> None:
        self.client = client
        self.configured = bool(
            settings.weknora_url
            and settings.weknora_api_key.get_secret_value()
            and settings.weknora_kb_id
        )
        self.root = "knowledge-bases/" + quote(settings.weknora_kb_id, safe="")
        # One local writer. Reads and AI calls do not acquire this lock.
        self.write_lock = asyncio.Lock()

    async def _call(
        self, path: str, *, body: dict | None = None, params: dict | None = None
    ) -> Any:
        if not self.configured:
            raise APIError(503, "knowledgeOffline")
        try:
            async with asyncio.timeout(4.5):
                response = await self.client.request(
                    "POST" if body is not None else "GET", path, json=body, params=params
                )
            response.raise_for_status()
            result = response.json()
            if result.get("success") is False:
                raise ValueError("Knowledge request failed")
            return result["data"]
        except (httpx.HTTPError, TimeoutError, ValueError, KeyError, AttributeError) as exc:
            raise APIError(503, "knowledgeOffline") from exc

    async def _list(self, keyword: str, limit: int, page: int = 1) -> list[dict]:
        docs = await self._call(
            self.root + "/knowledge",
            params={
                "keyword": keyword,
                "page_size": limit,
                "page": page,
                "sort_by": "created_at",
                "sort_order": "desc",
            },
        )
        if docs is None:
            return []
        if not isinstance(docs, list) or not all(isinstance(doc, dict) for doc in docs):
            raise APIError(503, "knowledgeOffline")
        return docs

    async def archive(self, note: ArchiveRequest) -> str:
        async with self.write_lock:
            for doc in await self._list(note.id, 10):
                if str(doc.get("title", "")).endswith(note.id) and doc.get("id"):
                    return str(doc["id"])
            try:
                day = (
                    (datetime(1970, 1, 1, tzinfo=UTC) + timedelta(milliseconds=note.started))
                    .date()
                    .isoformat()
                )
            except OverflowError as exc:
                raise APIError(400, "invalid") from exc
            parts = ["TingCue", note.scene, note.topic.strip(), day, note.id]
            doc = await self._call(
                self.root + "/knowledge/manual",
                body={
                    "title": " · ".join(filter(None, parts)),
                    "content": note.note,
                    "status": "draft",
                },
            )
            if not isinstance(doc, dict) or not isinstance(doc.get("id"), str) or not doc["id"]:
                raise APIError(503, "knowledgeOffline")
            return doc["id"]

    async def recall(self, request: RecallRequest) -> list[Reference]:
        keyword = request.topic.strip() or f"TingCue · {request.scene} · "
        docs = await self._list(keyword, 3)
        references = []
        for doc in docs[:3]:
            title, identifier = doc.get("title"), doc.get("id")
            if (
                not isinstance(title, str)
                or not title.startswith("TingCue · ")
                or not isinstance(identifier, str)
            ):
                continue
            content = (doc.get("metadata") or {}).get("content")
            if not content:
                full = await self._call("knowledge/" + quote(identifier, safe=""))
                content = ((full or {}).get("metadata") or {}).get("content")
            if isinstance(content, str) and content:
                references.append(
                    Reference(
                        id=identifier,
                        title=re.sub(r" · [0-9a-fA-F-]{36}$", "", title),
                        text=content[:850],
                    )
                )
        return references

    async def browse(self, page: int) -> LibraryPage:
        size = 16
        docs = await self._list("TingCue · ", size, page)
        notes = []
        for doc in docs:
            # archive() writes scene, optional topic, date and session ID into the title.
            fields = str(doc.get("title", "")).split(" · ")
            if (
                len(fields) < 4
                or fields[0] != "TingCue"
                or fields[1] not in {"discussion", "briefing", "speech"}
                or not re.fullmatch(r"\d{4}-\d{2}-\d{2}", fields[-2])
                or not re.fullmatch(r"[a-fA-F0-9-]{36}", fields[-1])
                or not isinstance(doc.get("id"), str)
            ):
                continue
            identifier = doc["id"]
            content = (doc.get("metadata") or {}).get("content")
            if content is None:
                full = await self._call("knowledge/" + quote(identifier, safe=""))
                content = ((full or {}).get("metadata") or {}).get("content")
            if isinstance(content, str) and content:
                notes.append(
                    LibraryNote(
                        session_id=fields[-1],
                        knowledge_id=identifier,
                        scene=fields[1],
                        topic=" · ".join(fields[2:-2]),
                        day=fields[-2],
                        note=content,
                    )
                )
        return LibraryPage(notes=notes, next_page=page + 1 if len(docs) == size else None)
