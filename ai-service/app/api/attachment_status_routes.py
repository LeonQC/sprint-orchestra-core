"""Can Ask AI read this attachment yet? Per-file ingestion status for one issue, for the issue view.

vectorization-service records every document's progress in `rag.ingestion_status`, but it is
internal-only. This endpoint is the browser's way in: it checks space membership, then asks
vectorization-service about one issue's attachments only.
"""
from __future__ import annotations

from datetime import datetime
from typing import List, Optional

import httpx
from fastapi import APIRouter, HTTPException, Request
from pydantic import Field

from app.api.routes import _CamelModel, _authorize_space_ids
from app.observability import get_request_id

router = APIRouter()

class IngestionStatusClient:
    def __init__(self, base_url: str, timeout: float = 5.0):
        self._client = httpx.AsyncClient(base_url=base_url.rstrip("/"), timeout=timeout)

    async def query(self, **filters) -> dict:
        resp = await self._client.post(
            "/ingestion/status", json=filters, headers={"x-request-id": get_request_id()},
        )
        resp.raise_for_status()
        return resp.json()

    async def aclose(self) -> None:
        await self._client.aclose()


class AttachmentAiStatusRequest(_CamelModel):
    space_id: int = Field(gt=0)
    issue_key: str = Field(min_length=1, max_length=64)


class AttachmentAiStatusOut(_CamelModel):
    attachment_id: int
    #: in_progress | indexed | empty | skipped | failed (deleted rows are left out).
    state: str
    #: While in_progress: fetch | parse | chunk | embed | store.
    stage: Optional[str] = None
    chunk_count: Optional[int] = None
    duration_ms: Optional[int] = None
    error_type: Optional[str] = None
    started_at: Optional[datetime] = None
    updated_at: Optional[datetime] = None


class AttachmentAiStatusResponse(_CamelModel):
    #: Only attachments the worker has started on. A missing one is still waiting in the queue.
    attachments: List[AttachmentAiStatusOut]


def build_status_response(issue_rows: list[dict]) -> AttachmentAiStatusResponse:
    attachments = [
        AttachmentAiStatusOut(
            attachment_id=row["source_id"],
            state=row["state"],
            stage=row.get("stage"),
            chunk_count=row.get("chunk_count"),
            duration_ms=row.get("duration_ms"),
            error_type=row.get("error_type"),
            started_at=row.get("first_seen_at"),
            updated_at=row.get("updated_at"),
        )
        for row in issue_rows
        if row["state"] != "deleted"
    ]
    return AttachmentAiStatusResponse(attachments=attachments)


@router.post("/attachments/ai-status", response_model=AttachmentAiStatusResponse)
async def attachment_ai_status(req: AttachmentAiStatusRequest, request: Request) -> AttachmentAiStatusResponse:
    await _authorize_space_ids(request, [req.space_id])
    client: IngestionStatusClient = request.app.state.ingestion_status
    try:
        issue = await client.query(
            space_ids=[req.space_id], source_types=["attachment"],
            issue_keys=[req.issue_key.strip().upper()], limit=100,
        )
    except Exception as exc:  # noqa: BLE001 - status is optional for the UI; don't leak internals
        raise HTTPException(status_code=502, detail="ingestion status unavailable") from exc
    return build_status_response(issue["rows"])
