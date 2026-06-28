-- =============================================================================
-- V3__install_ddl_event_trigger.sql
-- =============================================================================
-- THE CENTERPIECE OF DATABASE DEPTH IN THIS PROJECT
--
-- WHY A DDL EVENT TRIGGER AND NOT APPLICATION-LEVEL INTERCEPTION:
--
-- Option A — AOP/Hibernate Interceptor (application layer):
--   We could intercept JPA/JDBC calls inside Spring Boot and detect schema changes.
--   PROBLEM: This only works when changes go through our app. If a developer runs
--   ALTER TABLE in DBeaver, psql, pgAdmin, or a Liquibase/Flyway migration in another
--   service, we see nothing. App-level interception has a fundamental blind spot.
--
-- Option B — Polling (query information_schema every N seconds):
--   Compare current schema to last known state on a timer.
--   PROBLEMS: (1) N-second blind spot between changes. (2) Wastes CPU when nothing changes.
--   (3) Can miss rapid sequential changes (drop + recreate in under N seconds).
--
-- Option C — DDL Event Trigger (database layer) ← WE CHOOSE THIS:
--   Postgres fires a PL/pgSQL function SYNCHRONOUSLY as part of the DDL transaction.
--   The function runs in the SAME transaction as the DDL. If the DDL rolls back,
--   the trigger's INSERT also rolls back. Zero blind spot. Zero polling overhead.
--   The change is recorded before the DDL statement even finishes committing.
--   This is Postgres-specific — MySQL has no equivalent. SQLite has no equivalent.
--   This is why we chose Postgres.
--
-- LIMITATION — IMPORTANT TO KNOW FOR INTERVIEWS:
-- DDL event triggers require SUPERUSER or pg_ddl_admin role to CREATE.
-- On managed Postgres services (AWS RDS, Google Cloud SQL, Azure Database for Postgres),
-- you typically do NOT have superuser. These cloud providers restrict DDL triggers.
-- For cloud Postgres, our fallback is snapshot-diff mode (which we fully support).
-- For self-hosted Postgres (your dev env, most on-prem deployments): triggers work perfectly.
-- =============================================================================

-- The trigger function: this PL/pgSQL code runs inside every DDL transaction.
-- PL/pgSQL is Postgres's procedural language — it has variables, loops, conditionals.
-- WHY RETURNS event_trigger AND NOT RETURNS VOID:
-- Event trigger functions MUST return the special type 'event_trigger'.
-- This is a compile-time signal to Postgres that this function is for event triggers only.
-- You cannot call this function directly from SQL — it can only be invoked by a trigger.
CREATE OR REPLACE FUNCTION capture_ddl_event()
RETURNS event_trigger
LANGUAGE plpgsql
AS $$
DECLARE
    -- WHY gen_random_uuid():
    -- Each INSERT into migration_events needs a unique event_id.
    -- gen_random_uuid() generates a version 4 (random) UUID.
    -- In Postgres 14: requires pgcrypto extension (installed in V1).
    -- In Postgres 15+: built-in, no extension needed.
    v_event_id  TEXT := gen_random_uuid()::TEXT;
    r           RECORD;
