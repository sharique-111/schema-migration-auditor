package com.auditor.model;

/**
 * RiskLevel — the three-tier classification for every detected schema change.
 *
 * WHY THREE LEVELS AND NOT MORE (e.g., CRITICAL, HIGH, MEDIUM, LOW, INFO):
 * More levels create ambiguity. A developer looking at a migration result needs to make
 * a fast decision: "can I apply this safely?" Three levels map directly to actions:
 *
 *   SAFE      → apply with confidence
 *   WARNING   → apply, but plan for it (test first, schedule maintenance window, monitor)
 *   DANGEROUS → DO NOT apply without a mitigation strategy (rollback plan, data backup,
 *               multi-step migration, zero-downtime pattern)
 *
 * This mirrors how senior DBAs actually communicate risk. Five levels would require
 * a decoder ring. Three levels drive action.
 */
public enum RiskLevel {

    /**
     * SAFE — additive changes that cannot harm existing data or break running queries.
     *
     * Examples:
     *   - ADD COLUMN with NULL allowed (existing rows get NULL, no data touched)
     *   - CREATE TABLE (no existing data affected)
     *   - ADD CONSTRAINT ... NOT VALID (validates future inserts only, not existing data)
     *   - DROP NOT NULL (loosens constraint, existing data is still valid)
     */
    SAFE,

    /**
     * WARNING — changes that are reversible or recoverable but carry operational risk.
     * Require planning and testing, but won't necessarily cause data loss.
     *
     * Examples:
     *   - CREATE INDEX (without CONCURRENTLY): locks the table during build — downtime risk
     *   - ADD COLUMN NOT NULL WITH DEFAULT: Postgres 11+ handles this without rewrite,
     *     but still risky on large tables. Pre-11 rewrites the whole table.
     *   - DROP CONSTRAINT (UNIQUE/CHECK): loosens data integrity guarantees.
     *     Existing data is fine, but future writes may now violate what was previously enforced.
     *   - RENAME TABLE/COLUMN: structural change, existing queries and ORM mappings break.
     */
    WARNING,

    /**
     * DANGEROUS — changes that WILL fail at runtime OR cause irreversible data loss
     * if applied to a non-trivial production database without a mitigation plan.
     *
     * Examples:
     *   - DROP TABLE: all data is permanently destroyed. Rollback restores structure only.
     *   - DROP COLUMN: column data is permanently lost.
     *   - ADD COLUMN NOT NULL (no default): Postgres CANNOT add NOT NULL column with no default
     *     to a non-empty table. Migration fails: "column X contains null values".
     *   - ALTER COLUMN TYPE (narrowing): varchar(100)→varchar(50) fails if any value > 50 chars.
     *     bigint→integer fails if any value > 2,147,483,647.
     *   - ALTER COLUMN SET NOT NULL: fails if any existing row has NULL in that column.
     *   - DROP INDEX (UNIQUE): queries relying on it degrade to sequential scans silently.
     *   - ADD UNIQUE INDEX: fails if existing data has duplicate values in that column.
     */
    DANGEROUS
}
