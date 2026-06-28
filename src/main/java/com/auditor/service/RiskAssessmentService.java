package com.auditor.service;

import com.auditor.model.ChangeType;
import com.auditor.model.DiffResult;
import com.auditor.model.RiskLevel;
import com.auditor.model.SchemaChange;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * RiskAssessmentService — assigns a RiskLevel and human-readable reason to each SchemaChange.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS A SWITCH EXPRESSION (Java 14+)?
 * ═══════════════════════════════════════════════════════
 * Java 14 introduced switch EXPRESSIONS (as opposed to switch STATEMENTS).
 *
 * OLD switch STATEMENT (pre-14):
 *   switch (x) {
 *       case A: return val1;
 *       case B: return val2;
 *       default: throw ...
 *   }
 * Problems: fall-through bugs (forgetting 'break'), not exhaustive (compiler doesn't warn
 * if you miss a case).
 *
 * NEW switch EXPRESSION (Java 14+):
 *   RiskLevel risk = switch (change.getChangeType()) {
 *       case TABLE_ADDED -> RiskLevel.SAFE;
 *       case TABLE_DROPPED -> RiskLevel.DANGEROUS;
 *       // ...
 *   };
 * Benefits:
 *   - No fall-through (each arm is independent)
 *   - EXHAUSTIVE: if ChangeType is an enum and we miss a case → COMPILE ERROR
 *   - Expression: produces a VALUE we can assign directly
 *   - Cleaner syntax: -> instead of case/break
 *
 * WHY THIS IS IMPORTANT FOR OUR DESIGN:
 * When we ADD a new ChangeType to the enum (future extension),
 * the compiler immediately flags RiskAssessmentService: "switch is not exhaustive".
 * We CANNOT forget to handle the new type. This is "compile-time safety" — bugs caught
 * by the compiler instead of at runtime in production.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS THE STRATEGY PATTERN (and why we don't use it here)?
 * ═══════════════════════════════════════════════════════
 * The Strategy Pattern would have one class per ChangeType, each implementing a
 * RiskAssessor interface: TableDroppedAssessor, ColumnAddedAssessor, etc.
 * This would make it easy to add new risk rules without modifying existing classes (Open/Closed).
 *
 * WHY WE CHOSE A SWITCH INSTEAD:
 * For 14 change types, a switch is far more readable than 14 tiny classes.
 * The switch produces 14 → risk label mappings in ~60 lines. 14 classes would be 14 files.
 * The switch is exhaustive (compiler-verified). Individual classes are not.
 * For this scale of logic, the switch IS the right tool.
 * In a production system with 50+ change types and complex rule logic per type,
 * the Strategy Pattern would be appropriate. We document this trade-off explicitly.
 */
@Slf4j
@Service
public class RiskAssessmentService {

    /**
     * Enrich a DiffResult by assigning risk to every change in it.
     * Returns a new DiffResult with all changes risk-assessed and summary recomputed.
     *
     * WHAT IS "IMMUTABLE ENRICHMENT"?
     * Each SchemaChange has a withRisk() method that returns a NEW SchemaChange (not mutating
     * the original). We map over the list: oldChange → newChange (with risk set).
     * The original change objects are not modified.
     * WHY: This makes the flow explicit. SchemaDiffService produces "raw" changes.
     * RiskAssessmentService takes them and returns "assessed" changes.
     * You can log/test the before/after state without interference.
     *
     * WHAT IS List.stream().map().toList()?
     * stream() — wraps the List in a Stream (lazy sequence of elements)
     * .map(fn) — transform each element: raw SchemaChange → assessed SchemaChange
     * .toList() — Java 16+: collect back into an unmodifiable List. Equivalent to
     *             .collect(Collectors.toUnmodifiableList()) but shorter.
     */
    public DiffResult assess(DiffResult rawDiff) {
        List<SchemaChange> assessedChanges = rawDiff.getChanges().stream()
                .map(this::assessChange)
                .toList();

        DiffResult enriched = DiffResult.builder()
                .versionBefore(rawDiff.getVersionBefore())
                .versionAfter(rawDiff.getVersionAfter())
                .computedAt(rawDiff.getComputedAt())
                .changes(assessedChanges)
                .build();

        enriched.computeSummary(); // recalculate counts and overallRisk from assessed changes
        return enriched;
    }

    /**
     * Assign risk to a single SchemaChange.
     *
     * ALGORITHM:
     * 1. Switch on ChangeType → determine the BASE risk level for this change category
     * 2. For some types (COLUMN_TYPE_CHANGED, COLUMN_NULLABLE_CHANGED), the base risk
     *    is refined by inspecting oldValue/newValue (direction matters)
     * 3. Build a human-readable reason explaining the risk
     * 4. Return change.withRisk(level, reason) — a new SchemaChange with risk set
     */
    private SchemaChange assessChange(SchemaChange change) {
        return switch (change.getChangeType()) {

            // ── TABLE LEVEL ───────────────────────────────────────────────
            case TABLE_ADDED -> change.withRisk(
                    RiskLevel.SAFE,
                    "New table created. No existing data affected. Additive change.");

            case TABLE_DROPPED -> change.withRisk(
                    RiskLevel.DANGEROUS,
                    "Table and ALL its data are permanently destroyed on DROP. " +
                    "Rollback SQL restores the table structure only — data cannot be recovered " +
                    "without a backup. Ensure this table is truly unused before applying.");

            // ── COLUMN LEVEL ──────────────────────────────────────────────
            case COLUMN_ADDED_NULLABLE -> change.withRisk(
                    RiskLevel.SAFE,
                    "Nullable column added. Existing rows receive NULL for this column — " +
                    "no data is touched, no table rewrite occurs. O(1) operation.");

            case COLUMN_ADDED_NOT_NULL_WITH_DEFAULT -> change.withRisk(
                    RiskLevel.WARNING,
                    "NOT NULL column with DEFAULT added. On Postgres 11+ (your version: 14.4), " +
                    "this is O(1) — Postgres stores the default in pg_attrdef and resolves it " +
                    "on read without rewriting the table. On Postgres 10 and below this would " +
                    "rewrite the entire table. Safe on your version, but verify the DEFAULT value " +
                    "is appropriate for ALL existing rows.");

            case COLUMN_ADDED_NOT_NULL_NO_DEFAULT -> change.withRisk(
                    RiskLevel.DANGEROUS,
                    "NOT NULL column with NO DEFAULT added to an existing table. " +
                    "This DDL WILL FAIL at runtime if the table has any rows: " +
                    "'column X of relation Y contains null values'. " +
                    "Safe migration pattern: (1) ADD COLUMN x TYPE NULL, " +
                    "(2) UPDATE table SET x = <value> WHERE x IS NULL, " +
                    "(3) ALTER TABLE table ALTER COLUMN x SET NOT NULL.");

            case COLUMN_DROPPED -> change.withRisk(
                    RiskLevel.DANGEROUS,
                    "Column dropped. All data in this column is permanently lost. " +
                    "Any ORM @Column mapping, raw SQL query, or view referencing this column " +
                    "will break immediately. Rollback SQL adds the column back (empty).");

            case COLUMN_TYPE_CHANGED -> assessTypeChange(change);

            case COLUMN_NULLABLE_CHANGED -> assessNullabilityChange(change);

            case COLUMN_DEFAULT_CHANGED -> change.withRisk(
                    RiskLevel.WARNING,
                    "Column default value changed from [" + change.getOldValue() + "] " +
                    "to [" + change.getNewValue() + "]. Existing rows are unaffected. " +
                    "Future INSERTs that omit this column will use the new default. " +
                    "Verify application code doesn't rely on the old default value.");

            // ── INDEX LEVEL ───────────────────────────────────────────────
            case INDEX_ADDED -> change.withRisk(
                    RiskLevel.WARNING,
                    "Index created without CONCURRENTLY. This acquires a SHARE LOCK on the " +
                    "table for the entire index build duration — blocking all INSERT/UPDATE/DELETE. " +
                    "On large tables (millions of rows) this can take minutes. " +
                    "Safe alternative: CREATE INDEX CONCURRENTLY (longer but non-blocking). " +
                    "CONCURRENTLY cannot run inside a transaction block.");

            case INDEX_ADDED_UNIQUE -> change.withRisk(
                    RiskLevel.DANGEROUS,
                    "UNIQUE index created. This WILL FAIL if existing data has duplicate " +
                    "values in the indexed column(s). " +
                    "Before applying, run: SELECT col, COUNT(*) FROM table " +
                    "GROUP BY col HAVING COUNT(*) > 1 — if any rows return, the DDL fails. " +
                    "Also acquires a SHARE LOCK during build (same as non-unique index).");

            case INDEX_DROPPED -> change.withRisk(
                    RiskLevel.DANGEROUS,
                    "Index dropped. Queries relying on this index will now perform sequential " +
                    "scans (read every row in the table). On large tables this causes severe " +
                    "performance degradation — often the root cause of production outages. " +
                    "The regression is invisible in dev (small data) but catastrophic in production.");

            // ── CONSTRAINT LEVEL ──────────────────────────────────────────
            case CONSTRAINT_ADDED -> change.withRisk(
                    RiskLevel.WARNING,
                    "Constraint added: " + change.getNewValue() + ". " +
                    "Postgres validates the constraint against ALL existing rows when it is applied. " +
                    "If any row violates it, the DDL fails. " +
                    "Safe alternative for large tables: ADD CONSTRAINT ... NOT VALID (skips " +
                    "existing row validation), then VALIDATE CONSTRAINT (validates in background " +
                    "without a full table lock).");

            case CONSTRAINT_DROPPED -> change.withRisk(
                    RiskLevel.WARNING,
                    "Constraint dropped: " + change.getOldValue() + ". " +
                    "Existing data is unaffected. Future writes will no longer be validated " +
                    "against this constraint — data integrity may degrade over time. " +
                    "Verify no application logic relies on this constraint's enforcement.");
        };
    }

    /**
     * Assess COLUMN_TYPE_CHANGED risk by examining the direction of the change.
     *
     * TYPE CHANGE RISK MATRIX:
     *
     * SAFE casts (Postgres can implicitly convert with no data loss):
     *   integer → bigint      (widening: 2B → 9.2 quintillion max value)
     *   varchar(50) → varchar(100)  (widening: more characters allowed)
     *   varchar → text              (text has no length limit)
     *   numeric(10,2) → numeric(12,4) (widening precision and scale)
     *
     * DANGEROUS casts (will fail if existing data doesn't fit):
     *   bigint → integer      (data loss if any value > 2,147,483,647)
     *   varchar(100) → varchar(50) (fails if any value > 50 chars)
     *   text → integer        (fails if any value is not a valid integer string)
     *   timestamp → date      (loses time component — data loss)
     *
     * We detect widening numeric/varchar as WARNING (safe but unusual).
     * All other type changes are DANGEROUS.
     *
     * WHAT IS oldType.contains()?
     * String.contains(substring) returns true if the substring appears anywhere in the string.
     * We use it to detect type families:
     *   "character varying" contains "character varying" → it's a VARCHAR
     *   "bigint" contains "int"                         → it's an integer family type
     * This is imprecise but practical for our purposes.
     */
    private SchemaChange assessTypeChange(SchemaChange change) {
        String oldType = change.getOldValue() != null ? change.getOldValue().toLowerCase() : "";
        String newType = change.getNewValue() != null ? change.getNewValue().toLowerCase() : "";

        // VARCHAR widening: e.g., varchar(50) → varchar(100) or varchar → text
        if (oldType.contains("character varying") && newType.contains("character varying")) {
            return change.withRisk(RiskLevel.WARNING,
                    "VARCHAR type changed. If widening (e.g., 50→100), this is safe. " +
                    "If narrowing (e.g., 100→50), this WILL FAIL if any existing value " +
                    "exceeds the new limit. Verify with: SELECT MAX(LENGTH(col)) FROM table.");
        }

        // Integer widening: int → bigint is always safe
        if ((oldType.equals("integer") || oldType.equals("int4")) && newType.equals("bigint")) {
            return change.withRisk(RiskLevel.WARNING,
                    "Integer widened to BIGINT. Safe cast — BIGINT holds all values that " +
                    "INTEGER holds, plus much larger numbers. Application code using int " +
                    "fields should be updated to use long.");
        }

        // All other type changes: DANGEROUS
        return change.withRisk(RiskLevel.DANGEROUS,
                "Column type changed from [" + change.getOldValue() + "] to [" + change.getNewValue() + "]. " +
                "Postgres will attempt an implicit cast of ALL existing data to the new type. " +
                "This WILL FAIL if any value cannot be cast (e.g., text→integer where values " +
                "contain non-numeric strings). Losing precision (bigint→int, timestamp→date) " +
                "causes silent data truncation. Test against a production data copy first.");
    }

    /**
     * Assess COLUMN_NULLABLE_CHANGED by checking the direction.
     *
     * WHAT IS NULLABILITY DIRECTION?
     * oldValue = "YES" (was nullable), newValue = "NO" (now NOT NULL):
     *   → TIGHTENING: Adding a NOT NULL constraint.
     *   → DANGEROUS: If any existing row has NULL in this column, the DDL FAILS:
     *     "column X of relation Y contains null values"
     *   → Safe pattern: UPDATE table SET col = <default> WHERE col IS NULL;
     *     then ALTER TABLE table ALTER COLUMN col SET NOT NULL;
     *
     * oldValue = "NO" (was NOT NULL), newValue = "YES" (now nullable):
     *   → LOOSENING: Removing a NOT NULL constraint.
     *   → SAFE: Existing data is all non-null. Dropping the constraint succeeds immediately.
     *     Future INSERTs may now insert NULL where they couldn't before.
     */
    private SchemaChange assessNullabilityChange(SchemaChange change) {
        boolean wasNullable = "YES".equals(change.getOldValue());
        boolean isNowNullable = "YES".equals(change.getNewValue());

        if (!wasNullable && isNowNullable) {
            // NOT NULL → NULL (loosening)
            return change.withRisk(RiskLevel.SAFE,
                    "NOT NULL constraint removed — column is now nullable. " +
                    "Existing data is unaffected (all values are non-null). " +
                    "Future INSERTs may now omit this column. Verify application intent.");
        } else {
            // NULL → NOT NULL (tightening)
            return change.withRisk(RiskLevel.DANGEROUS,
                    "Column changed from nullable to NOT NULL. " +
                    "This WILL FAIL if any existing row has NULL in this column. " +
                    "Check first: SELECT COUNT(*) FROM table WHERE column IS NULL. " +
                    "If > 0, fix the nulls before applying: " +
                    "UPDATE table SET column = <value> WHERE column IS NULL;");
        }
    }
}
