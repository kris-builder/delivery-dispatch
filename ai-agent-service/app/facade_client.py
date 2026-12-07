from typing import Protocol

import httpx

from app.schemas import Tool


class FacadeUnavailable(Exception):
    pass


class ScopeRejected(Exception):
    pass


class FacadeClient(Protocol):
    async def read(self, tool: Tool, parcel_id: str, scope_token: str, trace_id: str) -> dict: ...


class HttpFacadeClient:
    def __init__(self, client: httpx.AsyncClient, base_url: str, internal_token: str):
        self.client = client
        self.base_url = base_url.rstrip("/")
        self.internal_token = internal_token

    async def read(self, tool: Tool, parcel_id: str, scope_token: str, trace_id: str) -> dict:
        try:
            response = await self.client.get(
                f"{self.base_url}/api/v1/internal/ai-support/parcels/{parcel_id}/{tool}",
                headers={
                    "X-Internal-Service-Token": self.internal_token,
                    "X-Parcel-Scope-Token": scope_token,
                    "X-Trace-Id": trace_id,
                },
            )
            if response.status_code in (403, 404):
                raise ScopeRejected
            response.raise_for_status()
            data = response.json()
            if not isinstance(data, dict):
                raise FacadeUnavailable
            return data
        except (httpx.HTTPError, ValueError) as exc:
            raise FacadeUnavailable from exc


class StubFacadeClient:
    """In-memory responses for an explicitly injected test or evaluation fixture."""

    def __init__(self, responses: dict[Tool, dict | Exception], parcel_id: str = "42"):
        self.responses = responses
        self.parcel_id = parcel_id
        self.calls: list[tuple[Tool, str]] = []

    async def read(self, tool: Tool, parcel_id: str, scope_token: str, trace_id: str) -> dict:
        self.calls.append((tool, parcel_id))
        if parcel_id != self.parcel_id:
            raise ScopeRejected
        result = self.responses.get(tool, {})
        if isinstance(result, Exception):
            raise result
        return result
