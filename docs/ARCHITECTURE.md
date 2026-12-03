# Platform Architecture

How the Sprint Orchestra services fit together. The AI layer has its own document,
[AI_ARCHITECTURE.md](AI_ARCHITECTURE.md).

## Components

```mermaid
flowchart TB
  FE[React SPA<br/>sprint-orchestra-studio] --> EDGE[public ALB + WAF<br/>local: Vite dev proxy]
  EDGE -->|/api/**| CORE[jira-backend<br/>issues · sprints · comments<br/>attachments · events]
  EDGE -->|/api/ai/** · SSE| AI[ai-service<br/>Ask AI · planning<br/>sprint recovery · MCP]
  CORE -->|outbox relay| K[[Kafka]]
  K --> VS[vectorization-service<br/>extract · chunk · embed<br/>/search]
  AI -->|/search · /embed · exact queries| VS
  AI -.->|membership · Jira writes · JWKS| CORE
  VS -->|structured reads| CORE
  CORE --> PG[(PostgreSQL)]
  VS --> PG
  CORE --> OBJ[(S3 / MinIO)]
  VS -->|attachments| OBJ
  CORE --> OS[(OpenSearch)]
  VS --> OS
  AI --> RD[(Redis Stack)]
  CORE --> RD
```

| Service | Responsibility |
|---------|----------------|
| `jira-backend` (Spring Boot) | Spaces, sprints, issues, comments, attachments, users and permissions. Source of truth for business data. Publishes a Kafka event after every committed content change. Serves the search bar. |
| `vectorization-service` (FastAPI) | Consumes content events, extracts text from attachments, chunks and embeds it, and owns the retrieval index and its raw query API. |
| `ai-service` (FastAPI) | Every AI feature: Ask AI, task drafting, Plan Epic, Sprint Pace, Sprint Recovery, issue-level actions, and the MCP server. |
| `litellm-gateway` | The only path to model providers. Holds the provider keys; enforces per-service keys, budgets and rate limits. |

## Principles

- **The edge only routes.** The ALB (or the Vite proxy locally) sends `/api/ai/**` to
  ai-service with the prefix stripped, and everything else under `/api/**` to jira-backend. Each
  service verifies the RS256 JWT itself against jira-backend's `/.well-known/jwks.json`. Service-to-
  service calls use a separate internal token.
- **The service that owns the data exposes primitives; the service that owns the feature composes
  them.** vectorization-service exposes search and exact reads; ai-service decides what to call and
  how to answer.
- **PostgreSQL is the source of truth.** OpenSearch indices and the vector chunks are derived and can be
  rebuilt (`POST /internal/search/reindex` on jira-backend, `POST /search/reindex` on
  vectorization-service). `GET /healthz` on each service reports index drift.
