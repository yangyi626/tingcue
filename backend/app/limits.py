from urllib.parse import urlsplit

from starlette.datastructures import Headers, MutableHeaders
from starlette.responses import JSONResponse
from starlette.types import ASGIApp, Message, Receive, Scope, Send


class RequestLimits:
    """Enforce byte limits for both Content-Length and chunked requests before JSON parsing."""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http":
            return await self.app(scope, receive, send)

        async def send_response(message: Message) -> None:
            if message["type"] == "http.response.start":
                headers = MutableHeaders(scope=message)
                headers["cache-control"] = "no-store"
                headers["x-content-type-options"] = "nosniff"
            await send(message)

        if scope["method"] != "POST":
            return await self.app(scope, receive, send_response)

        async def reject(status: int, code: str) -> None:
            await JSONResponse({"error": code}, status)(scope, receive, send_response)

        headers = Headers(scope=scope)
        origin = headers.get("origin")
        if origin:
            try:
                host = urlsplit(origin).netloc
            except ValueError:
                host = ""
            if not host or host != headers.get("host"):
                return await reject(403, "origin")

        path = scope["path"]
        audio = path == "/api/transcribe"
        media_type = "audio/wav" if audio else "application/json"
        if headers.get("content-type", "").split(";")[0].lower().strip() != media_type:
            return await reject(415, "invalid")
        limit = 1100000 if audio else 450000 if path.startswith("/api/knowledge/") else 250000
        body = bytearray()
        while True:
            message = await receive()
            if message["type"] == "http.disconnect":
                return
            chunk = message.get("body", b"")
            if len(body) + len(chunk) > limit:
                return await reject(400, "invalid")
            body.extend(chunk)
            if not message.get("more_body"):
                break
        delivered = False

        async def replay() -> Message:
            nonlocal delivered
            if delivered:
                return await receive()
            delivered = True
            return {"type": "http.request", "body": bytes(body), "more_body": False}

        await self.app(scope, replay, send_response)
