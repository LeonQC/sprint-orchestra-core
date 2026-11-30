"""Keeps the ingestion gauges in app/observability.py current, so Prometheus can alert on them.

Which documents need attention takes a database query, which can't run inside a Prometheus scrape,
so a small loop refreshes it once a minute instead.
"""
from __future__ import annotations

import asyncio
import logging

from app.observability import (
    INGEST_CONSUMER_RUNNING,
    INGEST_DOCUMENT_NEEDS_ATTENTION,
    INGEST_DOCUMENTS_NEED_ATTENTION_TOTAL,
)

logger = logging.getLogger(__name__)

# Same threshold as GET /ingestion/health.
STUCK_AFTER_SECONDS = 600
# Newest first. Normally a handful; the cap protects Prometheus during a big outage, when the full
# list is in POST /ingestion/status anyway.
MAX_LISTED = 50


class IngestionHealthMonitor:
    def __init__(self, store, consumer, interval_seconds: float = 60.0):
        self._store = store
        self._consumer = consumer
        self._interval = interval_seconds
        self._task: asyncio.Task | None = None

    def start(self) -> None:
        # Read at scrape time, so a crashed consumer shows up at once.
        INGEST_CONSUMER_RUNNING.set_function(lambda: 1 if self._consumer.stats.running else 0)
        self._task = asyncio.create_task(self._run(), name="ingestion-health-monitor")

    async def stop(self) -> None:
        if self._task:
            self._task.cancel()
            try:
                await self._task
            except asyncio.CancelledError:
                pass

    async def refresh(self) -> None:
        try:
            failed = await self._store.query_ingestion_status(states=["failed"], limit=MAX_LISTED)
            stuck = await self._store.query_ingestion_status(
                stale_after_seconds=STUCK_AFTER_SECONDS, limit=MAX_LISTED,
            )
        except Exception:  # noqa: BLE001 - a missed refresh just leaves the last list
            logger.warning("could not list documents that need attention", exc_info=True)
            return
        INGEST_DOCUMENTS_NEED_ATTENTION_TOTAL.set(failed.total_count + stuck.total_count)
        # Rebuild the whole list: a document that was fixed drops out, and its alert resolves.
        INGEST_DOCUMENT_NEEDS_ATTENTION.clear()
        for problem, rows in (("failed", failed.rows), ("stuck", stuck.rows)):
            for row in rows:
                INGEST_DOCUMENT_NEEDS_ATTENTION.labels(
                    problem=problem,
                    source_type=row.source_type,
                    source_id=str(row.source_id),
                    issue_key=row.issue_key or "",
                    name=(row.source_label or "")[:80],
                    stage=row.stage or "",
                    error=row.error_type or "",
                ).set(1)

    async def _run(self) -> None:
        while True:
            await self.refresh()
            await asyncio.sleep(self._interval)
