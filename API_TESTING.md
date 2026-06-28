# API Testing Guide — Schema Migration Auditor

This guide walks through every API endpoint with sample requests, expected responses,
and what to look for at each step. Follow the steps in order — each step builds on the previous.

**Base URL:** `http://localhost:8069`

---

## Prerequisites

App is running (`./gradlew bootRun`) and you can reach:
```
GET http://localhost:8069/actuator/health
→ {"status":"UP","components":{"db":{"status":"UP"},...}}
```

---

## STEP 0 — Verify the DDL trigger is installed

Open DBeaver or run in psql:
```sql
SELECT evtname, evtevent, evtenabled
FROM pg_event_trigger;
```
Expected output:
```
evtname               | evtevent        | evtenabled
----------------------+-----------------+-----------
audit_ddl_changes     | ddl_command_end | O
```
`O` = enabled. If you see this, the V3 Flyway migration worked.

---

## STEP 1 — Capture a "before" snapshot

This captures the current state of your `public` schema.

**curl:**
```bash
curl -s -X POST http://localhost:8069/api/schemas/snapshot \
  -H "Content-Type: application/json" \
  -d '{"schema":"public","label":"before-test-migration"}' | jq .
```

**Postman:**
- Method: `POST`
- URL: `http://localhost:8069/api/schemas/snapshot`
- Body → raw → JSON:
```json
{
  "schema": "public",
  "label": "before-test-migration"
}
```

**Expected response (201 Created):**
```json
{
  "id": 1,
  "snapshotVersion": "a1b2c3d4-e5f6-7890-abcd-ef1234567890",
  "capturedAt": "2024-01-15T10:30:00Z",
  "label": "before-test-migration",
  "targetSchema": "public",
  "tableCount": 3,
  "columnCount": 18,
  "indexCount": 6,
  "snapshotData": { ... full schema tree ... }
}
```

**Save the `snapshotVersion` UUID** — you'll need it in STEP 4.
Call it `BEFORE_VERSION`.

---

## STEP 2 — Apply some DDL changes

Run these in DBeaver against `schema_auditor` database to create changes for the diff.
These are deliberately chosen to produce one of each risk level:

```sql
-- SAFE: new nullable column
ALTER TABLE schema_snapshots ADD COLUMN notes TEXT;

-- WARNING: new index (non-unique, acquires SHARE LOCK)
CREATE INDEX idx_snapshots_label ON schema_snapshots (label);

-- DANGEROUS: change column type
ALTER TABLE migration_events ALTER COLUMN triggered_by TYPE VARCHAR(50);
```

> After each DDL, the event trigger fires automatically.
> Check STEP 6 to see those events appear.

---

## STEP 3 — Capture an "after" snapshot

```bash
curl -s -X POST http://localhost:8069/api/schemas/snapshot \
  -H "Content-Type: application/json" \
  -d '{"schema":"public","label":"after-test-migration"}' | jq .
```

Save this `snapshotVersion` as `AFTER_VERSION`.

---

## STEP 4 — Diff the two snapshots

Replace `{BEFORE}` and `{AFTER}` with the UUIDs from Steps 1 and 3.

```bash
curl -s "http://localhost:8069/api/schemas/diff/{BEFORE}/{AFTER}" | jq .
```

**Expected response (200 OK):**
```json
{
  "versionBefore": "a1b2c3d4-...",
  "versionAfter": "b2c3d4e5-...",
  "computedAt": "2024-01-15T11:05:00Z",
  "overallRisk": "DANGEROUS",
  "safeCount": 1,
  "warningCount": 1,
  "dangerousCount": 1,
  "aiSummary": null,
  "changes": [
    {
      "changeType": "COLUMN_ADDED_NULLABLE",
      "tableName": "schema_snapshots",
      "columnName": "notes",
      "riskLevel": "SAFE",
      "riskReason": "Nullable column added. Existing rows receive NULL...",
      "rollbackSql": "ALTER TABLE schema_snapshots DROP COLUMN IF EXISTS notes;"
    },
    {
      "changeType": "INDEX_ADDED",
      "tableName": "schema_snapshots",
      "objectName": "idx_snapshots_label",
      "riskLevel": "WARNING",
      "riskReason": "Index created without CONCURRENTLY...",
      "rollbackSql": "DROP INDEX CONCURRENTLY IF EXISTS idx_snapshots_label;"
    },
    {
      "changeType": "COLUMN_TYPE_CHANGED",
      "tableName": "migration_events",
      "columnName": "triggered_by",
      "oldValue": "character varying",
      "newValue": "character varying",
      "riskLevel": "WARNING",
      "riskReason": "VARCHAR type changed..."
    }
  ]
}
```

