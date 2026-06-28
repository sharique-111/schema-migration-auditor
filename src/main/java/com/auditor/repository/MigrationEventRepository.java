package com.auditor.repository;

import com.auditor.model.MigrationEvent;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

/**
 * MigrationEventRepository — Spring Data JPA repository for migration_events table.
 *
 * migration_events rows are primarily inserted by the Postgres DDL event trigger (V3 migration).
 * This repository provides the read/update interface for our Spring Boot app to:
 *   1. Find unprocessed events (written by the trigger)
 *   2. Mark events as processed after risk assessment
 *   3. Link events to before/after snapshots
 */
@Repository
public interface MigrationEventRepository extends JpaRepository<MigrationEvent, Long> {

    Optional<MigrationEvent> findByEventId(String eventId);

    /**
     * Find all events not yet processed by our risk assessment pipeline.
     * This is the primary polling query — called on startup and/or on a schedule.
     *
     * WHY @Query WITH native = true HERE:
     * The DB has a partial index: CREATE INDEX idx_events_unprocessed ON migration_events (occurred_at)
     *   WHERE NOT processed;
     * JPQL (non-native) generates: WHERE e.processed = false ORDER BY e.occurredAt ASC
     * Native SQL: WHERE NOT processed ORDER BY occurred_at ASC
     * The native WHERE NOT processed uses the partial index correctly.
     * JPQL's WHERE e.processed = false also uses it (Hibernate translates correctly),
     * but native SQL makes the index usage explicit and verifiable with EXPLAIN ANALYZE.
     *
     * WHY ORDER BY occurred_at ASC (oldest first):
     * Process events in chronological order. A later event might depend on an earlier one
     * (e.g., ALTER TABLE on a table that was just CREATE'd). Processing in order maintains
     * causality.
     */
    @Query(value = "SELECT * FROM migration_events WHERE NOT processed ORDER BY occurred_at ASC",
           nativeQuery = true)
    List<MigrationEvent> findUnprocessedEvents();

    /**
     * Count unprocessed events — used by the health endpoint and dashboard.
     * Returns 0 quickly (index scan) without loading entity objects.
     */
    @Query(value = "SELECT COUNT(*) FROM migration_events WHERE NOT processed", nativeQuery = true)
    long countUnprocessedEvents();

    /**
     * Bulk mark events as processed after the processing pipeline completes.
     *
     * WHY @Modifying:
     * This is an UPDATE query, not a SELECT. Spring Data requires @Modifying on any
     * @Query that modifies data (INSERT, UPDATE, DELETE). Without it, Spring throws
     * "Modifying queries can only use void or int/Integer as return type".
     *
     * WHY BULK UPDATE AND NOT event.setProcessed(true) + save():
     * If we process 50 events in a batch, saving them one by one = 50 UPDATE statements.
     * This single UPDATE ... WHERE id IN (...) = 1 UPDATE statement.
     * For small batches the difference is minor, but demonstrating awareness of N+1 update
     * problems is good interview material.
     */
    @Modifying
    @Query("UPDATE MigrationEvent e SET e.processed = true WHERE e.id IN :ids")
    void markProcessed(@Param("ids") List<Long> ids);

    /**
     * Link a before-snapshot to an event after the snapshot is taken.
     * Called by SchemaSnapshotService when a snapshot is taken and we need to connect it
     * to the most recent unlinked event.
     */
    @Modifying
    @Query("UPDATE MigrationEvent e SET e.snapshotBefore = :version WHERE e.id = :id")
    void linkSnapshotBefore(@Param("id") Long id, @Param("version") String version);

    @Modifying
    @Query("UPDATE MigrationEvent e SET e.snapshotAfter = :version WHERE e.id = :id")
    void linkSnapshotAfter(@Param("id") Long id, @Param("version") String version);

    /** Get recent events for a specific object (e.g., all events touching the 'users' table) */
    @Query(value = """
            SELECT * FROM migration_events
            WHERE object_identity ILIKE :pattern
            ORDER BY occurred_at DESC
            LIMIT :limit
            """, nativeQuery = true)
    List<MigrationEvent> findByObjectIdentityPattern(@Param("pattern") String pattern,
                                                      @Param("limit") int limit);

    /** Find events by command type — e.g., all DROP TABLE events */
    List<MigrationEvent> findByCommandTagOrderByOccurredAtDesc(String commandTag);
}
