# observability

Optional Prometheus + Alertmanager + Grafana + Phoenix stack — the signals this project's own code
exposes: metrics (`GET /metrics` in `vectorization-service` and `ai-service`, `app/observability.py` in
each; `/actuator/prometheus` in `jira-backend`), and distributed traces — LLM calls plus retrieval, across `ai-service` and
`vectorization-service`, joined by W3C `traceparent` (see each service's `app/tracing.py`), with the
LiteLLM proxy exporting its own gateway-side spans when traffic routes through it. Kept out of the main
`docker-compose.yml`, so a plain `docker compose up` doesn't start six extra containers.
`scripts/dev_up.sh` does start it; the commands below run it on its own.

On AWS the same containers run as pods on EKS (`deploy/k8s/monitoring/`), with this directory's
files mounted as ConfigMaps. Two files are AWS-only: `k8s/prometheus.yml` (Prometheus's Kubernetes
targets) and `k8s/alertmanager.yml` (alerts go to an SNS topic that emails, instead of to Mailpit).

## Run it

```bash
# 1. Start jira-backend, vectorization-service and ai-service normally (see their own READMEs) —
#    Prometheus scrapes them on :8081 / :8100 / :8200.
#    For traces, ai-service also needs AI_PHOENIX_ENABLED=true (see ai-service/.env.example).

# 2. From the repo root:
docker compose -f observability/docker-compose.observability.yml up -d

# 3. Open Grafana (metrics) and Phoenix (traces)
open http://localhost:3001   # Grafana — anonymous admin access locally, see Security note
open http://localhost:6006   # Phoenix — trace explorer
open http://localhost:9090/alerts   # Prometheus — SLO alert state (see "Service-level objectives")
open http://localhost:9093          # Alertmanager — what was sent, and silences
open http://localhost:8025          # Mailpit — the alert emails themselves
```

## Traces (Phoenix)

Metrics answer "is this slow, and which stage" — traces answer "show me the actual input/output for
*this one* `/ask` call, and every LLM call a multi-round CragAgent conversation made along the way."
`ai-service` sends OTLP spans to Phoenix's collector (`:4317`) whenever `AI_PHOENIX_ENABLED=true`,
`vectorization-service` when `VEC_TRACING_ENABLED=true`; browse them at `:6006`. See
`ai-service/app/tracing.py` for which LLM client paths are instrumented.

One `/ask` is a single connected trace across **three processes** (~40 spans):
`POST /ask` (ai-service) → `CragAgent.ask` → each `Response` (LLM round) → `litellm_proxy_request`
(the LiteLLM gateway, real model, `key=ai-service`) → and `POST /search` (vectorization-service) →
`search.embed` → `litellm_proxy_request` (gateway, `key=vectorization-service`) /
`search.retrieval` / `search.rerank`. W3C `traceparent` is injected by `HTTPXClientInstrumentor` in
both services and read by the gateway and by vectorization-service. All three need tracing on
(`AI_PHOENIX_ENABLED` / `VEC_TRACING_ENABLED` / the gateway's `arize_phoenix` callback, on by
default) for the whole waterfall. (Both services' `instrument_app` calls run at *import* time, not in
`lifespan` — Starlette freezes the middleware stack before the lifespan body runs, so instrumenting
there produced no server span. See each `app/main.py`.)

### Cost attribution: who spent what, on which AI feature

Every AI feature call also writes a **usage ledger** onto its span — the authenticated user, the
conversation, the feature, and the cost itemized as `tokens x published rate` per billed bucket. See
`ai-service/app/llm/usage_ledger.py`.

In the Phoenix UI this data is filterable — `ai.feature`, `ai.usage.cost_usd` and friends on the
span, the full itemized record under `metadata`, and Phoenix's own Sessions view grouping a chat's
turns via `session.id`.

### Langfuse: the same spans, in a cost dashboard

Phoenix answers "what did this one call do"; Langfuse Cloud gives the aggregate view ("who spent
what this month") from the **same spans**: `ai-service/app/tracing.py` adds a second OTLP exporter.

Create an API key in the Langfuse project (Settings → API Keys), then in `ai-service/.env` set
`AI_LANGFUSE_ENABLED=true`, `AI_LANGFUSE_BASE_URL` (`https://us.cloud.langfuse.com` or
`https://cloud.langfuse.com` for EU) and the two keys, and restart.

Every LLM span is named by step, in both Phoenix and Langfuse, instead of the SDK's generic
`Response` / `ChatCompletion`: `ask.router`, `ask.turn_2 → search_knowledge_base`,
`ask.turn_3 → answer`, `ask.verify.faithfulness`, `plan_epic.generate`, `plan_epic.critique_round_1`,
`sprint_recovery.diagnose`, and so on. The prefix is the usage ledger's feature name. A new LLM call
gets its name from `with llm_step("<feature>.<step>"):` around it (`ai-service/app/tracing.py`).

How to find what happened to one request:

- **Start from the Traces list, not Observations.** One row per request, named after the endpoint
  (`POST /ask`, `POST /plan-epic`), with the request body as Input and the response (for streaming
  endpoints, the final `result` or `error` event) as Output. Filter by tag (the feature, e.g.
  `plan_epic`), user or session. The Observations list is every span flattened; concurrent requests
  interleave there, so use it to filter by step name or Type = Generation across traces.
- **Open the trace and read the tree.** Spans without cost (the request, `CragAgent.ask`, graph nodes
  such as `sprint_recovery.diagnose`) are containers; the LLM calls are the generations under them,
  with the full prompt and response.
- **Errors.** Filter Level = Error. A paused approval (`sprint_recovery.approval`) is not an error;
  it carries `sprint_recovery.paused = true`. `APIConnectionError` on LLM calls means the gateway at
  :4000 was unreachable.
- **From a log line to its trace and back.** Every JSON log line written during a request carries
  `trace_id`, the id Langfuse and Phoenix show, in both ai-service and vectorization-service.
  `grep <trace_id> /tmp/sprint-orchestra-dev/logs/*.log` gives that request's log lines across both
  services. Langfuse holds LLM-relevant spans only; Phoenix holds every span, including retrieval
  and HTTP timing.

Two details make the cost view work:

- **The caller is on every span.** Token counts live on the provider-SDK spans, so
  `CallerAttributeMiddleware` puts the caller in the OTel context and every downstream span inherits
  it.
- **Langfuse can price the model name it sees.** LiteLLM reports the gateway route
  alias (`openai-production`) for some calls, which Langfuse cannot price. The Langfuse exporter
  rewrites known aliases to the real model name (`_normalize_langfuse_model` in `tracing.py`) and
  keeps the alias as `ai.model.route_alias`. A model Langfuse still does not know can be added under
  Settings → Models. Pricing is applied **at ingestion**, so traces recorded before are not
  retroactively priced.

### Storage: Postgres, not the default SQLite

Phoenix keeps its traces in the `phoenix` database on the `postgres` container from the root
`docker-compose.yml` (`PHOENIX_SQL_DATABASE_URL`), the same one the LiteLLM gateway uses for its own
metadata. `scripts/dev_up.sh` creates the database; by hand it is:

```bash
docker exec orchestra-postgres psql -U poc -d pocdb -c "CREATE DATABASE phoenix;"
```

Phoenix holds the cost-attribution history, so it lives in an ordinary database that can be backed
up, rather than the default SQLite inside the container:

```bash
docker exec orchestra-postgres pg_dump -U poc -d phoenix > phoenix-backup.sql
```

In a deployed environment, point `PHOENIX_SQL_DATABASE_URL` at RDS and trace history follows that
instance's snapshot policy.

Two Phoenix projects, two viewpoints:

- **`sprint-orchestra-ai-service`** — the per-request view: one `/ask`, every LLM call it made
  (with the gateway's spans and the `vectorization-service` `search.*` spans nested in). Phoenix
  files the whole cross-process trace under this one project — the root span's project wins.
- **`litellm-gateway`** — collects gateway calls that arrive *without* a `traceparent`: direct
  curls, scripts, any other caller. (A call from `ai-service` carries a
  `traceparent`, so its gateway spans join the trace above instead.) Every gateway span, in either
  project, carries the real model name, real cost, and `metadata.user_api_key_alias`
  (`ai-service` / `vectorization-service`) — see `litellm-gateway/README.md`.

The dashboard **"Sprint Orchestra — RAG Platform"** is auto-provisioned (no manual "add data source" /
"import dashboard" clicking) — it should already be there under the "RAG Platform" folder the moment
Grafana starts, showing:

- Request rate + P95 latency, both services
- 5xx error rate
- `vectorization-service` `/search` stage breakdown (embed / retrieval / rerank latency)
- `ai-service` `/ask` stage breakdown (LLM call / retrieval tool call / cache lookup latency)
- Semantic cache hit rate
- Average corrective-retrieval rounds per question
- Cumulative estimated $ spent

Generate some traffic to see it move — hit `/ask` and `/search` a few times.

## Service-level objectives and alerts (`rules/slo.yml`)

Prometheus evaluates these every 15 seconds:

| Objective | Target |
|---|---|
| vectorization-service `/search` P95 | **< 1s** |
| ai-service `/ask` P95 | **< 8s** (hosted LLM endpoint) |
| 5xx rate, any service | **< 1%** |
| Answer cache hit rate | **≥ 5%** with real traffic |

Targets leave headroom above normal values, so normal jitter doesn't page anyone.

### Cache alerts

`AnswerCacheNeverHits` fires when the answer cache serves no hits despite traffic: a cache that never
hits is broken whatever the reason, and nothing else would show it.

`AnswerCacheFreshnessCheckUnavailable` fires when the index freshness check fails, which makes every
request bypass the cache. From the hit rate alone it looks the same as a cold cache, but the fix is in
vectorization-service, not Redis.

### Outages that don't look like errors

Four alerts cover dependencies whose failure users never see as an error, because the system
degrades instead of failing. Without them, the only symptom is slightly worse answers.

| Alert | Fires when | What users get meanwhile |
|---|---|---|
| `LLMFallbackActive` | `llm_fallbacks_total` has risen for 5 min | Gemini answers instead of OpenAI, at a higher cost per call (about 5x per /ask) |
| `AskAnswerModelsUnavailable` (critical) | `agent_ask_degraded_total{reason="answer_model_unavailable"}` has risen for 2 min | Ask AI returns sources with no generated answer |
| `SearchDegradedToBm25` | `search_degraded_total` has risen for 5 min | Search runs on BM25 only; ingestion is paused on the same outage |

`llm_circuit_open{model}` (ai-service) shows whether calls to a gateway model are currently being
failed fast, and `ingest_vlm_retries_total{outcome}` (vectorization-service) shows whether attachments
indexed during a VLM outage are being caught up.

```bash
# Rules loaded, and their current state:
open http://localhost:9090/rules
open http://localhost:9090/alerts        # inactive / pending / firing
```

### Ingestion: content that never reaches Ask AI

When an issue, comment or attachment fails to index, nothing errors: Ask AI just doesn't know about
it. These alerts make that visible.

| Alert | Fires when | What to do |
|---|---|---|
| `IngestionDocumentNeedsAttention` | A document's ingestion failed (e.g. a corrupt PDF) or is stuck (a worker died mid-document). One alert per document: `ingest_document_needs_attention{issue_key, source_type, source_id, name, stage, error}`, at most 50 | Re-upload the file or re-save the issue/comment. Error details: `POST /ingestion/status {"states":["failed"]}` |
| `IngestionConsumerDown` (critical) | `ingest_consumer_running` = 0 for 5 min: the Kafka consumer crashed while HTTP kept serving | Restart vectorization-service (on AWS the liveness probe `/healthz/live` does it) |
| `IngestionEventsNotPublished` | jira-backend's ingestion outbox has events waiting over 5 min to go to Kafka (`ingestion_outbox_oldest_unsent_age_seconds`): Kafka is down | Fix Kafka. Nothing is lost; the events go out in order once it's back, and the "resolved" email confirms it |
| `IngestionOutboxDeadLetters` | An event Kafka will never take (over 1 MB, unserializable) was set aside so the rest keep flowing (`ingestion_outbox_dead`) | `SELECT id, message_key, last_error FROM ingestion_outbox WHERE dead_at IS NOT NULL`; fix the cause, delete the row |
| `IngestionMessagesSkipped` | vectorization-service skipped Kafka messages it couldn't read (`ingest_messages_skipped_total{reason}`) | Usually a message-format mismatch after a deploy; see "skipping" in its log |
| `IngestionEventsLost` | jira-backend's reconciler repaired an item whose Kafka event was lost (re-sent it, or removed it from the index because it was deleted in jira). One alert per item for an hour: `ingestion_reconcile_repaired_item{space, issue, type, name, reason}` | Already repaired (no "resolved" email); look for Kafka publish failures in the jira-backend log |
| `IngestionReconcileNotRunning` | the reconciler hasn't finished in 26 hours | Check the jira-backend log for `Ingestion reconcile failed` |

Events can't be lost on the way to Kafka: jira-backend writes each one to the `ingestion_outbox`
table in the same transaction as the change (a transactional outbox), and `IngestionOutboxRelay` sends
them to Kafka in order, marking each one sent only once Kafka has it. While Kafka is down they wait
there; the reconciler below is the safety net for anything that still goes wrong further on.

The reconciler (`IngestionReconciler` in jira-backend) runs 10 minutes after startup and then daily,
and publishes the event again for two kinds of item (`reason` on the metric):

- `never_arrived`: issues, comments and attachments with neither a status row nor chunks
  (`POST /ingestion/unindexed`).
- `edit_lost`: comments edited after ingestion last handled them, i.e. the comment's `updated_at` is
  newer than its status row's (`POST /ingestion/outdated`). Comments only: an issue's `updated_at`
  also moves on a status change, which publishes nothing, so for issues a lost edit can't be told
  apart from a status change.
- `delete_lost`: what the index still holds (`POST /ingestion/indexed-ids`, paged) but jira-backend no
  longer has. vectorization-service deletes it (`POST /ingestion/remove`), the same way a delete event
  would, so Ask AI stops answering from deleted content.

Items created or edited in the last 15 minutes are skipped (their event may still be in Kafka), and
at most 500 are re-sent and 500 removed per run (the removal cap also stops a wrong read of the
database from wiping the index). To run it now instead of waiting:

```bash
curl -X POST localhost:8081/internal/ingestion/reconcile -H "X-Internal-Token: $INTERNAL_SERVICE_TOKEN"
```

### Getting alerts by email (Alertmanager)

Prometheus only decides that an alert is firing. Alertmanager (`alertmanager/alertmanager.yml`) emails
it: one email per alert name, repeated every 4 hours while it keeps firing (daily for
`IngestionDocumentNeedsAttention`), a "resolved" email when it stops, and no warning when a critical
alert for the same job is already firing. The text is `alertmanager/email.tmpl`, shared with AWS.

Alerts that name one item each list them one per line, so an email reads like:

```
[WARNING] IngestionDocumentNeedsAttention (1 active, 1 resolved)
Active (1):
- DVQNOISEDL-2 · NIST.AI.100-2e2025.pdf · failed at chunk (ValueError)
Resolved (1):
- ST3-10 · broken-test.pdf · failed at parse (RuntimeError)
```

Items are named the way a person finds them, not by database id: a file by its name, an issue by its
title, a comment by author, day and first words (`comment by Alice (Nov 1): "Checked again…"`).
At most 50 are listed; the email then says how many there are in total.

"Resolved" there means that document was fixed (re-uploaded, retried successfully or deleted), not just
that a while passed without new failures.

Locally the email goes to `oncall@example.com` through Mailpit, a fake mail server that keeps every
message instead of delivering it: read them at http://localhost:8025. Nothing leaves the laptop.

On AWS, Alertmanager runs as a sidecar in the Prometheus pod and publishes to the `orchestra-alerts`
SNS topic (`infra/base/alerts.tf`), which emails the `alert_email` subscriber. SNS first emails that
address a confirmation link; the default `oncall@example.com` can't receive it, so set a real address
in `infra/base/terraform.tfvars` to actually get alerts.

`ServiceDown` covers the case no other alert can: a service that stopped answering Prometheus at all.

## Redis metrics (`redis-exporter`)

ai-service measures its hit rate; only Redis can say whether it is evicting entries under memory
pressure. The exporter adds:

- **Redis: memory used by cached answers + HNSW index** — the application's own FIFO/`max_entries`
  eviction bounds entries *per space*; this is the eviction it cannot see.
- **Redis: keys evicted + expired** — expiry is the TTL working as designed; eviction is Redis running
  out of room. Two very different lines that a single "keys removed" number would have merged.

## What's provisioned automatically vs. not

- `observability/grafana/provisioning/datasources/prometheus.yml` — the Prometheus data source, no
  manual setup.
- `observability/grafana/provisioning/dashboards/dashboards.yml` — tells Grafana to load any
  dashboard JSON in `grafana/dashboards/` on startup.
- `observability/prometheus.yml` — scrape config. Targets `host.docker.internal:8100` /
  `:8200`, since both services run directly on the host via `uvicorn`, not inside this compose
  network. Works out of the box on Docker Desktop (macOS/Windows); on Linux, add
  `extra_hosts: ["host.docker.internal:host-gateway"]` under the `prometheus` service in
  `docker-compose.observability.yml`.

## Security note

`GF_AUTH_ANONYMOUS_ENABLED=true` (admin role, no login) is set in
`docker-compose.observability.yml` for local use only. A deployment sets `GF_SECURITY_ADMIN_PASSWORD`
and turns anonymous access off.

## Stop it

```bash
docker compose -f observability/docker-compose.observability.yml down
```


## PostgreSQL

The local stack has one PostgreSQL container, `orchestra-postgres` on 5432: business data in
`pocdb.public`, search data in `pocdb.rag`, plus separate `phoenix` and `litellm` databases on the same
instance. Watch combined load and pool waits when sizing it; schemas don't isolate CPU or I/O.
