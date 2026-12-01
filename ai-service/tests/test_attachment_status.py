from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.api.attachment_status_routes import build_status_response, router
from app.auth.space_membership import SpaceMembershipError


def _row(source_id, state, **extra):
    return {"source_id": source_id, "state": state, **extra}


def test_maps_rows_and_leaves_out_deleted_attachments():
    response = build_status_response(
        [
            _row(1, "indexed", chunk_count=14, duration_ms=38000),
            _row(2, "in_progress", stage="parse"),
            _row(3, "deleted"),
        ],
    )

    assert [(a.attachment_id, a.state, a.stage) for a in response.attachments] == [
        (1, "indexed", None),
        (2, "in_progress", "parse"),
    ]


class _FakeStatusClient:
    def __init__(self):
        self.calls = []

    async def query(self, **filters):
        self.calls.append(filters)
        return {"rows": [_row(5, "failed", error_type="ParseError")]}


class _Membership:
    def __init__(self, allowed):
        self.allowed = allowed

    async def validate(self, user_id, username, space_ids):
        if any(s not in self.allowed for s in space_ids):
            raise SpaceMembershipError(user_id, space_ids)


def _client(allowed, status_client):
    app = FastAPI()
    app.include_router(router)
    app.state.space_membership = _Membership(allowed)
    app.state.ingestion_status = status_client
    return TestClient(app)


def test_route_returns_camel_case_status_for_one_issue():
    status_client = _FakeStatusClient()

    resp = _client({7}, status_client).post(
        "/attachments/ai-status", json={"spaceId": 7, "issueKey": "atc-72"},
    )

    assert resp.status_code == 200
    body = resp.json()
    assert body["attachments"][0]["attachmentId"] == 5
    assert body["attachments"][0]["errorType"] == "ParseError"
    assert status_client.calls == [
        {"space_ids": [7], "source_types": ["attachment"], "issue_keys": ["ATC-72"], "limit": 100},
    ]


def test_route_rejects_a_space_the_user_is_not_in():
    resp = _client({1}, _FakeStatusClient()).post(
        "/attachments/ai-status", json={"spaceId": 7, "issueKey": "ATC-72"},
    )

    assert resp.status_code == 403


def test_route_returns_502_when_vectorization_service_is_down():
    class _Down:
        async def query(self, **filters):
            raise ConnectionError("unreachable")

    resp = _client({7}, _Down()).post("/attachments/ai-status", json={"spaceId": 7, "issueKey": "ATC-72"})

    assert resp.status_code == 502
