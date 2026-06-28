package com.auditor.repository;

import com.auditor.model.SchemaSnapshot;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * SchemaSnapshotRepository — Spring Data JPA repository for schema_snapshots table.
 *
 * WHY EXTEND JpaRepository AND NOT CrudRepository:
 * JpaRepository extends CrudRepository and adds:
 *   - findAll(Sort) and findAll(Pageable) — for paginated/sorted result sets
 *   - flush(), saveAndFlush() — for explicit transaction control
 *   - deleteAllInBatch() — for bulk deletes without loading entities
 * For a portfolio project, JpaRepository is the standard choice — it provides more
 * capability and signals familiarity with Spring Data's type hierarchy.
 *
 * HOW SPRING DATA GENERATES QUERIES:
 * Method names are parsed at startup time. Spring Data reads "findBySnapshotVersion"
 * and generates: SELECT * FROM schema_snapshots WHERE snapshot_version = ?
 * No SQL written. No @Query needed for simple lookups.
 * Complex queries (like the recent-snapshots query below) use @Query with JPQL or native SQL.
 */
@Repository
public interface SchemaSnapshotRepository extends JpaRepository<SchemaSnapshot, Long> {

    /**
     * Find a snapshot by its UUID version identifier.
     * Used by: SchemaDiffService when looking up both sides of a diff.
     * Used by: SchemaController when returning snapshot details.
     *
     * Spring Data generates: SELECT s FROM SchemaSnapshot s WHERE s.snapshotVersion = :version
     */
    Optional<SchemaSnapshot> findBySnapshotVersion(String snapshotVersion);

    /**
     * Check if a snapshot with this version already exists.
     * Used by SchemaSnapshotService to guard against duplicate UUID generation (extremely rare).
     *
     * Spring Data generates: SELECT COUNT(*) > 0 FROM schema_snapshots WHERE snapshot_version = ?
     */
    boolean existsBySnapshotVersion(String snapshotVersion);

    /**
     * Get the most recent N snapshots for a given schema, ordered newest first.
     * Used by SchemaController's list endpoint.
     *
     * WHY @Query WITH JPQL AND NOT A METHOD NAME:
     * The method name would be:
     *   findByTargetSchemaOrderByCapturedAtDescTop10()
     * That's borderline unreadable. @Query with JPQL (JPA Query Language) is clearer.
     * JPQL uses entity class names and field names (not table/column names).
     * :schema is a named parameter bound by @Param.
     *
     * WHY NOT NATIVE SQL HERE:
     * This query has no Postgres-specific features. JPQL is sufficient and database-portable.
     * We use native SQL only when we need Postgres-specific features (pg_catalog, JSONB operators).
     */
    @Query("SELECT s FROM SchemaSnapshot s WHERE s.targetSchema = :schema ORDER BY s.capturedAt DESC")
    List<SchemaSnapshot> findRecentBySchema(@Param("schema") String schema,
                                            org.springframework.data.domain.Pageable pageable);

    /**
     * Find all snapshots with a specific label (for human-readable lookup).
     * Example: label = "before-release-v2.3"
     */
    List<SchemaSnapshot> findByLabelContainingIgnoreCase(String label);

    /**
     * Get the most recent snapshot for a schema — used when taking a "before" snapshot
     * for comparison against an incoming DDL event.
     *
     * WHY LIMIT TO 1 VIA PAGEABLE AND NOT A NATIVE QUERY WITH LIMIT:
     * Spring Data's Pageable(0, 1) generates a LIMIT 1 in the SQL.
     * Returning Optional<SchemaSnapshot> makes the "no snapshots yet" case explicit.
     */
    @Query("SELECT s FROM SchemaSnapshot s WHERE s.targetSchema = :schema ORDER BY s.capturedAt DESC")
    List<SchemaSnapshot> findLatestBySchema(@Param("schema") String schema,
                                            org.springframework.data.domain.Pageable pageable);
}
