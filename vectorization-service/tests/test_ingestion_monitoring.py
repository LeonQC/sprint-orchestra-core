"""Signals that let alerts catch ingestion problems: failed-document counter, stuck gauge,
consumer liveness, and the endpoints jira-backend's reconciler uses to find lost events.
"""
from __future__ import annotations

from datetime import datetime, timezone
import asyncio
from types import SimpleNamespace

from prometheus_client import REGISTRY

from app.api.routes import (
    EditedSource,
    IndexedIdsRequest,
    OutdatedRequest,
    RemoveRequest,
    UnindexedRequest,
    healthz_live,
    ingestion_indexed_ids,
    ingestion_outdated,
    ingestion_remove,
    ingestion_unindexed,
)
from app.ingest.health_monitor import MAX_LISTED, STUCK_AFTER_SECONDS, IngestionHealthMonitor
from app.ingest.pipeline import comment_label, issue_label
from app.ingest.status import DbIngestionTracker, Stage
from app.models import CommentIngestionMessage
from app.observability import INGEST_DOCUMENTS_FAILED_TOTAL


def _status_row(source_id, **overrides):
    row = dict(source_type="attachment", source_id=source_id, issue_key="ATC-72", source_label="spec.pdf",
               stage="parse", error_type="ConversionError")
    row.update(overrides)
    return SimpleNamespace(**row)


class _StatusStore:
    def __init__(self, failed=(), stuck=(), fail=False):
        self.failed = list(failed)
        self.stuck = list(stuck)
        self.fail = fail
        self.queries = []

    async def upsert_ingestion_status(self, **fields):
        return None

    async def query_ingestion_status(self, **filters):
        self.queries.append(filters)
        if self.fail:
            raise ConnectionError("db down")
        if "stale_after_seconds" in filters:
            return SimpleNamespace(total_count=len(self.stuck), rows=self.stuck)
        total = getattr(self, "failed_total", len(self.failed))
        return SimpleNamespace(total_count=total, rows=self.failed)


def _listed():
    """The documents the needs-attention gauge currently reports, as label dicts."""
    return [
        sample.labels
        for metric in REGISTRY.collect() if metric.name == "ingest_document_needs_attention"
        for sample in metric.samples if sample.value == 1
    ]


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


async def test_monitor_lists_each_document_that_needs_attention():
    store = _StatusStore(
        failed=[_status_row(5)],
        stuck=[_status_row(6, source_type="comment", source_label='comment by Alice (Nov 1): "Still waiting…"', issue_key="ATC-9",
                           stage="embed", error_type=None)],
    )

    await IngestionHealthMonitor(store, consumer=None).refresh()

    assert sorted(_listed(), key=lambda labels: labels["source_id"]) == [
        {"problem": "failed", "source_type": "attachment", "source_id": "5", "issue_key": "ATC-72",
         "name": "spec.pdf", "stage": "parse", "error": "ConversionError"},
        {"problem": "stuck", "source_type": "comment", "source_id": "6", "issue_key": "ATC-9",
         "name": 'comment by Alice (Nov 1): "Still waiting…"', "stage": "embed", "error": ""},
    ]
    assert store.queries == [
        {"states": ["failed"], "limit": MAX_LISTED},
        {"stale_after_seconds": STUCK_AFTER_SECONDS, "limit": MAX_LISTED},
    ]


async def test_a_fixed_document_drops_off_the_list():
    store = _StatusStore(failed=[_status_row(5), _status_row(7, source_label="notes.txt")])
    monitor = IngestionHealthMonitor(store, consumer=None)
    await monitor.refresh()

    store.failed = [_status_row(7, source_label="notes.txt")]  # 5 was re-uploaded and indexed
    await monitor.refresh()

    assert [labels["source_id"] for labels in _listed()] == ["7"]


async def test_monitor_keeps_the_last_list_when_the_db_is_down():
    await IngestionHealthMonitor(_StatusStore(failed=[_status_row(5)]), consumer=None).refresh()

    await IngestionHealthMonitor(_StatusStore(fail=True), consumer=None).refresh()

    assert [labels["source_id"] for labels in _listed()] == ["5"]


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


async def test_outdated_route_passes_ids_with_their_edit_times():
    calls = []

    class _Store:
        async def find_outdated(self, source_type, source_ids, source_updated_at):
            calls.append((source_type, source_ids, source_updated_at))
            return [9]

    edited = datetime(2026, 11, 29, 10, 5, tzinfo=timezone.utc)
    resp = await ingestion_outdated(
        OutdatedRequest(source_type="comment", sources=[EditedSource(source_id=9, updated_at=edited)]),
        _request(store=_Store()),
    )

    assert resp.outdated_ids == [9]
    assert calls == [("comment", [9], [edited])]


def test_comment_label_says_who_when_and_how_it_starts():
    msg = CommentIngestionMessage(
        event_id="e", event_type="comment_upserted", emitted_at=datetime.now(timezone.utc),
        comment_id=1, issue_id=2, issue_key="ST3-12", space_id=6, author_name="Alice",
        created_at=datetime(2026, 11, 1, tzinfo=timezone.utc),
        content="<p>Checked again today, still waiting on the external party.</p>",
    )

    assert comment_label(msg) == 'comment by Alice (Nov 1): "Checked again today, still waiting on th…"'
    assert issue_label("Index products for catalog search") == 'issue "Index products for catalog search"'


async def test_monitor_reports_the_full_count_beyond_the_listed_ones():
    store = _StatusStore(failed=[_status_row(5)])
    store.failed_total = 230

    await IngestionHealthMonitor(store, consumer=None).refresh()

    assert REGISTRY.get_sample_value("ingest_documents_need_attention_total") == 230


async def test_indexed_ids_route_pages_by_id():
    calls = []

    class _Store:
        async def list_indexed_ids(self, source_type, after_id, limit):
            calls.append((source_type, after_id, limit))
            return [501, 502]

    resp = await ingestion_indexed_ids(
        IndexedIdsRequest(source_type="issue", after_id=500, limit=2), _request(store=_Store()),
    )

    assert resp.source_ids == [501, 502]
    assert calls == [("issue", 500, 2)]


async def test_remove_route_deletes_each_source_and_says_what_it_was():
    removed = []

    class _Store:
        async def get_status_identities(self, source_type, source_ids):
            return {7: {"space_id": 6, "issue_key": "ST3-12", "source_label": "comment by Alice (Nov 1): \"Hi\""}}

    class _Pipeline:
        lock = asyncio.Lock()

        async def remove_source(self, source_type, source_id, identity):
            removed.append((source_type, source_id, identity.get("issue_key")))
            return 1

    resp = await ingestion_remove(
        RemoveRequest(source_type="comment", source_ids=[7, 8]), _request(store=_Store(), pipeline=_Pipeline()),
    )

    assert removed == [("comment", 7, "ST3-12"), ("comment", 8, None)]
    assert resp.removed[0].issue_key == "ST3-12"
    assert resp.removed[0].space_id == 6
    assert resp.removed[1].name is None  # no status row: removed anyway, just without a name
