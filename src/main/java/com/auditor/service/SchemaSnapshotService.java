package com.auditor.service;

import com.auditor.model.SchemaSnapshot;
import com.auditor.model.SnapshotModel.*;
import com.auditor.repository.SchemaSnapshotRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.*;

/**
 * SchemaSnapshotService — captures the ENTIRE structure of a Postgres schema
 * by querying pg_catalog system tables directly via JdbcTemplate.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS pg_catalog?
 * ═══════════════════════════════════════════════════════
 * pg_catalog is a special schema in every Postgres database that contains
 * Postgres's own internal metadata tables ("system catalogs").
 * These are NOT user tables — they are Postgres's own bookkeeping.
 *
 * Key system tables we query:
 *
 *   pg_class       — every "relation" in the DB: tables, indexes, sequences, views.
 *                    Each row has an OID (Object Identifier) — Postgres's internal primary key.
 *
 *   pg_attribute   — every column of every relation.
 *                    pg_attribute.attrelid links back to pg_class.oid.
 *                    pg_attribute.attnum is the column position (1-based).
 *                    Negative attnums are system columns (ctid, xmin, etc.) — we skip those.
 *
 *   pg_index       — index metadata: which table, which columns, is it unique, is it primary.
 *                    pg_index.indrelid links to the table's pg_class.oid.
 *                    pg_index.indexrelid links to the index's pg_class.oid.
 *
 *   pg_constraint  — all constraints: PRIMARY KEY, FOREIGN KEY, UNIQUE, CHECK.
 *                    contype column: 'p'=primary, 'f'=foreign, 'u'=unique, 'c'=check.
 *
 *   pg_indexes     — a VIEW (not a base table) joining pg_class + pg_index + other catalogs.
 *                    Returns human-readable index info including the full CREATE INDEX text.
 *
 * ALTERNATIVE: information_schema
 * information_schema is a SQL-standard schema (works in MySQL, SQL Server, Postgres, etc.)
 * that provides schema metadata in a standardized format.
 * We COMBINE both — information_schema for basic column info (cleaner API), pg_catalog for
 * richer detail (index definitions, constraint bodies, OID-based relationships).
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS AN OID?
 * ═══════════════════════════════════════════════════════
 * OID = Object Identifier. An unsigned 32-bit integer Postgres assigns internally
 * to every database object (tables, columns, indexes, functions, types, etc.).
 * OIDs are used as foreign keys in pg_catalog tables.
 * Example: pg_class has a row for the "users" table with oid=16384.
 *          pg_attribute rows for users' columns all have attrelid=16384.
 * We use OIDs in JOINs between pg_catalog tables to traverse object relationships.
 * OIDs are STABLE within a database instance but NOT portable across databases.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SchemaSnapshotService {

    private final JdbcTemplate jdbcTemplate;
    private final SchemaSnapshotRepository snapshotRepository;
    private final ObjectMapper objectMapper;

    /**
     * Take a snapshot of the target schema and persist it.
     *
     * ALGORITHM:
     * 1. Query pg_catalog → build SchemaTree Java object tree
     * 2. Serialize to Jackson JsonNode (the JSONB payload)
     * 3. Count tables, columns, indexes (denormalized counts)
     * 4. Generate UUID for this snapshot version
     * 5. Persist SchemaSnapshot entity via JPA
     *
     * @param targetSchema the Postgres schema name — almost always "public"
     * @param label        optional human label, e.g. "before-release-v2.3"
     * @return the persisted SchemaSnapshot
     */
    @Transactional
    public SchemaSnapshot captureSnapshot(String targetSchema, String label) {
        log.info("Capturing schema snapshot for schema='{}', label='{}'", targetSchema, label);

        // Step 1 — Query pg_catalog and build the Java object tree
        SchemaTree tree = buildSchemaTree(targetSchema);

        // Step 2 — Serialize the tree to Jackson JsonNode
        // WHY JsonNode AND NOT A STRING:
        // ObjectMapper.valueToTree() produces a Jackson JsonNode.
        // Hypersistence Utils @Type(JsonType.class) on the entity field expects JsonNode.
        // If we stored a String, Postgres would store it as text type, not jsonb type,
        // and we'd lose JSONB indexing and operators.
        var snapshotData = objectMapper.valueToTree(tree);

        // Step 3 — Denormalized counts (copied from the tree for fast queries)
        int tableCount = tree.getTables().size();
        int columnCount = tree.totalColumnCount();
        int indexCount = tree.totalIndexCount();

        // Step 4 — Generate a unique UUID for this snapshot version
        // WHY UUID AND NOT BIGSERIAL:
        // Explained in V1 migration SQL. UUIDs are environment-agnostic.
        // randomUUID() produces a version 4 UUID — 122 bits of randomness.
        // Collision probability for 1 trillion UUIDs: 1 in a billion. Effectively zero.
        String version = UUID.randomUUID().toString();

        // Step 5 — Build and persist the JPA entity
        SchemaSnapshot snapshot = SchemaSnapshot.builder()
                .snapshotVersion(version)
                .capturedAt(Instant.now())
                .label(label)
                .targetSchema(targetSchema)
                .snapshotData(snapshotData)
                .tableCount(tableCount)
                .columnCount(columnCount)
                .indexCount(indexCount)
                .build();

        SchemaSnapshot saved = snapshotRepository.save(snapshot);
        log.info("Snapshot captured: version={}, tables={}, columns={}, indexes={}",
                version, tableCount, columnCount, indexCount);
        return saved;
    }

    /**
     * Build the full SchemaTree by querying pg_catalog + information_schema.
     *
     * WHAT IS buildSchemaTree DOING STEP BY STEP:
     * 1. Get all table names in the target schema
     * 2. For each table: get its columns (from information_schema.columns)
     * 3. For each table: get its indexes (from pg_catalog.pg_indexes)
     * 4. For each table: get its constraints (from pg_catalog.pg_constraint)
     * 5. Assemble everything into the SchemaTree object hierarchy
     */
    private SchemaTree buildSchemaTree(String schema) {
        List<TableInfo> tables = new ArrayList<>();

        // ── Step 1: Get all user tables in this schema ──────────────────────────
        // information_schema.tables: standard SQL view of tables in the database.
        // table_type = 'BASE TABLE' excludes views, foreign tables, etc.
        // We only want real tables, not views or materialized views.
        List<String> tableNames = jdbcTemplate.queryForList(
                """
                SELECT table_name
                FROM information_schema.tables
                WHERE table_schema = ?
                  AND table_type = 'BASE TABLE'
                ORDER BY table_name
                """,
                String.class, schema);

        log.debug("Found {} tables in schema '{}'", tableNames.size(), schema);

        for (String tableName : tableNames) {
            List<ColumnInfo> columns = queryColumns(schema, tableName);
            List<IndexInfo> indexes = queryIndexes(schema, tableName);
            List<ConstraintInfo> constraints = queryConstraints(schema, tableName);
            String comment = queryTableComment(schema, tableName);

            tables.add(TableInfo.builder()
                    .name(tableName)
                    .comment(comment)
                    .columns(columns)
                    .indexes(indexes)
                    .constraints(constraints)
                    .build());
        }

        return SchemaTree.builder()
                .schemaName(schema)
                .tables(tables)
                .build();
    }

    /**
     * Query all columns for a given table from information_schema.columns.
     *
     * WHAT IS information_schema.columns?
     * A SQL-standard view that returns one row per column in every table.
     * Key columns:
     *   column_name            — e.g., "email", "created_at"
     *   data_type              — e.g., "character varying", "integer", "jsonb", "timestamp with time zone"
     *   is_nullable            — "YES" or "NO" (SQL standard uses YES/NO strings, not booleans)
     *   column_default         — the DEFAULT expression, null if no default
     *   character_maximum_length — for VARCHAR(n): the n value. NULL for TEXT, INTEGER, etc.
     *   ordinal_position       — 1-based column position in the table
     *
     * WHY NOT QUERY pg_attribute DIRECTLY?
     * pg_attribute is lower-level: it uses OIDs and raw type numbers.
     * information_schema.columns translates those into human-readable type names.
     * We use pg_catalog for things information_schema doesn't expose (comments, indexes).
     */
    private List<ColumnInfo> queryColumns(String schema, String table) {
        return jdbcTemplate.query(
                """
                SELECT
                    c.column_name,
                    c.data_type,
                    c.is_nullable,
                    c.column_default,
                    c.character_maximum_length,
                    c.numeric_precision,
                    c.numeric_scale,
                    c.ordinal_position,
                    pg_catalog.col_description(
                        (quote_ident(c.table_schema) || '.' || quote_ident(c.table_name))::regclass::oid,
                        c.ordinal_position
                    ) AS column_comment
                FROM information_schema.columns c
                WHERE c.table_schema = ?
                  AND c.table_name   = ?
                ORDER BY c.ordinal_position
                """,
                (rs, rowNum) -> ColumnInfo.builder()
                        .name(rs.getString("column_name"))
                        .dataType(rs.getString("data_type"))
                        .isNullable(rs.getString("is_nullable"))
                        .columnDefault(rs.getString("column_default"))
                        .characterMaximumLength(rs.getObject("character_maximum_length", Integer.class))
                        .numericPrecision(rs.getObject("numeric_precision", Integer.class))
                        .numericScale(rs.getObject("numeric_scale", Integer.class))
                        .ordinalPosition(rs.getInt("ordinal_position"))
                        .comment(rs.getString("column_comment"))
                        .build(),
                schema, table);
    }

    /**
     * Query all indexes for a table from pg_catalog.pg_indexes.
     *
     * WHAT IS pg_catalog.pg_indexes?
     * A VIEW (not a base table) that joins pg_class, pg_index, pg_namespace, and pg_am.
     * Provides one row per index with:
     *   indexname  — the index name (e.g., "idx_users_email", "users_pkey")
     *   indexdef   — the complete CREATE INDEX statement Postgres would use to recreate it
     *               Example: "CREATE UNIQUE INDEX users_pkey ON public.users USING btree (id)"
     *
     * WHAT IS pg_catalog.pg_index?
     * The base table for index metadata. Each row has:
     *   indisunique  — boolean: is this a UNIQUE index?
     *   indisprimary — boolean: is this the PRIMARY KEY index?
     *   indrelid     — OID of the table this index is on
     *   indexrelid   — OID of the index itself (links to pg_class for the index name)
     *
     * WHY WE JOIN pg_indexes AND pg_index TOGETHER:
     * pg_indexes gives us the human-readable indexdef string.
     * pg_index gives us the boolean flags (isUnique, isPrimary) and index method OID.
     * Neither alone has everything we need — we join them on the index name via pg_class.
     *
     * WHAT IS regclass?
     * A Postgres type that represents an OID of a "relation" (table or index).
     * Casting a text name to ::regclass resolves it to its OID:
     *   'public.users'::regclass → 16384  (the OID of the users table)
     * This is more reliable than string matching because it handles quoted identifiers correctly.
     */
    private List<IndexInfo> queryIndexes(String schema, String table) {
        return jdbcTemplate.query(
                """
                SELECT
                    i.indexname,
                    i.indexdef,
                    ix.indisunique,
                    ix.indisprimary,
                    am.amname AS index_method,
                    pg_get_expr(ix.indpred, ix.indrelid) AS filter_condition
                FROM pg_catalog.pg_indexes i
                JOIN pg_catalog.pg_class  ic ON ic.relname = i.indexname
                JOIN pg_catalog.pg_index  ix ON ix.indexrelid = ic.oid
                JOIN pg_catalog.pg_am     am ON am.oid = ic.relam
                WHERE i.schemaname = ?
                  AND i.tablename  = ?
                ORDER BY i.indexname
                """,
                (rs, rowNum) -> IndexInfo.builder()
                        .name(rs.getString("indexname"))
                        .indexDef(rs.getString("indexdef"))
                        .isUnique(rs.getBoolean("indisunique"))
                        .isPrimary(rs.getBoolean("indisprimary"))
                        .indexMethod(rs.getString("index_method"))
                        .filterCondition(rs.getString("filter_condition"))
                        .build(),
                schema, table);
    }

    /**
     * Query all constraints for a table from pg_catalog.pg_constraint.
     *
     * WHAT IS pg_catalog.pg_constraint?
     * The system catalog table for constraints. Each row has:
     *   conname    — constraint name (e.g., "users_pkey", "fk_orders_user_id")
     *   contype    — constraint type code: 'p'=PRIMARY KEY, 'f'=FOREIGN KEY, 'u'=UNIQUE, 'c'=CHECK
     *   conrelid   — OID of the table this constraint belongs to
     *   confrelid  — OID of the referenced table (for FOREIGN KEY only)
     *
     * WHAT IS pg_get_constraintdef(oid)?
     * A Postgres built-in function that reconstructs the constraint definition SQL.
     * Examples:
     *   PRIMARY KEY constraint: "PRIMARY KEY (id)"
     *   FOREIGN KEY:            "FOREIGN KEY (user_id) REFERENCES users(id) ON DELETE CASCADE"
     *   CHECK:                  "CHECK ((amount > (0)::numeric))"
     *   UNIQUE:                 "UNIQUE (email)"
     * This is what we store as ConstraintInfo.definition — it enables exact comparison in diffs.
     *
     * WHY JOIN pg_class TWICE (once for the table, once for the referenced table)?
     * The first JOIN (c1) resolves conrelid (the constrained table) to a table name.
     * The second LEFT JOIN (c2) resolves confrelid (the referenced table) to its name.
     * LEFT JOIN because only FOREIGN KEY constraints have confrelid — for CHECK/UNIQUE/PK it's 0.
     *
     * WHAT IS LEFT JOIN vs INNER JOIN?
     * INNER JOIN: only returns rows where BOTH sides have a match.
     * LEFT JOIN: returns ALL rows from the left table, with NULL for non-matching right side.
     * We use LEFT JOIN for c2 (referenced table) so CHECK/UNIQUE/PK constraints still appear
     * (their confrelid is 0, which doesn't match any pg_class.oid → would vanish with INNER JOIN).
     */
    private List<ConstraintInfo> queryConstraints(String schema, String table) {
        return jdbcTemplate.query(
                """
                SELECT
                    con.conname AS constraint_name,
                    CASE con.contype
                        WHEN 'p' THEN 'PRIMARY KEY'
                        WHEN 'f' THEN 'FOREIGN KEY'
                        WHEN 'u' THEN 'UNIQUE'
                        WHEN 'c' THEN 'CHECK'
                        ELSE con.contype::text
                    END AS constraint_type,
                    pg_get_constraintdef(con.oid)        AS definition,
                    c2.relname                           AS referenced_table,
                    (
                        SELECT string_agg(a.attname, ', ' ORDER BY a.attnum)
                        FROM pg_attribute a
                        WHERE a.attrelid = con.confrelid
                          AND a.attnum   = ANY(con.confkey)
                    ) AS referenced_columns
                FROM pg_catalog.pg_constraint con
                JOIN pg_catalog.pg_class      c1  ON c1.oid = con.conrelid
                JOIN pg_catalog.pg_namespace  ns  ON ns.oid = c1.relnamespace
                LEFT JOIN pg_catalog.pg_class c2  ON c2.oid = con.confrelid
                WHERE ns.nspname = ?
                  AND c1.relname = ?
                ORDER BY con.conname
                """,
                (rs, rowNum) -> ConstraintInfo.builder()
                        .name(rs.getString("constraint_name"))
                        .constraintType(rs.getString("constraint_type"))
                        .definition(rs.getString("definition"))
                        .referencedTable(rs.getString("referenced_table"))
                        .referencedColumns(rs.getString("referenced_columns"))
                        .build(),
                schema, table);
    }

    /**
     * Query the human-readable comment on a table.
     *
     * WHAT IS obj_description(oid, catalog_name)?
     * A Postgres utility function that returns the comment set via COMMENT ON TABLE x IS '...'.
     * Comments are stored in pg_catalog.pg_description.
     * obj_description() is a convenience wrapper — it takes an OID and catalog name ('pg_class')
     * and returns the comment string or NULL if no comment exists.
     *
     * WHAT IS ::regclass?
     * Already explained in queryIndexes. Here it resolves the table's qualified name
     * (schema.table) to its OID in pg_class, which obj_description then looks up.
     */
    private String queryTableComment(String schema, String table) {
        try {
            return jdbcTemplate.queryForObject(
                    "SELECT obj_description((? || '.' || ?)::regclass::oid, 'pg_class')",
                    String.class, schema, table);
        } catch (Exception e) {
            // Table has no comment — normal, not an error
            return null;
        }
    }

    // ─── Read methods ────────────────────────────────────────────────────────

    public Optional<SchemaSnapshot> findByVersion(String version) {
        return snapshotRepository.findBySnapshotVersion(version);
    }

    /**
     * Reconstruct the SchemaTree object from a stored snapshot's JSONB data.
     *
     * WHAT IS ObjectMapper.treeToValue()?
     * Jackson's ObjectMapper can convert between:
     *   Java objects ↔ JSON strings ↔ JsonNode tree
     * treeToValue(node, Class) takes a JsonNode and deserializes it into a typed Java object.
     * We serialized the tree as JsonNode (valueToTree) when we saved it.
     * We deserialize it back to SchemaTree (treeToValue) when we need to compare two snapshots.
     * Jackson uses reflection to match JSON field names to Java field names.
     */
    public SchemaTree deserializeSnapshot(SchemaSnapshot snapshot) {
        try {
            return objectMapper.treeToValue(snapshot.getSnapshotData(), SchemaTree.class);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Failed to deserialize snapshot " + snapshot.getSnapshotVersion(), e);
        }
    }

    public List<SchemaSnapshot> listRecentSnapshots(String schema, int limit) {
        return snapshotRepository.findRecentBySchema(schema, PageRequest.of(0, limit));
    }
}
