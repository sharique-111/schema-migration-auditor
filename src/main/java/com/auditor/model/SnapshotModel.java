package com.auditor.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Internal snapshot model — the Java object tree that represents a captured schema.
 *
 * WHY THESE ARE INNER CLASSES IN ONE FILE:
 * These classes are used ONLY by SchemaSnapshotService (to build the tree) and
 * SchemaDiffService (to traverse and compare trees). They are not REST response objects
 * and not JPA entities. Keeping them in one file reduces clutter in the model package.
 * In a larger codebase, each would get its own file.
 *
 * SERIALIZATION: Jackson serializes these to JSONB via SchemaSnapshot.snapshotData.
 * The field names here BECOME the JSON keys. Keep them stable — changing a field name
 * changes the JSON key, which would break diff comparisons against old snapshots.
 */
public class SnapshotModel {

    /**
     * SchemaTree — the root of the captured schema.
     * Contains all tables in the target schema (e.g., "public").
     * This is what gets serialized to JSONB and stored in schema_snapshots.snapshot_data.
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SchemaTree {
        private String schemaName;
        private List<TableInfo> tables = new ArrayList<>();

        public Optional<TableInfo> getTableByName(String name) {
            return tables.stream().filter(t -> t.getName().equals(name)).findFirst();
        }

        public int totalColumnCount() {
            return tables.stream().mapToInt(t -> t.getColumns().size()).sum();
        }

        public int totalIndexCount() {
            return tables.stream().mapToInt(t -> t.getIndexes().size()).sum();
        }
    }

    /**
     * TableInfo — one table in the schema.
     *
     * WHY WE CAPTURE comment:
     * Table comments (set via COMMENT ON TABLE x IS '...') are part of the schema contract.
     * A comment change may indicate the table's purpose changed — worth noting in diffs.
     * Queried via pg_catalog.obj_description().
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TableInfo {
        private String name;
        private String comment;                      // from pg_catalog.obj_description()
        private List<ColumnInfo> columns = new ArrayList<>();
        private List<IndexInfo> indexes = new ArrayList<>();
        private List<ConstraintInfo> constraints = new ArrayList<>();
    }

    /**
     * ColumnInfo — one column in a table.
     *
     * WHY EACH FIELD MATTERS FOR RISK ASSESSMENT:
     *
     * dataType: changing this is almost always DANGEROUS (see ChangeType.COLUMN_TYPE_CHANGED).
     *
     * isNullable: the is_nullable column in information_schema. "YES" or "NO".
     *   Changing YES→NO is DANGEROUS (may fail on existing NULLs).
     *   Changing NO→YES is SAFE (loosening constraint).
     *
     * columnDefault: critical for risk assessment of NOT NULL column adds.
     *   If isNullable=NO and columnDefault is NOT NULL → WARNING (Postgres can backfill).
     *   If isNullable=NO and columnDefault IS NULL → DANGEROUS (Postgres cannot add this column
     *   to a non-empty table).
     *
     * characterMaximumLength: for VARCHAR(n) columns, narrowing this is DANGEROUS.
     *   widening (VARCHAR(50) → VARCHAR(100)) is SAFE.
     *   narrowing (VARCHAR(100) → VARCHAR(50)) FAILS if any value is > 50 chars.
     *
     * ordinalPosition: column order. Adding a column always appends (highest ordinal).
     *   We track this to detect column reordering (unusual but possible via table recreation).
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ColumnInfo {
        private String name;
        private String dataType;               // e.g., "integer", "character varying", "text", "jsonb"
        private String isNullable;             // "YES" or "NO" (information_schema convention)
        private String columnDefault;          // the DEFAULT expression, null if none
        private Integer characterMaximumLength; // for VARCHAR(n), null for TEXT/other
        private Integer numericPrecision;      // for NUMERIC(p,s)
        private Integer numericScale;
        private int ordinalPosition;           // 1-based column order in the table
        private String comment;                // COMMENT ON COLUMN, via pg_catalog
    }

    /**
     * IndexInfo — one index on a table.
     *
     * WHY indexDef (the full index definition string):
     * pg_catalog.pg_indexes.indexdef returns the complete CREATE INDEX statement.
     * Example: "CREATE UNIQUE INDEX idx_users_email ON public.users USING btree (email)"
     * This is more informative than just the column list — it includes:
     *   - UNIQUE flag
     *   - Index method (btree, hash, gin, gist)
     *   - Partial index condition (WHERE clause)
     *   - Expression indexes (LOWER(email))
     * The full definition is what we compare in diffs (two indexes with same name but
     * different definitions = a change we should flag).
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class IndexInfo {
        private String name;
        private boolean isUnique;
        private boolean isPrimary;             // is this the primary key index?
        private String indexMethod;            // btree, hash, gin, gist, brin
        private String indexDef;              // full CREATE INDEX statement from pg_indexes
        private String filterCondition;        // the WHERE clause for partial indexes (null if not partial)
    }

    /**
     * ConstraintInfo — one constraint on a table (PK, FK, UNIQUE, CHECK).
     *
     * WHY constraintType AS A STRING AND NOT AN ENUM:
     * Postgres constraint types: 'p' (PRIMARY KEY), 'f' (FOREIGN KEY), 'u' (UNIQUE), 'c' (CHECK).
     * These are single-character codes from pg_catalog.pg_constraint.contype.
     * We store the human-readable form ("PRIMARY KEY", "FOREIGN KEY", "UNIQUE", "CHECK")
     * for readable JSON and API responses. An enum would work but adds a mapping layer.
     *
     * WHY definition:
     * Like indexDef, the full constraint definition enables exact comparison.
     * Postgres can reconstruct it via pg_get_constraintdef().
     * Example: "CHECK ((amount > (0)::numeric))"
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConstraintInfo {
        private String name;
        private String constraintType;         // "PRIMARY KEY", "FOREIGN KEY", "UNIQUE", "CHECK"
        private String definition;             // from pg_get_constraintdef()
        private String referencedTable;        // for FOREIGN KEY: which table is referenced
        private String referencedColumns;      // for FOREIGN KEY: which columns
    }
}
