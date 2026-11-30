"""Keeps the ingestion gauges in app/observability.py current, so Prometheus can alert on them.

The stuck count needs a database query, which can't run inside a Prometheus scrape, so a small loop
refreshes it once a minute instead.
"""
from __future__ import annotations

import asyncio
import logging

from app.observability import INGEST_CONSUMER_RUNNING, INGEST_DOCUMENTS_STUCK

logger = logging.getLogger(__name__)

# Same threshold as GET /ingestion/health.
STUCK_AFTER_SECONDS = 600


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
            stuck = await self._store.query_ingestion_status(
                stale_after_seconds=STUCK_AFTER_SECONDS, limit=0,
            )
            INGEST_DOCUMENTS_STUCK.set(stuck.total_count)
        except Exception:  # noqa: BLE001 - a missed refresh just leaves the last value
            logger.warning("could not count stuck documents", exc_info=True)

    async def _run(self) -> None:
        while True:
            await self.refresh()
            await asyncio.sleep(self._interval)
