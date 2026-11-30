"""Each log line carries the request id, so lines from one request can be grouped in CloudWatch."""
import json
import logging

from app.logging_config import JsonFormatter, RequestIdFilter
from app.observability import _request_id


def _line(message: str) -> dict:
    record = logging.LogRecord("app.test", logging.INFO, __file__, 1, message, (), None)
    RequestIdFilter().filter(record)
    return json.loads(JsonFormatter().format(record))


def test_log_line_inside_a_request_carries_its_id():
    token = _request_id.set("a1b2c3d4e5f6")
    try:
        line = _line("route selected")
    finally:
        _request_id.reset(token)

    assert line["request_id"] == "a1b2c3d4e5f6"


def test_log_line_outside_a_request_says_so():
    assert _line("startup")["request_id"] == "-"
