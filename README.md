# Schema Migration Auditor

A production-quality Spring Boot + PostgreSQL service that detects risky database migrations
before they reach production. It captures schema snapshots, diffs them, classifies every
change as **SAFE / WARNING / DANGEROUS**, generates rollback SQL, and explains risk in plain
English via Claude AI.

[![Java](https://img.shields.io/badge/Java-17-blue)](https://adoptium.net/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2-green)](https://spring.io/projects/spring-boot)
[![PostgreSQL](https://img.shields.io/badge/PostgreSQL-14%2B-blue)](https://www.postgresql.org/)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](LICENSE)

---

## What It Does

| Step | What happens |
|------|-------------|
| **Snapshot** | Queries PostgreSQL's internal `pg_catalog` to capture a full schema — tables, columns, indexes, constraints — stored as JSONB |
| **Monitor** | A PostgreSQL DDL event trigger captures every `CREATE / ALTER / DROP` from *any* tool automatically, even when the app is offline |
| **Diff** | Compares two snapshots using set-theory algorithms and identifies every structural change |
| **Risk assess** | Labels each change `SAFE`, `WARNING`, or `DANGEROUS` with a specific reason |
| **Rollback SQL** | Generates the inverse DDL for every detected change |
| **AI explain** | Calls Claude AI to explain migration risks in plain English (optional) |

---

## Risk Levels

| Level | Meaning | Recommended action |
|-------|---------|-------------------|
| `SAFE` | Additive change — no existing data affected | Apply freely |
| `WARNING` | Requires planning (table locks, validation) | Test first, schedule a maintenance window |
| `DANGEROUS` | Will fail or cause irreversible data loss without mitigation | Do **not** apply without a rollback plan |

---

## Architecture

```
┌─────────────────────────────────────────────────────────────┐
│                    REST API (port 8069)                      │
│  /api/schemas/*                /api/migrations/*             │
└────────────────────────────┬────────────────────────────────┘
                             │
┌────────────────────────────▼────────────────────────────────┐
│                      Service Layer                           │
│  SchemaSnapshotService  ──► JdbcTemplate ──► pg_catalog      │
│  SchemaDiffService      ──► Set-theory algorithm             │
│  RiskAssessmentService  ──► 14-change-type classifier        │
│  RollbackSqlService     ──► Inverse DDL generator            │
│  AiExplanationService   ──► Anthropic Claude API             │
└────────────────────────────┬────────────────────────────────┘
                             │
┌────────────────────────────▼────────────────────────────────┐
│                    PostgreSQL Database                        │
│  schema_snapshots   (JSONB + GIN index)                      │
│  migration_events   (partial index on unprocessed)           │
│  DDL Event Trigger  (fires on every CREATE/ALTER/DROP)       │
└─────────────────────────────────────────────────────────────┘
```

---

## Prerequisites

You need three things installed. Nothing else.

| Tool | Version | Download |
|------|---------|----------|
| **Docker Desktop** | Latest | https://www.docker.com/products/docker-desktop |
| **Java 17 (JDK)** | 17+ | https://adoptium.net/temurin/releases/?version=17 |
| **Git** | Any | https://git-scm.com/downloads |

> **Windows users:** After installing Docker Desktop, make sure it is running (whale icon in system tray) before proceeding.
>
> **Mac users (Apple Silicon):** Docker Desktop works natively on M1/M2/M3. No extra steps needed.

---

## Quick Start (5 minutes)

### 1. Clone the repository

```bash
git clone https://github.com/sharique-111/schema-migration-auditor.git
cd schema-migration-auditor
```

### 2. Start PostgreSQL with Docker

```bash
docker run -d \
  --name schema-auditor-db \
  -e POSTGRES_DB=schema_auditor \
  -e POSTGRES_USER=auditor_user \
  -e POSTGRES_PASSWORD=auditor_pass \
  -p 5432:5432 \
  postgres:14-alpine
```

Wait about 5 seconds for PostgreSQL to initialise, then verify it's ready:

```bash
docker exec schema-auditor-db pg_isready -U auditor_user -d schema_auditor
# Expected: /var/run/postgresql:5432 - accepting connections
```

### 3. Run the application

**Linux / Mac:**
```bash
./gradlew bootRun
```

**Windows:**
```cmd
gradlew.bat bootRun
```

> First run downloads Gradle and all dependencies (~2 minutes). Subsequent runs start in seconds.

Watch for this line in the output:
```
Started SchemaAuditorApplication in X.XXX seconds
```

### 4. Verify it's running

```bash
curl http://localhost:8069/actuator/health
```

Expected:
```json
{"status":"UP","components":{"db":{"status":"UP"}}}
```

> **Port 8069** — not the usual 8080. This avoids conflicts with other local services.

### 5. (Optional) Enable AI explanations

Get a Claude API key from https://console.anthropic.com and set it as an environment variable:

**Linux / Mac:**
```bash
export CLAUDE_API_KEY=sk-ant-api03-...
./gradlew bootRun
```

**Windows (Command Prompt):**
```cmd
set CLAUDE_API_KEY=sk-ant-api03-...
gradlew.bat bootRun
```

Without this key the app runs fully — the `/ai` endpoint returns `"aiSummary": null` instead of an explanation.

---

## Using the API

### The core workflow

```
1. POST /api/schemas/snapshot          ← capture schema BEFORE your migration
2. (run your ALTER TABLE / CREATE INDEX / DROP COLUMN here)
3. POST /api/schemas/snapshot          ← capture schema AFTER
4. GET  /api/schemas/diff/{v1}/{v2}   ← see exactly what changed and how risky
```

### Try it now — full example

**Step 1: Take a "before" snapshot**
```bash
curl -s -X POST http://localhost:8069/api/schemas/snapshot \
  -H "Content-Type: application/json" \
  -d '{"schema": "public", "label": "before-my-migration"}' | python3 -m json.tool
```

Copy the `snapshotVersion` UUID from the response. Call it `BEFORE`.

**Step 2: Simulate a migration (connect to Postgres and run some DDL)**

```bash
# Connect to the database
docker exec -it schema-auditor-db psql -U auditor_user -d schema_auditor
```

Inside psql, run:
```sql
-- SAFE: adding a nullable column
ALTER TABLE schema_snapshots ADD COLUMN notes TEXT;

-- WARNING: creating an index (acquires a lock)
CREATE INDEX idx_snapshots_label ON schema_snapshots (label);

-- DANGEROUS: changing a column type
ALTER TABLE migration_events ALTER COLUMN triggered_by TYPE VARCHAR(50);

\q
```

**Step 3: Take an "after" snapshot**
```bash
curl -s -X POST http://localhost:8069/api/schemas/snapshot \
  -H "Content-Type: application/json" \
  -d '{"schema": "public", "label": "after-my-migration"}' | python3 -m json.tool
```

Copy the second `snapshotVersion`. Call it `AFTER`.

**Step 4: Diff them**
```bash
# Replace BEFORE and AFTER with your actual UUIDs
curl -s "http://localhost:8069/api/schemas/diff/BEFORE/AFTER" | python3 -m json.tool
```

Expected response:
```json
{
  "overallRisk": "DANGEROUS",
  "safeCount": 1,
  "warningCount": 1,
  "dangerousCount": 1,
  "changes": [
    {
      "changeType": "COLUMN_ADDED_NULLABLE",
      "tableName": "schema_snapshots",
      "riskLevel": "SAFE",
      "riskReason": "Nullable column added. Existing rows receive NULL. No data affected.",
      "rollbackSql": "ALTER TABLE schema_snapshots DROP COLUMN IF EXISTS notes;"
    },
    {
      "changeType": "INDEX_ADDED",
      "tableName": "schema_snapshots",
      "riskLevel": "WARNING",
      "riskReason": "Index created without CONCURRENTLY — acquires SHARE lock on the table.",
      "rollbackSql": "DROP INDEX CONCURRENTLY IF EXISTS idx_snapshots_label;"
    },
    {
      "changeType": "COLUMN_TYPE_CHANGED",
      "tableName": "migration_events",
      "riskLevel": "DANGEROUS",
      "riskReason": "Column type changed. Postgres will attempt a CAST of all existing data. May fail.",
      "rollbackSql": "ALTER TABLE migration_events ALTER COLUMN triggered_by TYPE character varying USING triggered_by::character varying;"
    }
  ]
}
```

**Step 5: With AI explanation (requires `CLAUDE_API_KEY`)**
```bash
curl -s "http://localhost:8069/api/schemas/diff/BEFORE/AFTER/ai" | python3 -m json.tool
```

The response includes an `aiSummary` field with plain-English risk explanation.

---

## API Reference

### Snapshots

| Method | Endpoint | Description |
|--------|----------|-------------|
| `POST` | `/api/schemas/snapshot` | Capture current schema state |
| `GET` | `/api/schemas/snapshots` | List recent snapshots (newest first) |
| `GET` | `/api/schemas/snapshots/{version}` | Get one snapshot by UUID |

**POST /api/schemas/snapshot — request body (all fields optional)**
```json
{
  "schema": "public",
  "label": "before-release-v2.3"
}
```

**GET /api/schemas/snapshots — query parameters**

| Parameter | Default | Description |
|-----------|---------|-------------|
| `schema` | `public` | PostgreSQL schema name |
| `limit` | `10` | Max results (1–100) |

---

### Diffs

| Method | Endpoint | Description |
|--------|----------|-------------|
| `GET` | `/api/schemas/diff/{versionBefore}/{versionAfter}` | Diff + risk assessment + rollback SQL |
| `GET` | `/api/schemas/diff/{versionBefore}/{versionAfter}/ai` | Same + AI plain-English explanation |

Both endpoints return a `DiffResult`:

```json
{
  "versionBefore": "uuid",
  "versionAfter": "uuid",
  "computedAt": "2024-01-15T11:05:00Z",
  "overallRisk": "DANGEROUS",
  "safeCount": 1,
  "warningCount": 1,
  "dangerousCount": 1,
  "aiSummary": null,
  "changes": [ "..." ]
}
```

---

### Migration Events (DDL audit log)

These endpoints expose the automatic audit log populated by the PostgreSQL DDL event trigger.

| Method | Endpoint | Description |
|--------|----------|-------------|
| `GET` | `/api/migrations/events` | All captured DDL events |
| `GET` | `/api/migrations/events/unprocessed` | Events not yet analysed |
| `GET` | `/api/migrations/events/{eventId}` | Single event by UUID |
| `POST` | `/api/migrations/events/{eventId}/process` | Mark event as processed (idempotent) |
| `GET` | `/api/migrations/events/table/{tableName}` | All DDL events touching a table |
| `GET` | `/api/migrations/stats` | Total / processed / unprocessed counts |

---

### Health Check

| Method | Endpoint | Description |
|--------|----------|-------------|
| `GET` | `/actuator/health` | App + database connectivity status |
| `GET` | `/actuator/info` | Application metadata |

---

## Interactive API Docs (Swagger UI)

Import `openapi.yml` into any OpenAPI-compatible tool:

- **Swagger Editor (browser, no install):** https://editor.swagger.io — paste the contents of `openapi.yml`
- **Postman:** Import → select `openapi.yml` → auto-generates a full collection
- **Insomnia:** Import → OpenAPI → select `openapi.yml`

All endpoints, request/response schemas, and examples are documented in `openapi.yml`.

---

## Running Tests

**Unit tests only** (fast, no Docker needed — ~5 seconds):
```bash
./gradlew test --tests "com.auditor.service.*"
```

**Integration tests** (requires Docker to be running — ~30 seconds):
```bash
./gradlew test --tests "com.auditor.integration.*"
```

> The integration test uses **Testcontainers** — it automatically pulls and starts a fresh
> PostgreSQL Docker container, runs the test against it, and tears it down. No setup needed.

**All tests:**
```bash
./gradlew test
```

**Test report** (open in browser after running):
```
build/reports/tests/test/index.html
```

### Test coverage summary

| Test class | Type | What it covers |
|-----------|------|----------------|
| `SchemaDiffServiceTest` | Unit | Set-theory diff: all 14 change types, table/column/index add/drop |
| `RiskAssessmentServiceTest` | Unit | Risk rules: nullable/NOT NULL column adds, type widening/narrowing, index locks |
| `RollbackSqlServiceTest` | Unit | Rollback SQL keywords and structure for every change type |
| `SchemaControllerTest` | Unit (MockMvc) | HTTP layer: 200/201/400/404 responses, same-version diff rejection |
| `SchemaSnapshotIntegrationTest` | Integration | Real `pg_catalog` queries against a live PostgreSQL container |

---

## Stopping and Cleaning Up

**Stop the app:** `Ctrl+C` in the terminal where `./gradlew bootRun` is running.

**Stop the database container:**
```bash
docker stop schema-auditor-db
```

**Remove the container and its data:**
```bash
docker rm schema-auditor-db
```

---

## Known Limitations

- **DDL event trigger requires superuser or `pg_ddl_admin` role.** On managed cloud PostgreSQL
  (AWS RDS, Google Cloud SQL, Azure Database for PostgreSQL), you may not have this privilege.
  The snapshot + diff workflow works without the trigger — you just won't get automatic event capture.

- **Rollback SQL for `TABLE_DROPPED` and `COLUMN_DROPPED` restores structure only.** Dropped data
  is not recoverable by this tool. Always back up before destructive migrations.

- **Type-change rollback SQL may need manual adjustment.** The `USING` clause in `ALTER COLUMN TYPE`
  depends on the specific types involved. Review generated rollback SQL before executing.

- **AI explanations require a valid `CLAUDE_API_KEY`.** Without it, `aiSummary` is `null`.
  All other functionality is unaffected.

---

## Project Structure

```
src/main/java/com/auditor/
├── SchemaAuditorApplication.java       Spring Boot entry point
├── config/
│   ├── DatabaseConfig.java             JdbcTemplate + HikariCP configuration
│   └── AiConfig.java                   Claude API client (RestClient)
├── controller/
│   ├── SchemaController.java           /api/schemas/* endpoints
│   └── MigrationController.java        /api/migrations/* endpoints
├── service/
│   ├── SchemaSnapshotService.java      pg_catalog queries → JSONB snapshot
│   ├── SchemaDiffService.java          Set-theory diff algorithm
│   ├── RiskAssessmentService.java      14-change-type risk classifier
│   ├── RollbackSqlService.java         Inverse DDL generation
│   └── AiExplanationService.java       Claude API integration
├── model/                              Domain objects + enums
├── repository/                         Spring Data JPA repositories
└── exception/
    └── GlobalExceptionHandler.java     RFC 9457 ProblemDetail error responses

src/main/resources/db/migration/
├── V1__create_schema_snapshots.sql     schema_snapshots table + JSONB GIN index
├── V2__create_migration_events.sql     migration_events table + partial index
└── V3__install_ddl_event_trigger.sql   PL/pgSQL DDL event trigger
```

---

## License

MIT — see [LICENSE](LICENSE)
