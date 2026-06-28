-- =============================================================================
-- V1__create_schema_snapshots.sql
-- =============================================================================
-- WHY THIS TABLE EXISTS:
-- Every time someone calls POST /api/schemas/snapshot, we capture the ENTIRE
-- current state of the target database schema and store it here as JSONB.
--
-- WHY JSONB AND NOT A NORMALIZED SCHEMA (one row per table, one row per column, etc.)?
-- Schema structure is a TREE: database > schema > table > columns + constraints + indexes.
-- Storing it normalized would require 5+ tables and complex JOINs just to read one snapshot.
-- Example: to reconstruct a single snapshot you'd JOIN:
--   snapshots → snapshot_tables → snapshot_columns → snapshot_constraints → snapshot_indexes
-- That's 5 tables, 4 JOINs, lots of deduplication in Java.
-- JSONB stores the entire tree in ONE ROW. One write to save, one read to load.
-- We can still query INSIDE the JSONB using Postgres's -> and ->> operators and GIN indexes.
-- For our access pattern (write whole snapshot, read whole snapshot, compare two snapshots)
-- JSONB is the correct data model.
--
-- WHY JSONB AND NOT JSON (the other Postgres JSON type)?
-- JSON stores the raw text as-is. JSONB parses and stores in a binary format.
-- JSONB advantages:
--   1. Faster to read (already parsed, no re-parsing on every access)
--   2. Supports GIN indexes (so we can search INSIDE the JSON efficiently)
--   3. Supports containment operators (@>, <@) and path operators (#>, #>>)
-- JSON advantages: preserves key order, slightly faster writes.
-- For our use case, read performance and indexability win → JSONB.
-- =============================================================================

-- Enable pgcrypto for gen_random_uuid() in Postgres 14.
-- WHY: In Postgres 15+, gen_random_uuid() is a built-in function (no extension needed).
-- In Postgres 14 (what your dev environment runs), it requires the pgcrypto extension.
-- CREATE EXTENSION IF NOT EXISTS is idempotent — safe to run on every Flyway migration.
CREATE EXTENSION IF NOT EXISTS pgcrypto;

CREATE TABLE schema_snapshots (
    id               BIGSERIAL PRIMARY KEY,

    -- WHY UUID AS VERSION IDENTIFIER AND NOT JUST THE BIGSERIAL ID:
    -- UUIDs are globally unique across environments (dev, staging, prod).
    -- If you export a snapshot from dev and compare it to one from prod, the version
    -- identifiers won't collide. BIGSERIAL ids (1, 2, 3...) would collide.
    -- The snapshot_version is what callers use in API requests (not the internal id).
    snapshot_version VARCHAR(36) NOT NULL UNIQUE,

    captured_at      TIMESTAMPTZ NOT NULL DEFAULT NOW(),

    -- WHY TIMESTAMPTZ AND NOT TIMESTAMP:
    -- TIMESTAMPTZ stores the timestamp WITH timezone offset (UTC internally).
    -- TIMESTAMP stores the raw value with NO timezone info.
    -- If your server is in Kolkata (UTC+5:30) and you store TIMESTAMP, the value
    -- "2024-01-15 10:00:00" is ambiguous — is that local time or UTC?
    -- TIMESTAMPTZ eliminates this ambiguity. Always use TIMESTAMPTZ in production.

    label            VARCHAR(255),          -- optional: "before-release-v2.3", "pre-migration"

    -- WHY target_schema:
    -- A Postgres database can have multiple schemas (public, private, analytics, etc.).
    -- We snapshot one schema at a time. 'public' is the default and most common.
    target_schema    VARCHAR(255) NOT NULL DEFAULT 'public',

    snapshot_data    JSONB NOT NULL,        -- the full schema tree (tables, columns, etc.)

    -- WHY DENORMALIZED COUNTS:
    -- table_count, column_count, index_count are also inside snapshot_data.
    -- We duplicate them as top-level columns for fast dashboard queries.
    -- Example: "show me the last 10 snapshots and how many tables each had"
    -- Without these columns, that query would have to parse JSONB for every row — slow.
    -- With them: SELECT snapshot_version, captured_at, table_count FROM schema_snapshots ORDER BY captured_at DESC LIMIT 10
    -- This is a deliberate denormalization for read performance. Acceptable when writes are rare.
    table_count      INT NOT NULL,
    column_count     INT NOT NULL,
    index_count      INT NOT NULL
);

-- WHY THIS INDEX:
-- Most common query: "give me the last N snapshots" → ORDER BY captured_at DESC.
-- Without an index, Postgres does a full table scan and sorts. With the index, it reads
-- the index in order and stops at N rows. Much faster once you have hundreds of snapshots.
CREATE INDEX idx_snapshots_captured_at ON schema_snapshots (captured_at DESC);

-- WHY THIS INDEX:
-- API callers reference snapshots by version UUID (not by internal id).
-- GET /api/schemas/diff/{v1}/{v2} runs: WHERE snapshot_version = ?
-- Without this index, that's a full table scan every time.
CREATE INDEX idx_snapshots_version ON schema_snapshots (snapshot_version);

-- WHY A GIN INDEX ON JSONB:
-- GIN (Generalized Inverted Index) is the correct index type for JSONB.
-- It indexes every KEY and VALUE inside the JSONB blob.
-- This lets Postgres answer queries like:
--   WHERE snapshot_data @> '{"tables": [{"name": "users"}]}'   (containment check)
--   WHERE snapshot_data ? 'tables'                              (key existence)
-- Without GIN, those queries do a full table scan + full JSONB parse for every row.
-- With GIN, Postgres looks up the key/value in the index directly.
-- GIN is slower to write than B-tree (more work to index the JSON structure) but
-- much faster to read for containment queries.
CREATE INDEX idx_snapshots_data_gin ON schema_snapshots USING GIN (snapshot_data);
