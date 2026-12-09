from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

import httpx
from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse
from starlette.exceptions import HTTPException

from . import routes, speech_socket
from .config import Settings
from .errors import APIError
from .limits import RequestLimits
from .providers.deepseek import DeepSeek
from .providers.hermes import Hermes
from .providers.local_speech import LocalSpeech, MacVoice
from .providers.openai import OpenAI
from .providers.preferences import SpeakingPreferences
from .providers.streaming_speech import StreamingSpeech
from .providers.weknora import WeKnora


def create_app(settings: Settings | None = None) -> FastAPI:
    config = settings or Settings()
    is_deepseek = config.ai_provider == "deepseek"
    ai_url = "https://api.deepseek.com/v1/" if is_deepseek else "https://api.openai.com/v1/"

    # A separate client keeps slow or disconnected knowledge requests out of the AI connection pool.
    @asynccontextmanager
    async def lifespan(app: FastAPI) -> AsyncIterator[None]:
        async with (
            httpx.AsyncClient(
                base_url=ai_url, headers={"Authorization": f"Bearer {config.ai_key}"}
            ) as ai,
            httpx.AsyncClient(
                base_url=(config.weknora_url or "http://127.0.0.1:4185").rstrip("/") + "/api/v1/",
                headers={"X-API-Key": config.weknora_api_key.get_secret_value()},
                trust_env=False,
                timeout=4.5,
            ) as kb,
        ):
            app.state.ai = DeepSeek(ai, config) if is_deepseek else OpenAI(ai, config)
            app.state.knowledge = WeKnora(kb, config)
            app.state.preferences = SpeakingPreferences(config.tingcue_hermes_home)
            await app.state.preferences.warm()
            app.state.hermes = Hermes(config)
            local = None
            voice = MacVoice()
            if is_deepseek and config.local_speech_model_dir:
                local = LocalSpeech(config.local_speech_model_dir)
                await voice.synthesize("好", "zh")
            streaming = (
                StreamingSpeech(config.local_stream_model_dir)
                if is_deepseek and config.local_stream_model_dir
                else None
            )
            app.state.streaming_speech = streaming
            app.state.local_speech = local
            app.state.voice = voice
            try:
                yield
            finally:
                await voice.close()
                if streaming:
                    streaming.close()
                if local:
                    local.close()

    app = FastAPI(title="TingCue API", version="1.0.0", lifespan=lifespan)
    app.state.settings = config
    app.add_middleware(RequestLimits)
    for router in (
        routes.common,
        routes.speech if is_deepseek else routes.realtime,
        routes.knowledge,
    ):
        app.include_router(router, prefix="/api")

    @app.exception_handler(APIError)
    async def api_error(request: Request, error: APIError) -> JSONResponse:
        return JSONResponse({"error": error.code}, error.status)

    @app.exception_handler(RequestValidationError)
    async def invalid(request: Request, error: RequestValidationError) -> JSONResponse:
        return JSONResponse({"error": "invalid"}, 400)

    @app.exception_handler(HTTPException)
    async def http_error(request: Request, error: HTTPException) -> JSONResponse:
        return JSONResponse(
            {"error": "missing" if error.status_code == 404 else "invalid"}, error.status_code
        )

    if is_deepseek:
        app.include_router(speech_socket.router, prefix="/api")
    return app
