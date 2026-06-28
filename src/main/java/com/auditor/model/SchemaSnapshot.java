package com.auditor.model;

import com.fasterxml.jackson.databind.JsonNode;
import io.hypersistence.utils.hibernate.type.json.JsonType;
import jakarta.persistence.*;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.Type;

import java.time.Instant;

/**
 * SchemaSnapshot — JPA entity mapping to the schema_snapshots table (created by V1 Flyway migration).
 *
 * WHY @Entity HERE BUT NOT FOR DiffResult/SchemaChange:
 * SchemaSnapshot is STORED in our database. We write it on every POST /api/schemas/snapshot.
 * DiffResult and SchemaChange are computed on the fly and returned in API responses — never persisted.
 *
 * THE JSONB MAPPING CHALLENGE:
 * Postgres JSONB is not a standard SQL type. JDBC returns it as a String (org.postgresql.util.PGobject).
 * Standard JPA @Column would map it as a String — we'd have to manually serialize/deserialize JSON.
 * Hypersistence Utils @Type(JsonType.class) tells Hibernate:
 *   "this column is JSONB — use Jackson to serialize/deserialize, tell the JDBC driver it's JSONB"
 * Result: we get a JsonNode (or any Java type) directly. No manual ObjectMapper calls.
 *
 * WHY JsonNode AND NOT A TYPED CLASS (e.g., SchemaTree):
 * The snapshot_data structure may evolve (we add new fields — view definitions, partition info, etc.).
 * JsonNode is flexible — it doesn't fail if new fields appear that aren't in a Java class.
 * We deserialize into typed objects (TableInfo, ColumnInfo) only in SchemaSnapshotService
 * when we need to traverse the tree. The stored form stays as raw JSON.
 */
@Entity
@Table(name = "schema_snapshots")
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class SchemaSnapshot {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    /**
     * UUID string identifying this snapshot version.
     * This is what API callers use in diff requests: GET /api/schemas/diff/{v1}/{v2}
     *
     * WHY @Column(unique = true, nullable = false):
     * Matches the DB constraint (UNIQUE, NOT NULL) in V1 migration.
     * Having the constraint in BOTH Java and SQL means:
     *   - The DB enforces it (even if someone bypasses the app)
     *   - Hibernate validates the entity before INSERT (fail fast in Java, not at DB level)
     */
    @Column(name = "snapshot_version", unique = true, nullable = false, length = 36)
    private String snapshotVersion;

    @Column(name = "captured_at", nullable = false)
    private Instant capturedAt;

    /** Optional human label: "before-release-v2.3", "pre-migration-20240115" */
    @Column(name = "label", length = 255)
    private String label;

    /** Which Postgres schema was snapshotted (usually "public") */
    @Column(name = "target_schema", nullable = false, length = 255)
    private String targetSchema;

    /**
     * The full schema tree: tables, columns, constraints, indexes.
     * Stored as Postgres JSONB. Read/written as Jackson JsonNode.
     *
     * @Type(JsonType.class): Hypersistence Utils handles the JSONB ↔ JsonNode conversion.
     * columnDefinition = "jsonb": tells Hibernate the EXACT Postgres type for DDL generation.
     * (We don't use Hibernate DDL generation — Flyway owns the schema — but this is correct
     * documentation of what the column actually is.)
     */
    @Type(JsonType.class)
    @Column(name = "snapshot_data", nullable = false, columnDefinition = "jsonb")
    private JsonNode snapshotData;

    /** Denormalized count — copied from the snapshot tree for fast queries */
    @Column(name = "table_count", nullable = false)
    private int tableCount;

    @Column(name = "column_count", nullable = false)
    private int columnCount;

    @Column(name = "index_count", nullable = false)
    private int indexCount;
}