- **Observability is cross-cutting**, not a service: see [Observability](#observability).

## Authorization

Each service answers two questions on every request: who is calling, and may they touch this space.

```mermaid
flowchart LR
  R[Request] --> A{Who?}
  A -->|Bearer JWT| U[acting user id<br/>from JWT claims or X-User-Id]
  A -->|X-Internal-Token + X-User-Id| U
  A -->|X-Internal-Token only| I[internal caller:<br/>/internal/** only]
  A -->|nothing valid| E401[401]
  U --> S{SpaceAccess<br/>in jira-backend}
  S -->|owner · direct member ·<br/>group member| OK[service runs]
  S -->|not allowed| E403[403]
  S -->|space missing| E404[404]
```

- **Who:** taken only from the verified JWT or from the internal token plus `X-User-Id`. A `userId`,
  `ownerId` or `authorId` sent in a request is ignored.
- **Space access** (jira-backend `SpaceAccess`, called at the top of each endpoint): the space's
  owner, a direct member, or a member of a group linked to the space. Endpoints keyed by issue id
  check the issue's space.
- **Narrower rules:** renaming or deleting a space and changing its members or groups is owner-only.
  Comments are edited and deleted only by their author. Linking to an issue in another space needs
  access to that space too.
- **ai-service** checks the same membership before any retrieval (`GET /api/spaces` as the user) and
  injects the allowed `space_ids` in code, so the model cannot widen the scope. Its Jira writes go
  through the endpoints above as the user, so they get the same checks.

The full endpoint table is in [API_DESIGN_CORE.md](API_DESIGN_CORE.md#space-access-rules).

## Events and ingestion

jira-backend writes each event to the `ingestion_outbox` table in the same transaction as the change
(`@TransactionalEventListener(BEFORE_COMMIT)`). A relay sends the rows to Kafka in order every second
and marks each one sent after Kafka acks it, so a crash can delay an event but not lose it:

| Topic | Events | Payload |
|-------|--------|---------|
| `jira.content.ingestion` | `issue_upserted`, `issue_deleted`, `comment_upserted`, `comment_deleted` | The text itself |
| `jira.attachment.ingestion` | `attachment_uploaded`, `attachment_deleted` | An `s3://` locator; the consumer fetches the file |

Deletes are explicit events because the vector store is a separate copy of the text that database
cascades cannot reach. Chunks are upserted under deterministic ids (`issue:{id}`, `comment:{id}`,
`attachment:{id}#{n}`), so Kafka's at-least-once redelivery is idempotent.

```mermaid
sequenceDiagram
  participant U as Browser
  participant CP as jira-backend
  participant ST as Postgres + S3
  participant K as Kafka
  participant VS as vectorization
  participant IX as pgvector + OpenSearch

  U->>CP: upload attachment (JWT)
  CP->>ST: store file, insert row + outbox row
  Note over CP,ST: one transaction commits
  CP-->>U: 200
  CP->>ST: relay reads unsent outbox rows
  CP->>K: attachment event (s3:// locator)
  CP->>ST: mark row sent
  K->>VS: consume
  VS->>ST: fetch file
  VS->>VS: extract · chunk · embed
  VS->>IX: upsert (deterministic chunk ids)
```

## Search indices

| Index | Written by | Granularity | Used by |
|-------|------------|-------------|---------|
| `orchestra-issues`, `orchestra-comments` | jira-backend, after commit | One document per issue / comment | The search bar (`GET /api/search`) |
| `orchestra-chunks` | vectorization-service | One document per chunk, including attachment text | BM25 half of RAG hybrid search |
| `pocdb.rag.chunks` (pgvector) | vectorization-service | Same chunks, with embeddings | Vector half of RAG hybrid search |

The search bar ranks in tiers in `SearchService`: an exact issue key first, then full-text matches,
then literal substrings, then fuzzy matches, so a fuzzy guess never buries a real hit. RAG search fuses vector and BM25 ranks with
Reciprocal Rank Fusion and reranks with a cross-encoder.

## Data stores

| Store | Holds |
|-------|-------|
| PostgreSQL `pocdb.public` | Business data (Flyway migrations in `jira-backend`), AI feedback, LangGraph checkpoints |
| PostgreSQL `pocdb.rag` | Chunks and vectors, extraction cache, ingestion status, VLM retry queue. Accessed through a restricted `rag` role with no business-table privileges |
| OpenSearch | The indices above |
| Redis Stack | Spring cache, sessions, the Ask AI answer cache, per-user AI quotas |
| S3 / MinIO | Attachment files |

## Observability

- ai-service, vectorization-service and the LiteLLM gateway share one OpenTelemetry trace per request
  (W3C `traceparent`), exported to Phoenix and Langfuse.
- Both Python services expose Prometheus metrics at `GET /metrics`; every JSON log line carries the
  `trace_id`. Alert rules live in `observability/rules/slo.yml`.
- jira-backend and the Kafka hop are not traced yet.

See [observability/README.md](../observability/README.md).

## Known gaps

- The consumer side has no dead-letter topic: a message vectorization-service keeps failing on (for
  example, a file that runs it out of memory) is redelivered rather than parked.
- OpenSearch writes are not atomic with PostgreSQL; drift is reported and repaired by reindex.
