package com.auditor.model;

/**
 * ChangeType — every category of schema change our diff engine can detect.
 *
 * WHY AN ENUM AND NOT STRINGS:
 * Strings like "TABLE_DROPPED" scattered across the codebase are:
 *   - Not type-safe (typo "TABLE_DROPED" compiles fine but breaks at runtime)
 *   - Not autocomplete-friendly in IntelliJ
 *   - Not exhaustive — a switch statement on a String can't warn you about missing cases
 * An enum gives us compile-time exhaustiveness checking with switch expressions (Java 14+).
 * In RiskAssessmentService, the switch on ChangeType will warn us at compile time
 * if we add a new ChangeType and forget to handle it.
 *
 * HOW THESE MAP TO POSTGRES DDL:
 * Each enum value corresponds to a detectable diff between two schema snapshots.
 * The diff engine (SchemaDiffService) produces a List<SchemaChange>, each with one ChangeType.
 */
public enum ChangeType {

    // =========================================================================
    // TABLE-LEVEL CHANGES
    // =========================================================================

    /** New table exists in "after" snapshot that wasn't in "before". → SAFE */
    TABLE_ADDED,

    /**
     * Table exists in "before" but not in "after".
     * → DANGEROUS: all data in that table is permanently gone.
     * Rollback SQL: CREATE TABLE (restores structure only, not data).
     */
    TABLE_DROPPED,

    // =========================================================================
    // COLUMN-LEVEL CHANGES
    // =========================================================================

    /**
     * New nullable column added to existing table.
     * → SAFE: existing rows get NULL for the new column. No data touched.
     * Rollback SQL: ALTER TABLE x DROP COLUMN y
     */
    COLUMN_ADDED_NULLABLE,

    /**
     * New NOT NULL column with a DEFAULT value added to existing table.
     * → WARNING: Postgres 11+ stores the default without rewriting the table.
     *   Pre-Postgres 11: rewrites the entire table (O(n) lock).
     * Rollback SQL: ALTER TABLE x DROP COLUMN y
     */
    COLUMN_ADDED_NOT_NULL_WITH_DEFAULT,

    /**
     * New NOT NULL column with NO default added to existing table.
     * → DANGEROUS: Postgres CANNOT do this on a non-empty table.
     * The DDL will fail at runtime: "column X of relation Y contains null values"
     * Safe pattern: ADD COLUMN x TYPE, UPDATE x SET x = <value>, ADD NOT NULL constraint.
     */
    COLUMN_ADDED_NOT_NULL_NO_DEFAULT,

    /**
     * Column removed from existing table.
     * → DANGEROUS: data in that column is gone. Rollback adds the column back (empty).
     * Any ORM mapping, query, or view referencing this column will break.
     */
    COLUMN_DROPPED,

    /**
     * Column data type changed (e.g., VARCHAR(50) → TEXT, INTEGER → BIGINT).
     * → DANGEROUS by default. Some widening casts are safe (INT→BIGINT, VARCHAR(50)→VARCHAR(100)).
     * Narrowing casts WILL fail if existing data doesn't fit (VARCHAR(100)→VARCHAR(50)).
     * Type changes across families (TEXT→INTEGER) WILL fail if any value isn't castable.
     * RiskAssessmentService further subdivides this based on old/new types.
     */
    COLUMN_TYPE_CHANGED,

    /**
     * Column nullability changed.
     * NULL → NOT NULL: → DANGEROUS if any row currently has NULL in this column.
     * NOT NULL → NULL: → SAFE (loosening constraint).
     * RiskAssessmentService determines the direction from change metadata.
     */
    COLUMN_NULLABLE_CHANGED,

    /**
     * Column default value added, changed, or removed.
     * → WARNING: doesn't affect existing data, but changing a default can affect
     *   application code that relied on the old default (or its absence).
     */
    COLUMN_DEFAULT_CHANGED,

    // =========================================================================
    // INDEX-LEVEL CHANGES
    // =========================================================================

    /**
     * New index created (non-unique).
     * → WARNING: CREATE INDEX (without CONCURRENTLY) acquires a SHARE lock on the table,
     *   blocking all writes for the duration of the index build.
     *   On a 100M-row table, this can take minutes → production downtime.
     *   Safe alternative: CREATE INDEX CONCURRENTLY (our AI explanation will suggest this).
     */
    INDEX_ADDED,

    /**
     * New UNIQUE index created.
     * → DANGEROUS: will FAIL if existing data has duplicate values in the indexed column(s).
     *   Must run a duplicate check first:
     *   SELECT col, COUNT(*) FROM table GROUP BY col HAVING COUNT(*) > 1
     */
    INDEX_ADDED_UNIQUE,

    /**
     * Index dropped.
     * → DANGEROUS: queries relying on this index will now do sequential scans.
     *   Performance regression may be invisible in dev (small data) but catastrophic in
     *   production (millions of rows). This is one of the most common production incidents.
     */
    INDEX_DROPPED,

    // =========================================================================
    // CONSTRAINT-LEVEL CHANGES
    // =========================================================================

    /**
     * New constraint added (CHECK, FOREIGN KEY, NOT NULL, UNIQUE).
     * → WARNING: constraint validation runs against ALL existing data.
     *   If any row violates the new constraint, the DDL fails.
     *   Safe pattern for FK and CHECK: ADD CONSTRAINT ... NOT VALID, then VALIDATE CONSTRAINT
     *   (validates in background without locking).
     */
    CONSTRAINT_ADDED,

    /**
     * Constraint dropped.
     * → WARNING: loosens data integrity. Existing data is unaffected, but future writes
     *   may now insert values that previously would have been rejected.
     *   Example: dropping a CHECK (amount > 0) allows negative amounts going forward.
     */
    CONSTRAINT_DROPPED
}
