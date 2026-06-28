package com.auditor.service;

import com.auditor.model.*;
import com.auditor.model.SnapshotModel.*;
import com.google.common.collect.Sets;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * SchemaDiffService — compares two SchemaTree objects and produces a list of SchemaChanges.
 *
 * ═══════════════════════════════════════════════════════
 * THE DIFF ALGORITHM — SET THEORY
 * ═══════════════════════════════════════════════════════
 * Comparing two schemas is fundamentally a SET DIFFERENCE problem.
 *
 * Given:
 *   BEFORE = {users, orders, products}        (tables in old snapshot)
 *   AFTER  = {users, orders, payments}        (tables in new snapshot)
 *
 * We need three sets:
 *   DROPPED  = BEFORE - AFTER  = {products}   → TABLE_DROPPED for each
 *   ADDED    = AFTER - BEFORE  = {payments}   → TABLE_ADDED for each
 *   COMMON   = BEFORE ∩ AFTER  = {users, orders} → compare column by column
 *
 * WHAT IS Sets.difference(A, B)?
 * Guava's Sets.difference(A, B) returns a SET VIEW of elements in A that are NOT in B.
 * It does NOT mutate either set.
 * Sets.difference(before, after) = DROPPED tables
 * Sets.difference(after, before) = ADDED tables
 * Sets.intersection(before, after) = COMMON tables (need deeper comparison)
 *
 * WHY GUAVA Sets AND NOT JAVA STREAMS?
 * Stream approach:
 *   Set<String> dropped = beforeNames.stream()
 *       .filter(n -> !afterNames.contains(n))
 *       .collect(Collectors.toSet());
 * Guava approach:
 *   Set<String> dropped = Sets.difference(beforeNames, afterNames);
 * Both produce the same result. Guava's advantage:
 *   - reads like mathematical set notation (Set A minus Set B)
 *   - lazy evaluation (Set VIEW, not a new Set) — slightly more memory efficient
 *   - intent is clearer in code review ("diff of two sets" vs "filter where not contains")
 *
 * ═══════════════════════════════════════════════════════
 * THE THREE-LEVEL COMPARISON STRUCTURE
 * ═══════════════════════════════════════════════════════
 * Level 1 — TABLE comparison:
 *   Which tables were added? Which dropped? Which exist in both?
 *
 * Level 2 — COLUMN/INDEX/CONSTRAINT comparison (for tables in COMMON):
 *   For each common table: which columns were added/dropped/changed?
 *   Same set-theory approach: Sets.difference, Sets.intersection.
 *
 * Level 3 — ATTRIBUTE comparison (for columns in COMMON):
 *   For each common column in a common table: did the type change? Nullability? Default?
 *   This is a field-by-field comparison of two ColumnInfo objects.
 *
 * WHAT IS A "MAP BY NAME" PATTERN?
 * We convert each List<TableInfo> to Map<String, TableInfo> where the key is the table name.
 * This lets us look up "does table X exist in the other snapshot?" in O(1) instead of O(n).
 * List.stream().collect(Collectors.toMap(TableInfo::getName, Function.identity()))
 *   → produces: {"users" → TableInfo, "orders" → TableInfo, ...}
 * Then Sets.difference(mapA.keySet(), mapB.keySet()) gives us the dropped/added names.
 *
 * WHAT IS Function.identity()?
 * A static factory that returns a Function<T, T> that just returns its input unchanged.
 * Collectors.toMap(keyMapper, valueMapper):
 *   keyMapper = TableInfo::getName    → extract the key
 *   valueMapper = Function.identity() → the value is the TableInfo object itself
 * Alternative: t -> t   (lambda that returns itself). identity() is more idiomatic.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaDiffService {

    private final SchemaSnapshotService snapshotService;

    /**
     * Compare two snapshots identified by their version UUIDs.
     *
     * @param versionBefore UUID of the "before" snapshot (older one)
     * @param versionAfter  UUID of the "after" snapshot (newer one)
     * @return DiffResult with all detected changes (not yet risk-assessed)
     */
    public DiffResult diff(String versionBefore, String versionAfter) {
        log.info("Computing diff: {} → {}", versionBefore, versionAfter);

        // Load both snapshots from the database
        SchemaSnapshot snapBefore = snapshotService.findByVersion(versionBefore)
                .orElseThrow(() -> new NoSuchElementException("Snapshot not found: " + versionBefore));
        SchemaSnapshot snapAfter = snapshotService.findByVersion(versionAfter)
                .orElseThrow(() -> new NoSuchElementException("Snapshot not found: " + versionAfter));

        // Deserialize JSONB → SchemaTree Java objects
        SchemaTree treeBefore = snapshotService.deserializeSnapshot(snapBefore);
        SchemaTree treeAfter  = snapshotService.deserializeSnapshot(snapAfter);

        // Run the diff algorithm
        List<SchemaChange> changes = diffTrees(treeBefore, treeAfter);

        DiffResult result = DiffResult.builder()
                .versionBefore(versionBefore)
                .versionAfter(versionAfter)
                .computedAt(Instant.now())
                .changes(changes)
                .build();

        // Compute summary counts and overall risk
        // (risk is SAFE for all changes at this stage — RiskAssessmentService will enrich them)
        result.computeSummary();

        log.info("Diff complete: {} changes detected", changes.size());
        return result;
    }

    /**
     * Core algorithm: compare two SchemaTree objects, return all detected SchemaChanges.
     *
     * WHAT DOES diffTrees RETURN AT THIS STAGE?
     * SchemaChanges with changeType set, but riskLevel NOT yet set (will be null or SAFE).
     * RiskAssessmentService enriches each change with its risk level.
     * Separation of concerns: diffing finds WHAT changed, risk assessment judges HOW BAD it is.
     */
    private List<SchemaChange> diffTrees(SchemaTree before, SchemaTree after) {
        List<SchemaChange> changes = new ArrayList<>();

        // ── LEVEL 1: Table comparison ─────────────────────────────────────
        // Convert List<TableInfo> to Map<tableName, TableInfo> for O(1) lookup
        Map<String, TableInfo> beforeTables = toMap(before.getTables(), TableInfo::getName);
        Map<String, TableInfo> afterTables  = toMap(after.getTables(),  TableInfo::getName);

        // Sets.difference is from Guava — returns elements in A not in B
        Set<String> droppedTableNames = Sets.difference(beforeTables.keySet(), afterTables.keySet());
        Set<String> addedTableNames   = Sets.difference(afterTables.keySet(), beforeTables.keySet());
        Set<String> commonTableNames  = Sets.intersection(beforeTables.keySet(), afterTables.keySet());

        // Dropped tables — risk will be set to DANGEROUS by RiskAssessmentService
        for (String tableName : droppedTableNames) {
            changes.add(SchemaChange.builder()
                    .changeType(ChangeType.TABLE_DROPPED)
                    .tableName(tableName)
                    .build());
        }

        // Added tables — risk will be set to SAFE by RiskAssessmentService
        for (String tableName : addedTableNames) {
            changes.add(SchemaChange.builder()
                    .changeType(ChangeType.TABLE_ADDED)
                    .tableName(tableName)
                    .build());
        }

        // ── LEVEL 2: Column/Index/Constraint comparison for common tables ──
        for (String tableName : commonTableNames) {
            TableInfo tableBefore = beforeTables.get(tableName);
            TableInfo tableAfter  = afterTables.get(tableName);

            changes.addAll(diffColumns(tableName, tableBefore, tableAfter));
            changes.addAll(diffIndexes(tableName, tableBefore, tableAfter));
            changes.addAll(diffConstraints(tableName, tableBefore, tableAfter));
        }

        return changes;
    }

    /**
     * ── LEVEL 2 + 3: Column comparison ──────────────────────────────────────
     *
     * ALGORITHM FOR COLUMN DIFF:
     *
     * Given columns before = [id, email, name, temp_col]
     *       columns after  = [id, email, name, created_at]
     *
     * Step A — SET OPS on column names:
     *   dropped = {temp_col}          → COLUMN_DROPPED
     *   added   = {created_at}        → COLUMN_ADDED_* (type depends on nullable+default)
     *   common  = {id, email, name}   → needs Level 3 attribute comparison
     *
     * Step B — For each ADDED column, determine the specific subtype:
     *   Is it nullable? → COLUMN_ADDED_NULLABLE (SAFE)
     *   NOT NULL and has DEFAULT? → COLUMN_ADDED_NOT_NULL_WITH_DEFAULT (WARNING)
     *   NOT NULL and no DEFAULT?  → COLUMN_ADDED_NOT_NULL_NO_DEFAULT (DANGEROUS)
     *
     * Step C — For each COMMON column, compare field by field:
     *   dataType changed?      → COLUMN_TYPE_CHANGED
     *   isNullable changed?    → COLUMN_NULLABLE_CHANGED
     *   columnDefault changed? → COLUMN_DEFAULT_CHANGED
     */
    private List<SchemaChange> diffColumns(String tableName, TableInfo before, TableInfo after) {
        List<SchemaChange> changes = new ArrayList<>();

        Map<String, ColumnInfo> beforeCols = toMap(before.getColumns(), ColumnInfo::getName);
        Map<String, ColumnInfo> afterCols  = toMap(after.getColumns(),  ColumnInfo::getName);

        Set<String> dropped = Sets.difference(beforeCols.keySet(), afterCols.keySet());
        Set<String> added   = Sets.difference(afterCols.keySet(), beforeCols.keySet());
        Set<String> common  = Sets.intersection(beforeCols.keySet(), afterCols.keySet());

        // Dropped columns
        for (String col : dropped) {
            changes.add(SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_DROPPED)
                    .tableName(tableName)
                    .columnName(col)
                    .oldValue(beforeCols.get(col).getDataType())
                    .build());
        }

        // Added columns — sub-classify by nullable + default
        for (String col : added) {
            ColumnInfo colInfo = afterCols.get(col);
            ChangeType addType = classifyAddedColumn(colInfo);

            changes.add(SchemaChange.builder()
                    .changeType(addType)
                    .tableName(tableName)
                    .columnName(col)
                    .newValue(colInfo.getDataType())
                    .build());
        }

        // ── LEVEL 3: Common columns — attribute comparison ───────────────
        for (String col : common) {
            ColumnInfo colBefore = beforeCols.get(col);
            ColumnInfo colAfter  = afterCols.get(col);

            // Type change?
            // WHY !Objects.equals AND NOT !x.equals(y):
            // columnDefault can be null (column has no default).
            // null.equals(...) throws NullPointerException.
            // Objects.equals(null, null) = true, Objects.equals(null, "x") = false. Safe.
            if (!Objects.equals(colBefore.getDataType(), colAfter.getDataType())) {
                changes.add(SchemaChange.builder()
                        .changeType(ChangeType.COLUMN_TYPE_CHANGED)
                        .tableName(tableName)
                        .columnName(col)
                        .oldValue(colBefore.getDataType())
                        .newValue(colAfter.getDataType())
                        .build());
            }

            // Nullability change?
            if (!Objects.equals(colBefore.getIsNullable(), colAfter.getIsNullable())) {
                // "NO" → "YES" = loosening (SAFE). "YES" → "NO" = tightening (DANGEROUS).
                // RiskAssessmentService evaluates the direction from oldValue/newValue.
                changes.add(SchemaChange.builder()
                        .changeType(ChangeType.COLUMN_NULLABLE_CHANGED)
                        .tableName(tableName)
                        .columnName(col)
                        .oldValue(colBefore.getIsNullable())
                        .newValue(colAfter.getIsNullable())
                        .build());
            }

            // Default value change?
            if (!Objects.equals(colBefore.getColumnDefault(), colAfter.getColumnDefault())) {
                changes.add(SchemaChange.builder()
                        .changeType(ChangeType.COLUMN_DEFAULT_CHANGED)
                        .tableName(tableName)
                        .columnName(col)
                        .oldValue(colBefore.getColumnDefault())
                        .newValue(colAfter.getColumnDefault())
                        .build());
            }
        }

        return changes;
    }

    /**
     * Determine the specific ChangeType for a newly added column.
     *
     * WHAT IS THE LOGIC?
     * Postgres has three distinct behaviors when adding a column to a populated table:
     *
     * 1. NULLABLE column (is_nullable = "YES"):
     *    → Postgres adds it immediately. Existing rows get NULL. No rewrite. O(1).
     *    → COLUMN_ADDED_NULLABLE (SAFE)
     *
     * 2. NOT NULL column WITH a DEFAULT (is_nullable = "NO", column_default != null):
     *    → Postgres 11+: adds column + default to pg_attrdef, existing rows resolve
     *      the default on read (no actual rewrite). O(1) even on billion-row tables.
     *    → Postgres 10 and below: rewrites the entire table to fill the default. O(n).
     *    → Since your pg is 14.4 → safe, but we classify as WARNING to prompt awareness.
     *    → COLUMN_ADDED_NOT_NULL_WITH_DEFAULT (WARNING)
     *
     * 3. NOT NULL column with NO DEFAULT (is_nullable = "NO", column_default = null):
     *    → Postgres CANNOT add this to a non-empty table. The DDL will fail at runtime:
     *      "ERROR: column "x" of relation "y" contains null values"
     *    → The safe pattern is a 3-step migration: add nullable, backfill data, add not null constraint.
     *    → COLUMN_ADDED_NOT_NULL_NO_DEFAULT (DANGEROUS)
     */
    private ChangeType classifyAddedColumn(ColumnInfo col) {
        boolean isNullable     = "YES".equals(col.getIsNullable());
        boolean hasDefault     = col.getColumnDefault() != null;

        if (isNullable) {
            return ChangeType.COLUMN_ADDED_NULLABLE;
        } else if (hasDefault) {
            return ChangeType.COLUMN_ADDED_NOT_NULL_WITH_DEFAULT;
        } else {
            return ChangeType.COLUMN_ADDED_NOT_NULL_NO_DEFAULT;
        }
    }

    /**
     * Compare indexes between two versions of the same table.
     *
     * WHAT IS "indexDef" COMPARISON?
     * We compare full index definitions (the complete CREATE INDEX SQL string), not just names.
     * WHY: An index can be recreated with the same name but different columns, method, or
     * WHERE clause. Comparing only names would miss this. Comparing full indexDef is exact.
     *
     * ALGORITHM:
     * 1. Get before/after index name sets → find dropped/added names
     * 2. For added indexes: is it UNIQUE? → INDEX_ADDED_UNIQUE (DANGEROUS) vs INDEX_ADDED (WARNING)
     * 3. For dropped indexes: INDEX_DROPPED (DANGEROUS)
     * Note: we don't currently diff index modifications (same name, different def).
     *       That would require joining by name and comparing indexDef strings. Possible extension.
     */
    private List<SchemaChange> diffIndexes(String tableName, TableInfo before, TableInfo after) {
        List<SchemaChange> changes = new ArrayList<>();

        Map<String, IndexInfo> beforeIdxs = toMap(before.getIndexes(), IndexInfo::getName);
        Map<String, IndexInfo> afterIdxs  = toMap(after.getIndexes(),  IndexInfo::getName);

        for (String idxName : Sets.difference(beforeIdxs.keySet(), afterIdxs.keySet())) {
            changes.add(SchemaChange.builder()
                    .changeType(ChangeType.INDEX_DROPPED)
                    .tableName(tableName)
                    .objectName(idxName)
                    .oldValue(beforeIdxs.get(idxName).getIndexDef())
                    .build());
        }

        for (String idxName : Sets.difference(afterIdxs.keySet(), beforeIdxs.keySet())) {
            IndexInfo idx = afterIdxs.get(idxName);
            ChangeType type = idx.isUnique() ? ChangeType.INDEX_ADDED_UNIQUE : ChangeType.INDEX_ADDED;
            changes.add(SchemaChange.builder()
                    .changeType(type)
                    .tableName(tableName)
                    .objectName(idxName)
                    .newValue(idx.getIndexDef())
                    .build());
        }

        return changes;
    }

    /**
     * Compare constraints between two versions of the same table.
     * Same set-theory approach as indexes.
     *
     * WHAT IS CONSTRAINT COMPARISON?
     * We detect: added constraints (CONSTRAINT_ADDED) and dropped constraints (CONSTRAINT_DROPPED).
     * We do NOT attempt to detect constraint modifications (same name, different definition) —
     * Postgres doesn't allow in-place constraint modification; you'd DROP + ADD, which
     * shows up as one DROPPED + one ADDED event.
     */
    private List<SchemaChange> diffConstraints(String tableName, TableInfo before, TableInfo after) {
        List<SchemaChange> changes = new ArrayList<>();

        Map<String, ConstraintInfo> beforeCons = toMap(before.getConstraints(), ConstraintInfo::getName);
        Map<String, ConstraintInfo> afterCons  = toMap(after.getConstraints(), ConstraintInfo::getName);

        for (String conName : Sets.difference(beforeCons.keySet(), afterCons.keySet())) {
            ConstraintInfo con = beforeCons.get(conName);
            changes.add(SchemaChange.builder()
                    .changeType(ChangeType.CONSTRAINT_DROPPED)
                    .tableName(tableName)
                    .objectName(conName)
                    .oldValue(con.getDefinition())
                    .build());
        }

        for (String conName : Sets.difference(afterCons.keySet(), beforeCons.keySet())) {
            ConstraintInfo con = afterCons.get(conName);
            changes.add(SchemaChange.builder()
                    .changeType(ChangeType.CONSTRAINT_ADDED)
                    .tableName(tableName)
                    .objectName(conName)
                    .newValue(con.getDefinition())
                    .build());
        }

        return changes;
    }

    /**
     * Convert a List<T> to Map<String, T> keyed by a name extractor function.
     *
     * WHAT IS A GENERIC METHOD?
     * <T> means "this method works for ANY type T".
     * Function<T, String> nameExtractor is a function that takes a T and returns its name String.
     * Called as: toMap(before.getTables(), TableInfo::getName)
     * → T = TableInfo, nameExtractor = TableInfo::getName (method reference)
     *
     * WHAT IS A METHOD REFERENCE (TableInfo::getName)?
     * Shorthand for: t -> t.getName()
     * The :: operator references an existing method instead of writing a new lambda.
     * Both are equivalent — method references are preferred when the lambda just calls one method.
     *
     * WHY Collectors.toMap?
     * Stream.collect(Collectors.toMap(keyFn, valueFn)) produces a HashMap.
     * Here: keyFn = nameExtractor (extract the name), valueFn = Function.identity() (the object itself)
     * Result: {"users" → TableInfo, "orders" → TableInfo, ...}
     * This enables O(1) lookup instead of O(n) list search.
     */
    private <T> Map<String, T> toMap(List<T> items, Function<T, String> nameExtractor) {
        if (items == null) return Collections.emptyMap();
        return items.stream().collect(Collectors.toMap(nameExtractor, Function.identity()));
    }
}
