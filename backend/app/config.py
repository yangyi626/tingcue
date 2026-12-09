from pathlib import Path
from typing import Literal

from pydantic import SecretStr
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=Path(__file__).resolve().parents[1] / ".env",
        env_file_encoding="utf-8",
        extra="ignore",
    )

    tingcue_hermes_home: Path = Path(__file__).resolve().parents[1] / ".runtime/hermes/profile"
    ai_provider: Literal["deepseek", "openai"] = "deepseek"
    deepseek_api_key: SecretStr = SecretStr("")
    local_stream_model_dir: Path | None = None
    local_speech_model_dir: Path | None = None
    deepseek_model: str = "deepseek-flash"
    openai_api_key: SecretStr = SecretStr("")
    realtime_model: str = "gpt-realtime"
    notes_model: str = "gpt-4.1-mini"
    weknora_url: str = ""
    weknora_kb_id: str = ""
    weknora_api_key: SecretStr = SecretStr("")

    @property
    def ai_key(self) -> str:
        key = self.deepseek_api_key if self.ai_provider == "deepseek" else self.openai_api_key
        return key.get_secret_value()
