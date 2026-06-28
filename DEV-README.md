# Schema Migration Auditor

A Spring Boot + PostgreSQL portfolio project that demonstrates deep Postgres internals knowledge:
`pg_catalog` introspection, DDL event triggers, JSONB storage, set-theory diff algorithms, and
AI-powered risk explanation via Claude.

---

## What This Project Does

1. **Snapshot** — queries `pg_catalog` to capture the complete structure of a Postgres schema
   (tables, columns, indexes, constraints) and stores it as JSONB
2. **Diff** — compares two snapshots using set-theory algorithms to detect every schema change
3. **Risk classify** — labels each change `SAFE / WARNING / DANGEROUS` with a reason
4. **Rollback SQL** — generates the inverse DDL for every detected change
5. **AI explain** — optionally calls Claude to explain risks in plain English to developers
6. **Passive monitoring** — a Postgres DDL event trigger captures every `CREATE/ALTER/DROP`
   automatically, from any tool, even when the app is not running

---

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                    REST API (port 8069)                      │
│  SchemaController          MigrationController               │
└────────────────────────────┬────────────────────────────────┘
                             │
┌────────────────────────────▼────────────────────────────────┐
│                      Service Layer                           │
│                                                              │
│  SchemaSnapshotService  ──► JdbcTemplate ──► pg_catalog      │
│  SchemaDiffService      ──► Set theory (Guava Sets.*)        │
│  RiskAssessmentService  ──► Switch expression on ChangeType  │
│  RollbackSqlService     ──► Inverse DDL generation           │
│  AiExplanationService   ──► RestClient ──► Anthropic API     │
└────────────────────────────┬────────────────────────────────┘
                             │
┌────────────────────────────▼────────────────────────────────┐
│                      Database Layer                          │
│                                                              │
│  schema_snapshots  (JSONB, GIN index)     ← written by app  │
│  migration_events  (TEXT, partial index)  ← written by      │
│                                             DDL trigger too  │
│                                                              │
│  DDL Event Trigger (V3 migration)                           │
│  fires on every CREATE/ALTER/DROP from ANY tool             │
└─────────────────────────────────────────────────────────────┘
```

---

## Prerequisites

| Tool | Version | Notes |
|---|---|---|
| Java | 17+ | Switch expressions, text blocks |
| Docker Desktop | Any | Must be running |
| IntelliJ IDEA | Any | Ultimate or Community |
| DBeaver | Any | For DB inspection |
| Postgres | 14.4 | Via your existing sdw-postgres-dev container |

---

## One-Time Setup

### 1. Start your dev Docker environment

```
docker-compose -f D:\extreme\sdwan-environments\dev\docker\docker-compose-dev.yml up -d
```

Verify `sdw-postgres-dev` is running:
```
docker ps | grep sdw-postgres-dev
```

### 2. Create the dedicated database

Connect to your existing Postgres in DBeaver:
- Host: `localhost`, Port: `5432`, User: `sdwan`, Password: `sdwan`

Run:
```sql
CREATE DATABASE schema_auditor
    OWNER sdwan
    ENCODING 'UTF8';
