class APIError(Exception):
    """Stable error code consumed by the bilingual clients."""

    def __init__(self, status: int, code: str) -> None:
        super().__init__(code)
        self.status = status
        self.code = code
