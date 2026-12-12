import json
from contextlib import asynccontextmanager
from hmac import compare_digest

import httpx
from fastapi import Depends, FastAPI, HTTPException, Request, Response
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse, StreamingResponse

from app.agent import OpenAIComposer, SupportAgent
from app.config import Settings
from app.facade_client import FacadeClient, HttpFacadeClient
from app.schemas import SupportQueryRequest, SupportQueryResponse


def sse(event: str, data: dict) -> str:
    return f"event: {event}\ndata: {json.dumps(data, ensure_ascii=False)}\n\n"


def create_app(settings: Settings | None = None, *, facade: FacadeClient | None = None) -> FastAPI:
    settings = settings or Settings.from_env()

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        # The Java core is internal, so its client never honours proxy environment variables.
        # The model endpoint is usually external and needs LLM_PROXY when the host has no direct route.
        async with httpx.AsyncClient(timeout=settings.timeout_seconds, trust_env=False) as client, \
                httpx.AsyncClient(timeout=settings.model_timeout_seconds, trust_env=False,
                                  proxy=settings.llm_proxy or None) as llm_client:
            active_facade = facade if facade is not None else HttpFacadeClient(
                client, settings.java_base_url, settings.internal_token
            )
            composer = OpenAIComposer(llm_client, settings) if settings.model_enabled else None
            app.state.agent = SupportAgent(active_facade, settings.timeout_seconds, composer,
                                           settings.model_timeout_seconds)
            yield

    app = FastAPI(lifespan=lifespan, docs_url=None, redoc_url=None, openapi_url=None)

    @app.exception_handler(RequestValidationError)
    async def invalid_request(request: Request, exc: RequestValidationError) -> JSONResponse:
        return JSONResponse({"detail": "INVALID_REQUEST"}, status_code=422)

    def admit(request: Request) -> None:
        token = settings.internal_token
        if not token and facade is None:
            raise HTTPException(503, "INTERNAL_SERVICE_UNCONFIGURED")
        if token and not compare_digest(
            request.headers.get("X-Internal-Service-Token", "").encode(), token.encode()
        ):
            raise HTTPException(401, "UNAUTHORIZED")

    def trace_headers(request: Request, body: SupportQueryRequest) -> dict[str, str]:
        for header, expected in (("X-Trace-Id", body.traceId), ("X-Parcel-Scope-Token", body.scopeToken)):
            value = request.headers.get(header)
            if value is not None and value != expected:
                raise HTTPException(400, "INCONSISTENT_REQUEST")
        return {"X-Trace-Id": body.traceId, "Cache-Control": "no-store"}

    @app.get("/health")
    async def health() -> dict[str, str]:
        return {"status": "ok", "mode": "openai-compatible" if settings.model_enabled else "deterministic"}

    @app.post("/api/v1/agent/support/query", dependencies=[Depends(admit)])
    async def query(body: SupportQueryRequest, request: Request, response: Response) -> SupportQueryResponse:
        response.headers.update(trace_headers(request, body))
        return await request.app.state.agent.answer(body)

    @app.post("/api/v1/agent/support/stream", dependencies=[Depends(admit)])
    async def stream(body: SupportQueryRequest, request: Request) -> StreamingResponse:
        headers = trace_headers(request, body)

        async def events():
            yield sse("meta", {"traceId": body.traceId})
            result = await request.app.state.agent.answer(body)
            yield sse("delta", {"text": result.answer})
            yield sse("done", result.model_dump())

        return StreamingResponse(events(), media_type="text/event-stream", headers=headers)

    return app


app = create_app()
