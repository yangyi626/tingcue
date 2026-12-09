from typing import Annotated, Literal

from pydantic import BaseModel, Field, StringConstraints, model_validator

Language = Literal["zh", "en"]
Scene = Literal["discussion", "briefing", "speech"]
Topic = Annotated[str, Field(max_length=100)]
Transcript = Annotated[
    str, StringConstraints(strip_whitespace=True, min_length=1, max_length=90000)
]


class ExtractRequest(BaseModel):
    lang: Language
    transcript: Transcript


class CueRequest(ExtractRequest):
    scene: Scene
    context: str = ""


class SpeechRequest(BaseModel):
    lang: Language
    text: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=2200)]


class RealtimeRequest(BaseModel):
    lang: Language
    scene: Scene
    context: str = ""
    sdp: str = Field(pattern=r"^v=0")


class RecallRequest(BaseModel):
    scene: Scene
    topic: Topic


class ArchiveRequest(RecallRequest):
    id: str = Field(pattern=r"^[a-fA-F0-9-]{36}$")
    started: int = Field(ge=0, lt=8640000000000000, strict=True)
    note: Transcript


class Reference(BaseModel):
    id: str
    title: str
    text: str


class References(BaseModel):
    notes: list[Reference]


class LibraryNote(BaseModel):
    session_id: str
    knowledge_id: str
    topic: str
    scene: Scene
    day: str
    note: str


class LibraryPage(BaseModel):
    notes: list[LibraryNote]
    next_page: int | None


class Status(BaseModel):
    streaming_asr: bool | None = None
    ready: bool
    provider: Literal["deepseek", "openai"]


class SavedNote(BaseModel):
    id: str


class Transcription(BaseModel):
    text: str


class Cue(BaseModel):
    cue: str


class Note(BaseModel):
    note: str


class PreparationRequest(RecallRequest):
    lang: Language
    selected: Reference | None = None


class PreparationItem(BaseModel):
    text: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=900)]
    source: int = Field(ge=1, strict=True)
    quote: Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=850)]


class PreparationDraft(BaseModel):
    opening: PreparationItem
    questions: list[PreparationItem] = Field(min_length=2, max_length=2)


class Preparation(PreparationDraft):
    sources: list[Reference]


PreferenceText = Annotated[
    str, StringConstraints(strip_whitespace=True, min_length=1, max_length=1375)
]


class PreferenceChange(BaseModel):
    previous: PreferenceText | None = None
    text: PreferenceText | None = None

    @model_validator(mode="after")
    def require_edit(self):
        if self.previous is None and self.text is None:
            raise ValueError("Missing preference")
        return self
