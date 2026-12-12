import math
import os
from dataclasses import dataclass, field


@dataclass(frozen=True)
class Settings:
    java_base_url: str = "http://127.0.0.1:18080"
    internal_token: str = field(default="", repr=False)
    llm_base_url: str = "https://api.openai.com/v1"
    llm_api_key: str = field(default="", repr=False)
    llm_model: str = ""
    llm_proxy: str = ""
    timeout_seconds: float = 4.5

    @classmethod
    def from_env(cls) -> "Settings":
        timeout = float(os.getenv("REQUEST_TIMEOUT_SECONDS", "4.5"))
        if not math.isfinite(timeout) or timeout <= 0:
            raise ValueError("REQUEST_TIMEOUT_SECONDS 必须是有限正数")
        return cls(
            java_base_url=os.getenv("JAVA_CORE_BASE_URL", cls.java_base_url).rstrip("/"),
            internal_token=os.getenv("INTERNAL_SERVICE_TOKEN", ""),
            llm_base_url=os.getenv("LLM_BASE_URL", cls.llm_base_url).rstrip("/"),
            llm_api_key=os.getenv("LLM_API_KEY", ""),
            llm_model=os.getenv("LLM_MODEL", ""),
            llm_proxy=os.getenv("LLM_PROXY", ""),
            timeout_seconds=timeout,
        )
