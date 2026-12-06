import logging

from app.logging_config import QuietAccessLogFilter, configure_logging


def _access_record(path: str, status: int) -> logging.LogRecord:
    # Same message and args shape uvicorn.access uses.
    return logging.LogRecord(
        "uvicorn.access", logging.INFO, __file__, 0,
        '%s - "%s %s HTTP/%s" %d', ("10.0.0.1:5000", "GET", path, "1.1", status), None,
    )


def test_probe_and_metrics_requests_are_dropped():
    f = QuietAccessLogFilter()
    assert not f.filter(_access_record("/healthz", 200))
    assert not f.filter(_access_record("/healthz/live", 200))
    assert not f.filter(_access_record("/metrics", 200))


def test_failed_probe_is_still_logged():
    assert QuietAccessLogFilter().filter(_access_record("/healthz", 503))


def test_real_requests_are_kept():
    f = QuietAccessLogFilter()
    assert f.filter(_access_record("/search", 200))
    assert f.filter(_access_record("/healthz-report?x=1", 200))


def test_configure_logging_adds_the_filter_once():
    configure_logging("INFO", json_output=True)
    configure_logging("INFO", json_output=True)
    filters = logging.getLogger("uvicorn.access").filters
    assert sum(isinstance(f, QuietAccessLogFilter) for f in filters) == 1