BEGIN
    -- pg_event_trigger_ddl_commands() is a Postgres built-in set-returning function.
    -- It returns one row per DDL command that fired this trigger.
    -- WHY LOOP: a single statement like CREATE TABLE ... with multiple ALTER TABLE commands
    -- in the same transaction can produce multiple rows from pg_event_trigger_ddl_commands().
    -- The loop handles all of them.
    --
    -- Columns returned by pg_event_trigger_ddl_commands():
    --   classid     - OID of the system catalog for this object type
    --   objid       - OID of the object itself  
    --   objsubid    - sub-object id (e.g., column number within a table)
    --   command_tag - human-readable tag: 'CREATE TABLE', 'ALTER TABLE', etc.
    --   object_type - 'table', 'index', 'sequence', 'constraint', etc.
    --   schema_name - the schema containing the object
    --   object_identity - fully-qualified name: 'public.users', 'public.idx_users_email'
    --   in_extension - boolean, TRUE if this DDL was run as part of CREATE EXTENSION
    --   command     - (PG14+) a structured JSON-like representation of the command
    FOR r IN SELECT * FROM pg_event_trigger_ddl_commands() LOOP

        -- WHY SKIP in_extension:
        -- When Postgres installs an extension (CREATE EXTENSION pgcrypto), it runs many
        -- internal DDL commands (creating functions, types, etc.).
        -- We don't want to record those — they're Postgres internals, not user migrations.
        -- in_extension = TRUE flags these internal commands.
        CONTINUE WHEN r.in_extension;

        INSERT INTO migration_events (
            event_id,
            ddl_command,
            command_tag,
            object_type,
            object_identity,
            triggered_by,
            processed
        ) VALUES (
            v_event_id,
            current_query(),    -- current_query() returns the EXACT SQL text that was executed.
                                -- This is different from r.command_tag — it's the full raw SQL.
                                -- WHY current_query() AND NOT pg_event_trigger_ddl_commands().command:
                                -- current_query() gives the complete original SQL string.
                                -- The command field gives a structured but sometimes truncated view.
                                -- For audit purposes, the original SQL is more valuable.
            r.command_tag,
            r.object_type,
            r.object_identity,
            current_user,       -- current_user = the Postgres role that ran the DDL.
                                -- In your dev env this will be 'sdwan'.
                                -- In production it would be the migration role or a specific user.
            FALSE               -- unprocessed — our Spring Boot app will pick this up
        );
    END LOOP;

    -- WHY NO EXCEPTION HANDLER:
    -- If this INSERT fails (e.g., migration_events table doesn't exist yet), the entire
    -- DDL transaction rolls back. This is the CORRECT behavior — we never want a DDL
    -- change to succeed without being recorded. All or nothing.
    -- In production, you'd add monitoring to alert if migration_events suddenly stops
    -- receiving rows.
END;
$$;

-- Install the event trigger.
--
-- WHY 'ddl_command_end' AND NOT 'ddl_command_start':
-- There are three DDL event trigger events in Postgres:
--   1. ddl_command_start: fires BEFORE the DDL executes.
--      Problem: the schema change hasn't happened yet. We can't read the new structure.
--      Use case: BLOCK certain DDL (e.g., prevent DROP TABLE in production).
--   2. ddl_command_end: fires AFTER the DDL succeeds, still in the same transaction.
--      The schema change IS committed (from our perspective) but the transaction hasn't
--      committed to disk yet. We CAN query the new structure via pg_catalog.
--      Use case: AUDIT what changed. ← THIS IS WHAT WE WANT.
--   3. sql_drop: fires specifically for DROP operations, before the object is destroyed.
--      Useful for capturing the definition of what was dropped.
--      We use ddl_command_end which covers drops too.
--
-- WHY EXECUTE FUNCTION AND NOT EXECUTE PROCEDURE:
-- Event triggers call FUNCTIONS, not PROCEDURES. Functions return a value (even if
-- it's the special event_trigger type). Procedures are for CALL statements.
-- This syntax is Postgres-specific; MySQL has no equivalent.
CREATE EVENT TRIGGER audit_ddl_changes
    ON ddl_command_end
EXECUTE FUNCTION capture_ddl_event();

-- VERIFY THE TRIGGER WAS INSTALLED:
-- After Flyway runs this migration, you can verify in DBeaver or psql:
--   SELECT evtname, evtevent, evtenabled FROM pg_event_trigger;
-- You should see: audit_ddl_changes | ddl_command_end | O (O = enabled)
--
-- To TEST the trigger manually in psql:
--   CREATE TABLE test_trigger_fire (id BIGSERIAL);
--   SELECT * FROM migration_events ORDER BY occurred_at DESC LIMIT 1;
--   DROP TABLE test_trigger_fire;
