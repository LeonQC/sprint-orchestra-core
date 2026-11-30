"""One request id across jira-backend -> Kafka -> vectorization-service, and in every log line."""
import asyncio
import json
import logging
from types import SimpleNamespace

from app.config import Settings
from app.kafka.consumer import IngestionConsumer
from app.logging_config import JsonFormatter, RequestIdFilter
from app.observability import get_request_id, reset_request_id, set_request_id

ISSUE = {
    "eventId": "e1", "eventType": "issue_upserted", "emittedAt": "2026-03-01T00:00:00Z",
    "issueId": 1, "issueKey": "X-1", "spaceId": 1, "title": "t", "description": "d",
}


class RecordingPipeline:
    """Remembers which request id was active while the event was handled."""

    def __init__(self):
        self.lock = asyncio.Lock()
        self.seen_request_id = None

    async def handle_issue(self, msg):
        self.seen_request_id = get_request_id()


def _handle(headers):
    record = SimpleNamespace(
        value=json.dumps(ISSUE).encode(), offset=0, topic="jira.content.ingestion", partition=0,
        headers=headers,
    )
    pipeline = RecordingPipeline()
    consumer = IngestionConsumer(Settings(embedding_provider="fake"), pipeline)
    asyncio.run(consumer._process(record))
    return pipeline.seen_request_id


def test_event_is_handled_under_jira_backends_request_id():
    assert _handle([("x-request-id", b"a1b2c3d4e5f6")]) == "a1b2c3d4e5f6"


def test_event_without_the_header_gets_its_own_id():
    request_id = _handle([])
    assert len(request_id) == 12 and request_id != "-"


def test_json_log_line_carries_the_request_id():
    token = set_request_id("a1b2c3d4e5f6")
    try:
        record = logging.LogRecord("app.test", logging.INFO, __file__, 1, "indexed", (), None)
        RequestIdFilter().filter(record)
        line = json.loads(JsonFormatter().format(record))
    finally:
        reset_request_id(token)

    assert line["request_id"] == "a1b2c3d4e5f6"
