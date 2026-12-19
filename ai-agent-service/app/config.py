import math
import os
from dataclasses import dataclass, field


class ModelConfigurationError(ValueError):
    pass


@dataclass(frozen=True)
class Settings:
    java_base_url: str = "http://127.0.0.1:18080"
    internal_token: str = field(default="", repr=False)
    llm_base_url: str = "https://api.openai.com/v1"
    llm_api_key: str = field(default="", repr=False)
    llm_model: str = ""
    llm_proxy: str = ""
    timeout_seconds: float = 4.5
    model_timeout_seconds: float = 1.0

    def __post_init__(self) -> None:
        key, model = self.llm_api_key.strip(), self.llm_model.strip()
        if key and not model:
            raise ModelConfigurationError("LLM_MODEL 必须与 LLM_API_KEY 一起配置且不能为空白")
        if model and not key:
            raise ModelConfigurationError("LLM_API_KEY 必须与 LLM_MODEL 一起配置且不能为空白")
        object.__setattr__(self, "llm_api_key", key)
        object.__setattr__(self, "llm_model", model)

    @property
    def model_enabled(self) -> bool:
        return bool(self.llm_api_key and self.llm_model)

    @classmethod
    def from_env(cls) -> "Settings":
        timeout = positive_seconds("REQUEST_TIMEOUT_SECONDS", cls.timeout_seconds)
        model_timeout = positive_seconds("LLM_TIMEOUT_SECONDS", cls.model_timeout_seconds)
        allow_model = os.getenv("LLM_ENABLED", "1") == "1"
        return cls(
            java_base_url=os.getenv("JAVA_CORE_BASE_URL", cls.java_base_url).rstrip("/"),
            internal_token=os.getenv("INTERNAL_SERVICE_TOKEN", ""),
            llm_base_url=os.getenv("LLM_BASE_URL", cls.llm_base_url).rstrip("/"),
            llm_api_key=os.getenv("LLM_API_KEY", "") if allow_model else "",
            llm_model=os.getenv("LLM_MODEL", "") if allow_model else "",
            llm_proxy=os.getenv("LLM_PROXY", "") if allow_model else "",
            timeout_seconds=min(timeout, cls.timeout_seconds),
            model_timeout_seconds=model_timeout,
        )


def positive_seconds(env_name: str, default: float) -> float:
    value = float(os.getenv(env_name, str(default)))
    if not math.isfinite(value) or value <= 0:
        raise ValueError(f"{env_name} 必须是有限正数")
    return value
