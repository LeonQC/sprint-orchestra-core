"""CORS for browsers on another origin (the Amplify frontend on AWS): preflights pass without a token,
and auth failures still carry CORS headers so the browser shows the real 401."""
from fastapi.middleware.cors import CORSMiddleware
from starlette.applications import Starlette
from starlette.responses import JSONResponse
from starlette.routing import Route
from starlette.testclient import TestClient

from app.auth.request_auth import JwtVerifier, RequestAuthMiddleware
from app.main import app as real_app, cors_origins

FRONTEND = "https://main.d1abc.amplifyapp.com"


def _client() -> TestClient:
    async def ask(request):
        return JSONResponse({"ok": True})

    inner = Starlette(routes=[Route("/ask/stream", ask, methods=["POST"])])
    # Same order as app/main.py: CORS outside, auth inside.
    with_auth = RequestAuthMiddleware(
        inner, verifier=JwtVerifier("http://jwks.invalid/jwks.json", "jira-agentic-ai"), internal_token="t" * 32,
    )
    with_cors = CORSMiddleware(
        with_auth,
        allow_origins=[FRONTEND],
        allow_methods=["GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"],
        # The real app's list, so a header the frontend sends can't be missing here but allowed in the test.
        allow_headers=real_app.user_middleware[0].kwargs["allow_headers"],
    )
    return TestClient(with_cors)


def _preflight(origin: str, headers: str = "authorization,content-type"):
    return _client().options("/ask/stream", headers={
        "Origin": origin,
        "Access-Control-Request-Method": "POST",
        "Access-Control-Request-Headers": headers,
    })


def test_preflight_from_allowed_origin_passes_without_token():
    resp = _preflight(FRONTEND)
    assert resp.status_code == 200
    assert resp.headers["access-control-allow-origin"] == FRONTEND


def test_preflight_for_a_follow_up_question_allows_traceparent():
    # The second Ask AI question in a conversation sends the first one's traceparent.
    resp = _preflight(FRONTEND, "authorization,content-type,traceparent")
    assert resp.status_code == 200
    assert "traceparent" in resp.headers["access-control-allow-headers"].lower()


def test_preflight_from_other_origin_is_refused():
    resp = _preflight("https://evil.example.com")
    assert resp.status_code == 400
    assert "access-control-allow-origin" not in resp.headers


def test_unauthenticated_request_still_has_cors_headers():
    resp = _client().post("/ask/stream", headers={"Origin": FRONTEND}, json={})
    assert resp.status_code == 401
    assert resp.headers["access-control-allow-origin"] == FRONTEND


def test_cors_wraps_auth_in_the_real_app():
    # Starlette puts the last-added middleware first; CORS must be outermost.
    assert real_app.user_middleware[0].cls is CORSMiddleware


def test_cors_origins_parsing():
    assert cors_origins("") == []
    assert cors_origins(" https://a.example , https://b.example ,") == ["https://a.example", "https://b.example"]
