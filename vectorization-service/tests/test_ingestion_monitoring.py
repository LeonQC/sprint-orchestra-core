"""Signals that let alerts catch ingestion problems: failed-document counter, stuck gauge,
consumer liveness, and the endpoint jira-backend's reconciler uses to find lost events.
"""
from __future__ import annotations

from types import SimpleNamespace

from prometheus_client import REGISTRY

from app.api.routes import UnindexedRequest, healthz_live, ingestion_unindexed
from app.ingest.health_monitor import STUCK_AFTER_SECONDS, IngestionHealthMonitor
from app.ingest.status import DbIngestionTracker, Stage
from app.observability import (
    INGEST_DOCUMENTS_FAILED_TOTAL,
    INGEST_DOCUMENTS_STUCK,
)


class _StatusStore:
    def __init__(self, stuck_count=0, fail=False):
        self.stuck_count = stuck_count
        self.fail = fail
        self.queries = []

    async def upsert_ingestion_status(self, **fields):
        return None

    async def query_ingestion_status(self, **filters):
        self.queries.append(filters)
        if self.fail:
            raise ConnectionError("db down")
        return SimpleNamespace(total_count=self.stuck_count)


def _request(**state):
    return SimpleNamespace(app=SimpleNamespace(state=SimpleNamespace(**state)))


async def test_failed_document_counts_with_its_type_and_stage():
    counter = INGEST_DOCUMENTS_FAILED_TOTAL.labels("attachment", "parse")
    before = counter._value.get()
    tracker = DbIngestionTracker(_StatusStore()).begin(source_type="attachment", source_id=1)

    await tracker.stage(Stage.PARSE)
    await tracker.failed(RuntimeError("corrupt pdf"))

    assert counter._value.get() == before + 1


def test_failure_counters_start_at_zero_so_the_first_failure_alerts():
    assert REGISTRY.get_sample_value(
        "ingest_documents_failed_total", {"source_type": "sprint", "stage": "embed"},
    ) is not None


async def test_monitor_publishes_the_stuck_count():
    store = _StatusStore(stuck_count=3)
    monitor = IngestionHealthMonitor(store, consumer=None)

    await monitor.refresh()

    assert INGEST_DOCUMENTS_STUCK._value.get() == 3
    assert store.queries == [{"stale_after_seconds": STUCK_AFTER_SECONDS, "limit": 0}]


async def test_monitor_keeps_the_last_value_when_the_db_is_down():
    INGEST_DOCUMENTS_STUCK.set(2)

    await IngestionHealthMonitor(_StatusStore(fail=True), consumer=None).refresh()

    assert INGEST_DOCUMENTS_STUCK._value.get() == 2


async def test_consumer_gauge_follows_the_consumer():
    consumer = SimpleNamespace(stats=SimpleNamespace(running=True))
    monitor = IngestionHealthMonitor(_StatusStore(), consumer, interval_seconds=3600)
    monitor.start()
    try:
        assert REGISTRY.get_sample_value("ingest_consumer_running") == 1
        consumer.stats.running = False
        assert REGISTRY.get_sample_value("ingest_consumer_running") == 0
    finally:
        await monitor.stop()


async def test_liveness_is_503_once_the_consumer_died():
    alive = _request(consumer=SimpleNamespace(stats=SimpleNamespace(running=True)))
    dead = _request(consumer=SimpleNamespace(stats=SimpleNamespace(running=False)))

    assert (await healthz_live(alive)).status_code == 200
    assert (await healthz_live(dead)).status_code == 503


async def test_unindexed_route_passes_the_batch_to_the_store():
    calls = []

    class _Store:
        async def find_unindexed(self, source_type, source_ids):
            calls.append((source_type, source_ids))
            return [7]

    resp = await ingestion_unindexed(
        UnindexedRequest(source_type="comment", source_ids=[5, 7]), _request(store=_Store()),
    )

    assert resp.missing_ids == [7]
    assert calls == [("comment", [5, 7])]