**What to verify:**
- `overallRisk` = the worst single change risk
- Each change has `riskLevel`, `riskReason`, and `rollbackSql`
- The rollback SQL is syntactically correct for each change type

---

## STEP 5 — Diff with AI explanation (requires CLAUDE_API_KEY)

Set the environment variable in IntelliJ (Run → Edit Configurations → Environment Variables):
```
CLAUDE_API_KEY=sk-ant-api03-...
```

Then:
```bash
curl -s "http://localhost:8069/api/schemas/diff/{BEFORE}/{AFTER}/ai" | jq .aiSummary
```

**Expected:** A 3–5 sentence plain-English explanation of the migration risks.

**If CLAUDE_API_KEY is not set:** `aiSummary` is `null` — the rest of the response is identical.
This is graceful degradation — the core functionality works without AI.

---

## STEP 6 — View captured DDL events (from the trigger)

```bash
# All events (newest first)
curl -s "http://localhost:8069/api/migrations/events" | jq .

# Unprocessed only
curl -s "http://localhost:8069/api/migrations/events/unprocessed" | jq .

# Stats
curl -s "http://localhost:8069/api/migrations/stats" | jq .
```

**Expected events list:** You should see the 3 DDL statements from STEP 2 here.
Each row shows: `ddlCommand`, `commandTag`, `objectIdentity`, `triggeredBy`, `processed: false`.

**What proves the trigger works:** These events were captured AUTOMATICALLY when you
ran DDL in DBeaver. Our Spring Boot app never intercepted those queries.

---

## STEP 7 — View events for a specific table

```bash
curl -s "http://localhost:8069/api/migrations/events/table/schema_snapshots" | jq .
```

Expected: events where `object_identity` contains "schema_snapshots".

---

## STEP 8 — Mark an event as processed

Get an `eventId` from the events list in STEP 6, then:

```bash
curl -s -X POST "http://localhost:8069/api/migrations/events/{eventId}/process" | jq .
```

**Expected:**
```json
{
  "eventId": "c3d4e5f6-...",
  "processed": true,
  "message": "Event marked as processed"
}
```

**Idempotency test:** Call it again on the same eventId:
```json
{
  "eventId": "c3d4e5f6-...",
  "processed": true,
  "message": "Event was already processed"
}
```
Second call returns success — not an error. Idempotent by design.

---

## STEP 9 — Test error cases

**404 — Unknown snapshot version:**
```bash
curl -s "http://localhost:8069/api/schemas/snapshots/00000000-0000-0000-0000-000000000000" | jq .
```
Expected:
```json
{
  "type": "https://schema-auditor/errors/not-found",
  "title": "Resource Not Found",
  "status": 404,
  "detail": "Snapshot not found: 00000000-0000-0000-0000-000000000000"
}
```

**400 — Same version for both sides of a diff:**
```bash
curl -s "http://localhost:8069/api/schemas/diff/{BEFORE}/{BEFORE}" | jq .
```
Expected:
```json
{
  "status": 400,
  "title": "Bad Request",
  "detail": "versionBefore and versionAfter must be different snapshots"
}
```

---

## STEP 10 — List and retrieve snapshots

```bash
# List 10 most recent in public schema
curl -s "http://localhost:8069/api/schemas/snapshots?schema=public&limit=10" | jq '.[] | {version: .snapshotVersion, label: .label, tables: .tableCount}'

# Get one specific snapshot
curl -s "http://localhost:8069/api/schemas/snapshots/{BEFORE}" | jq '.snapshotData.tables | length'
```

---

## Postman Collection Import

1. Open Postman
2. Import → Select `openapi.yml` from the project root
3. Postman auto-generates a collection with all endpoints
4. Set a collection variable `baseUrl = http://localhost:8069`
5. Run STEP 1 first, copy `snapshotVersion` into collection variables as `beforeVersion`
6. Run STEP 3, copy into `afterVersion`
7. The diff requests use `{{beforeVersion}}` and `{{afterVersion}}`

---

## Actuator endpoints (built-in health check)

```bash
curl -s "http://localhost:8069/actuator/health" | jq .
curl -s "http://localhost:8069/actuator/info" | jq .
```

The health endpoint shows database connectivity status — useful to confirm
HikariCP connection pool is healthy.