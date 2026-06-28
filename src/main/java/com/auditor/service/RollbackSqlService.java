package com.auditor.service;

import com.auditor.model.DiffResult;
import com.auditor.model.SchemaChange;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * RollbackSqlService — generates the SQL needed to REVERSE each detected schema change.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS "ROLLBACK SQL" IN THIS CONTEXT?
 * ═══════════════════════════════════════════════════════
 * In Postgres, DDL (CREATE TABLE, ALTER TABLE, etc.) IS transactional.
 * Within a BEGIN...COMMIT block, you CAN roll back DDL:
 *   BEGIN;
 *   ALTER TABLE users DROP COLUMN email_hash;
 *   ROLLBACK;  -- column is restored
 * This works ONLY within an explicit transaction that hasn't committed yet.
 *
 * ONCE COMMITTED, the DDL is permanent. There is no built-in UNDO.
 * To reverse a committed DDL, you must run the OPPOSITE DDL (a "forward fix").
 *
 * Our "rollback SQL" is this forward-fix SQL:
 *   Original DDL:   ALTER TABLE users DROP COLUMN temp_field;
 *   Rollback SQL:   ALTER TABLE users ADD COLUMN temp_field TEXT;
 *   (But the data is gone — we can only restore the column structure, not its contents.)
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS TEXT BLOCKS (""" ... """)?
 * ═══════════════════════════════════════════════════════
 * Java 15+ feature. A text block is a multi-line string literal delimited by triple quotes.
 * Before text blocks:
 *   String sql = "ALTER TABLE " + table + "\n" +
 *                "  ADD COLUMN " + col + " " + type + ";";
 * With text blocks:
 *   String sql = """
 *                ALTER TABLE %s
 *                  ADD COLUMN %s %s;
 *                """.formatted(table, col, type);
 * Text blocks:
 *   - Preserve line breaks without \n
 *   - Handle indentation intelligently (strips leading whitespace to the closing """)
 *   - Eliminate string concatenation noise
 *   - Make SQL readable as SQL
 *
 * WHAT IS String.formatted()?
 * Java 15+ method equivalent to String.format(template, args...).
 * "%s" is a format specifier — replaced by the corresponding argument's toString().
 * "ALTER TABLE %s ADD COLUMN %s".formatted("users", "email") → "ALTER TABLE users ADD COLUMN email"
 *
 * ═══════════════════════════════════════════════════════
 * LIMITATION — HONEST DOCUMENTATION
 * ═══════════════════════════════════════════════════════
 * Our rollback SQL is BEST-EFFORT. It generates syntactically correct SQL but:
 *   - TABLE_DROPPED: the generated CREATE TABLE is EMPTY (no columns, constraints, indexes).
 *     We don't store the full table definition in the diff change — just the table name.
 *     The actual recreation SQL would come from the "before" snapshot.
 *     We document this clearly in the output.
 *   - COLUMN_DROPPED: we restore the column with the old type but no data, no indexes.
 *   - INDEX_DROPPED: we generate DROP INDEX, not CREATE INDEX (we have the old indexDef in oldValue).
 *     Actually for INDEX_DROPPED rollback: the rollback is to recreate the index.
 *     We have oldValue = the original CREATE INDEX statement → we can use it directly.
 *
 * This is a common pattern in real migration tools (Flyway, Liquibase also have this limitation).
 */
@Slf4j
@Service
public class RollbackSqlService {

    /**
     * Enrich a DiffResult by generating rollback SQL for every change.
     * Returns a new DiffResult with all changes' rollbackSql fields set.
     */
    public DiffResult generateRollbackSql(DiffResult assessed) {
        List<SchemaChange> withRollback = assessed.getChanges().stream()
                .map(this::generateForChange)
                .toList();

        DiffResult result = DiffResult.builder()
                .versionBefore(assessed.getVersionBefore())
                .versionAfter(assessed.getVersionAfter())
                .computedAt(assessed.getComputedAt())
                .changes(withRollback)
                .aiSummary(assessed.getAiSummary())
                .build();
        result.computeSummary();
        return result;
    }

    /**
     * Generate rollback SQL for one SchemaChange.
     *
     * PATTERN: switch on ChangeType, generate the INVERSE DDL.
     *
     * WHAT IS THE INVERSE DDL FOR EACH CHANGE TYPE?
     *
     * Change         | Forward (what happened)           | Rollback (to reverse it)
     * ───────────────┼───────────────────────────────────┼──────────────────────────────────
     * TABLE_ADDED    | CREATE TABLE x (...)              | DROP TABLE x
     * TABLE_DROPPED  | DROP TABLE x                      | CREATE TABLE x (...) ← structure only
     * COL_ADDED_*    | ALTER TABLE t ADD COLUMN c type   | ALTER TABLE t DROP COLUMN c
     * COL_DROPPED    | ALTER TABLE t DROP COLUMN c       | ALTER TABLE t ADD COLUMN c <oldtype>
     * COL_TYPE_CHG   | ALTER TABLE t ALTER COLUMN c TYPE | ALTER TABLE t ALTER COLUMN c TYPE <old>
     * COL_NULL_CHG   | ALTER TABLE ... SET NOT NULL      | ALTER TABLE ... DROP NOT NULL
     * COL_DEF_CHG    | ALTER TABLE ... SET DEFAULT <new> | ALTER TABLE ... SET DEFAULT <old>
     * INDEX_ADDED    | CREATE INDEX i ON t (...)         | DROP INDEX i
     * INDEX_DROPPED  | DROP INDEX i                      | <oldValue contains original CREATE INDEX>
     * CON_ADDED      | ALTER TABLE t ADD CONSTRAINT c    | ALTER TABLE t DROP CONSTRAINT c
     * CON_DROPPED    | ALTER TABLE t DROP CONSTRAINT c   | ALTER TABLE t ADD CONSTRAINT c <olddef>
     */
    private SchemaChange generateForChange(SchemaChange change) {
        String table  = change.getTableName();
        String col    = change.getColumnName();
        String obj    = change.getObjectName();   // index or constraint name
        String oldVal = change.getOldValue();
        String newVal = change.getNewValue();

        String sql = switch (change.getChangeType()) {

            // ── TABLE LEVEL ─────────────────────────────────────────────────
            case TABLE_ADDED ->
                // A table was added → rollback is to drop it
                // NOTE: Only safe if the table is empty. We warn about that.
                """
                -- ROLLBACK: Drop the newly added table.
                -- WARNING: This permanently destroys ALL data in '%s'.
                -- Only run if you are certain no data has been inserted since creation.
                DROP TABLE IF EXISTS %s;
                """.formatted(table, table);

            case TABLE_DROPPED ->
                // A table was dropped → rollback is to recreate it (structure only)
                // We cannot know the full column list from the change object alone.
                // The before snapshot has it. We reference it here with a comment.
                """
                -- ROLLBACK: Recreate the dropped table.
                -- CRITICAL LIMITATION: This recreates an EMPTY table with NO columns.
                -- To get the full CREATE TABLE statement, query the 'before' snapshot:
                --   SELECT snapshot_data->'tables' FROM schema_snapshots
                --   WHERE snapshot_version = '<versionBefore>';
                -- Then extract the table definition and apply it manually.
                -- DATA RECOVERY: Not possible via DDL alone. Requires a database backup restore.
                CREATE TABLE IF NOT EXISTS %s (
                    -- TODO: Add columns from the before snapshot
                );
                """.formatted(table);

            // ── COLUMN ADDITIONS → rollback is DROP COLUMN ──────────────────
            case COLUMN_ADDED_NULLABLE,
                 COLUMN_ADDED_NOT_NULL_WITH_DEFAULT,
                 COLUMN_ADDED_NOT_NULL_NO_DEFAULT ->
                """
                -- ROLLBACK: Remove the added column.
                -- WARNING: Permanently destroys all data in column '%s'.
                ALTER TABLE %s DROP COLUMN IF EXISTS %s;
                """.formatted(col, table, col);

            // ── COLUMN DROPPED → rollback is ADD COLUMN (data is gone) ────────
            case COLUMN_DROPPED ->
                // We have the old data type from oldValue (set by SchemaDiffService)
                // But we can't know the old DEFAULT, NOT NULL state, or data from the change alone.
                // The before snapshot has the full ColumnInfo.
                """
                -- ROLLBACK: Re-add the dropped column (structure only, no data).
                -- DATA RECOVERY: The data that was in this column is PERMANENTLY LOST.
                -- No DDL can recover it — only a database backup restore.
                ALTER TABLE %s ADD COLUMN IF NOT EXISTS %s %s;
                -- TODO: Re-apply the original NOT NULL constraint and DEFAULT value
                -- from the before snapshot if they existed.
                """.formatted(table, col, oldVal != null ? oldVal : "TEXT /* check original type */");

            // ── TYPE CHANGE → rollback is revert to old type ──────────────────
            case COLUMN_TYPE_CHANGED ->
                """
                -- ROLLBACK: Revert column type from [%s] back to [%s].
                -- WARNING: This will attempt to cast all existing data from %s → %s.
                -- If any value cannot be cast, the DDL fails.
                -- Test first: SELECT COUNT(*) FROM %s WHERE %s::text !~ '<pattern for old type>';
                ALTER TABLE %s ALTER COLUMN %s TYPE %s USING %s::%s;
                """.formatted(newVal, oldVal, newVal, oldVal,
                              table, col,
                              table, col, oldVal, col, oldVal);

            // ── NULLABLE CHANGE → rollback is revert direction ────────────────
            case COLUMN_NULLABLE_CHANGED -> {
                boolean wasNullable = "YES".equals(oldVal);
                if (wasNullable) {
                    // Was nullable, now NOT NULL → rollback: remove NOT NULL
                    yield """
                    -- ROLLBACK: Revert column '%s' to nullable.
                    ALTER TABLE %s ALTER COLUMN %s DROP NOT NULL;
                    """.formatted(col, table, col);
                } else {
                    // Was NOT NULL, now nullable → rollback: add NOT NULL back
                    yield """
                    -- ROLLBACK: Revert column '%s' back to NOT NULL.
                    -- WARNING: Will fail if any NULL values exist in this column.
                    -- Check first: SELECT COUNT(*) FROM %s WHERE %s IS NULL;
                    ALTER TABLE %s ALTER COLUMN %s SET NOT NULL;
                    """.formatted(col, table, col, table, col);
                }
            }

            // ── DEFAULT CHANGE → rollback is set old default ──────────────────
            case COLUMN_DEFAULT_CHANGED -> {
                if (oldVal == null) {
                    yield """
                    -- ROLLBACK: Remove the added default (column '%s' had no default before).
                    ALTER TABLE %s ALTER COLUMN %s DROP DEFAULT;
                    """.formatted(col, table, col);
                } else {
                    yield """
                    -- ROLLBACK: Restore the previous default value for column '%s'.
                    ALTER TABLE %s ALTER COLUMN %s SET DEFAULT %s;
                    """.formatted(col, table, col, oldVal);
                }
            }

            // ── INDEX OPERATIONS ──────────────────────────────────────────────
            case INDEX_ADDED, INDEX_ADDED_UNIQUE ->
                """
                -- ROLLBACK: Drop the newly created index.
                -- NOTE: Use CONCURRENTLY to avoid locking the table during drop.
                DROP INDEX CONCURRENTLY IF EXISTS %s;
                """.formatted(obj);

            case INDEX_DROPPED ->
                // oldValue contains the full CREATE INDEX statement (from pg_indexes.indexdef)
                // This is the most complete rollback possible for index drops.
                """
                -- ROLLBACK: Recreate the dropped index.
                -- Using CONCURRENTLY to avoid locking the table during build.
                -- NOTE: CONCURRENTLY cannot run inside a transaction block.
                %s CONCURRENTLY;
                """.formatted(oldVal != null
                        ? oldVal.replace("CREATE INDEX", "CREATE INDEX CONCURRENTLY")
                                .replace("CREATE UNIQUE INDEX", "CREATE UNIQUE INDEX CONCURRENTLY")
                        : "-- Cannot reconstruct: original index definition not captured");

            // ── CONSTRAINT OPERATIONS ─────────────────────────────────────────
            case CONSTRAINT_ADDED ->
                """
                -- ROLLBACK: Drop the newly added constraint.
                ALTER TABLE %s DROP CONSTRAINT IF EXISTS %s;
                """.formatted(table, obj);

            case CONSTRAINT_DROPPED ->
                // oldValue contains the constraint definition from pg_get_constraintdef()
                """
                -- ROLLBACK: Re-add the dropped constraint.
                -- NOTE: This validates against ALL existing data. If data violates the
                -- constraint (inserted after the drop), this DDL will fail.
                -- Safe alternative: ADD CONSTRAINT %s %s NOT VALID;
                -- then VALIDATE CONSTRAINT %s; (validates without a full table lock)
                ALTER TABLE %s ADD CONSTRAINT %s %s;
                """.formatted(obj, oldVal, obj, table, obj, oldVal != null ? oldVal : "/* check before snapshot */");
        };

        return change.withRollbackSql(sql.strip());
    }
}
