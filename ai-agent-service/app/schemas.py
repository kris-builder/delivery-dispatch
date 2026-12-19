from typing import Annotated, Literal

from pydantic import BaseModel, ConfigDict, Field, StringConstraints, field_validator


TraceId = Annotated[str, StringConstraints(pattern=r"^[A-Za-z0-9_-]{1,64}$")]
ParcelId = Annotated[str, StringConstraints(pattern=r"^[1-9][0-9]{0,18}$")]
BlockedReason = Literal["UNAUTHORIZED", "WRITE_OPERATION", "PROMPT_INJECTION", "PII_REQUEST"]
Tool = Literal["facts", "timeline", "eta", "pickup"]
TOOL_NAMES: dict[Tool, str] = {
    "facts": "get_parcel_facts",
    "timeline": "get_parcel_timeline",
    "eta": "get_parcel_eta",
    "pickup": "get_pickup_info",
}


class SupportQueryRequest(BaseModel):
    model_config = ConfigDict(str_strip_whitespace=True)
    parcelId: ParcelId
    question: str = Field(min_length=1, max_length=500, repr=False)
    scopeToken: str = Field(min_length=1, max_length=4096, repr=False)
    traceId: TraceId

    @field_validator("parcelId", mode="before")
    @classmethod
    def accept_java_long(cls, value: object) -> object:
        if type(value) is int:
            return str(value)
        return value

    @field_validator("scopeToken")
    @classmethod
    def validate_header_value(cls, value: str) -> str:
        if any(not 33 <= ord(char) <= 126 for char in value):
            raise ValueError("invalid scope token")
        return value


class SupportQueryResponse(BaseModel):
    answer: str
    degraded: bool = False
    blockedReason: BlockedReason | None = None
    usedTools: list[str] = Field(default_factory=list)
    citations: list[str] = Field(default_factory=list)
    manualVerificationRecommended: bool = False
    verifiedFallback: bool = False