```

> This is a one-time step. Your company databases (`sdwan_monitoring`, etc.) are untouched.

### 3. Clone / unzip the project

```
cd D:\extreme
# unzip or clone here
cd schema-migration-auditor
```

### 4. Open in IntelliJ

File → Open → select the `schema-migration-auditor` folder.
IntelliJ detects it as a Gradle project and imports automatically.

### 5. (Optional) Set Claude API key

To enable AI explanations on `GET /api/schemas/diff/{v1}/{v2}/ai`:

Run → Edit Configurations → select the run configuration → Environment Variables:
```
CLAUDE_API_KEY=sk-ant-api03-...
```

Without this, the AI endpoint still works — it just returns `aiSummary: null`.

---

## Running the App

**In IntelliJ:**
Run → Run 'SchemaAuditorApplication'

**With Gradle:**
```bash
./gradlew bootRun
```

**First startup sequence:**
1. HikariCP connects to `schema_auditor` on localhost:5432
2. Flyway runs V1, V2, V3 migrations (creates our tables + DDL trigger)
3. Hibernate validates entities match the schema
4. Tomcat starts on port **8069**

Verify it's up:
```
GET http://localhost:8069/actuator/health
→ {"status":"UP"}
```

---

## Running Tests

**All tests (unit + integration):**
```bash
./gradlew test
```

**Unit tests only (fast, no Docker needed):**
```bash
./gradlew test --tests "com.auditor.service.*"
```

**Integration test only (needs Docker):**
```bash
./gradlew test --tests "com.auditor.integration.*"
```

> The integration test uses Testcontainers — it pulls `postgres:14.4` automatically
> and tears it down after. Docker Desktop must be running.

**Test report:** `build/reports/tests/test/index.html`

---

## Project Structure

```
src/main/java/com/auditor/
├── SchemaAuditorApplication.java      ← Spring Boot entry point
├── config/
│   ├── DatabaseConfig.java            ← JdbcTemplate bean, HikariCP
│   └── AiConfig.java                  ← RestClient for Anthropic API
├── model/
│   ├── SchemaSnapshot.java            ← JPA entity → schema_snapshots table
│   ├── MigrationEvent.java            ← JPA entity → migration_events table
│   ├── SnapshotModel.java             ← SchemaTree, TableInfo, ColumnInfo, etc.
│   ├── DiffResult.java                ← API response for diff endpoint
│   ├── SchemaChange.java              ← One detected schema difference
│   ├── ChangeType.java                ← Enum: 14 change categories
│   └── RiskLevel.java                 ← Enum: SAFE / WARNING / DANGEROUS
├── repository/
│   ├── SchemaSnapshotRepository.java  ← Spring Data JPA
│   └── MigrationEventRepository.java  ← Spring Data JPA + native SQL
├── service/
│   ├── SchemaSnapshotService.java     ← pg_catalog queries via JdbcTemplate
│   ├── SchemaDiffService.java         ← Set-theory diff algorithm
│   ├── RiskAssessmentService.java     ← Switch expression risk classifier
│   ├── RollbackSqlService.java        ← Inverse DDL generator
│   └── AiExplanationService.java      ← Claude API via RestClient
├── controller/
│   ├── SchemaController.java          ← /api/schemas/*
│   └── MigrationController.java       ← /api/migrations/*
└── exception/
    └── GlobalExceptionHandler.java    ← RFC 9457 ProblemDetail errors

src/main/resources/
├── application.yml                    ← All config, port 8069
└── db/migration/
    ├── V1__create_schema_snapshots.sql ← Our snapshot table + JSONB + GIN index
    ├── V2__create_migration_events.sql ← DDL event log table + partial index
    └── V3__install_ddl_event_trigger.sql ← PL/pgSQL trigger function

src/test/java/com/auditor/
├── service/
│   ├── RiskAssessmentServiceTest.java ← Unit: all 14 ChangeTypes + summary counts
│   ├── SchemaDiffServiceTest.java     ← Unit: Mockito, set-theory scenarios
│   ├── RollbackSqlServiceTest.java    ← Unit: SQL keyword verification
│   └── SchemaControllerTest.java      ← MockMvc: HTTP layer, 404/400 errors
└── integration/
    └── SchemaSnapshotIntegrationTest.java ← Testcontainers: real pg_catalog queries
```

---

## Key Design Decisions (for interviews)

### Why pg_catalog and not information_schema?
`information_schema` is SQL-standard and works across databases but lacks:
Postgres-specific types (JSONB, arrays), partial index definitions, constraint bodies,
and OID-based relationships. We use both: `information_schema` for column metadata
(cleaner), `pg_catalog` for everything else (richer).

### Why JSONB and not a normalized schema?
Schema structure is a tree: schema → tables → columns + indexes + constraints.
Normalized storage requires 5+ tables and 4-level JOINs to reconstruct one snapshot.
JSONB stores the whole tree in one row — one write, one read, no JOINs.
Postgres JSONB supports GIN indexes for containment queries and has no performance
penalty on read compared to JSON (binary format, pre-parsed).

### Why a DDL event trigger?
Application-layer interception (AOP, JDBC proxy) only captures changes made through
our app. A developer running `ALTER TABLE` in DBeaver, psql, or pgAdmin is invisible.
The Postgres DDL event trigger fires at the database level — inside every DDL
transaction, from any tool, 24/7, even when the app is not running.

### Why three separate services (diff, risk, rollback) instead of one?
Single Responsibility Principle. Each service answers one question:
- `SchemaDiffService`: what changed?
- `RiskAssessmentService`: how bad is it?
- `RollbackSqlService`: how do I reverse it?
  They're independently testable: unit tests for each, no DB needed. They're
  independently extensible: add a `ComplianceCheckService` without touching the others.

### Why switch expressions (Java 14+) in RiskAssessmentService?
Switch expressions over enums are exhaustive: the compiler warns if a new `ChangeType`
is added and not handled. This prevents silent bugs where a new change type gets no
risk assessment. The `switch` is also a value expression — it returns a value directly
rather than using side-effecting mutations.

### Why Testcontainers for the integration test?
`pg_catalog`, DDL event triggers, `JSONB`, `pg_get_constraintdef()`, and `ILIKE` are
Postgres-specific. H2's compatibility mode does not support any of them. The integration
test must run against real Postgres. Testcontainers provides a disposable, reproducible
Postgres instance without requiring any local setup beyond Docker.

---

## API Reference

See `openapi.yml` for the full OpenAPI 3.0 specification.
See `API_TESTING.md` for a step-by-step testing guide with curl commands.

Quick reference:
```
POST   /api/schemas/snapshot                  → capture snapshot
GET    /api/schemas/snapshots                 → list recent snapshots
GET    /api/schemas/snapshots/{version}       → get one snapshot
GET    /api/schemas/diff/{v1}/{v2}            → diff + risk + rollback SQL
GET    /api/schemas/diff/{v1}/{v2}/ai         → diff + AI explanation

GET    /api/migrations/events                 → all DDL events from trigger
GET    /api/migrations/events/unprocessed     → events not yet analyzed
GET    /api/migrations/events/{eventId}       → single event
POST   /api/migrations/events/{eventId}/process → mark processed
GET    /api/migrations/events/table/{table}   → events for a table
GET    /api/migrations/stats                  → event counts
```

---

## Viewing the Schema in DBeaver

Connect to `schema_auditor` database:
- Host: localhost, Port: 5432, User: sdwan, Password: sdwan, Database: schema_auditor

Tables created by Flyway:
```sql
-- Your application tables
SELECT * FROM schema_snapshots ORDER BY captured_at DESC;
SELECT * FROM migration_events  ORDER BY occurred_at  DESC;

-- Verify the DDL trigger
SELECT evtname, evtevent, evtenabled FROM pg_event_trigger;

-- Inspect snapshot JSONB data
SELECT snapshot_version, label, table_count,
       jsonb_pretty(snapshot_data) AS schema_tree
FROM schema_snapshots LIMIT 1;

-- Query inside the JSONB (Postgres JSONB operators)
SELECT snapshot_version,
       jsonb_array_length(snapshot_data->'tables') AS table_count
FROM schema_snapshots;
```