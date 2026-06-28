package com.auditor.controller;

import com.auditor.model.MigrationEvent;
import com.auditor.repository.MigrationEventRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * MigrationController — REST API for DDL event records captured by the Postgres trigger.
 *
 * BASE PATH: /api/migrations
 *
 * ENDPOINTS:
 *   GET    /api/migrations/events              → list all captured DDL events
 *   GET    /api/migrations/events/unprocessed  → events not yet analyzed
 *   GET    /api/migrations/events/{eventId}    → single event by UUID
 *   POST   /api/migrations/events/{eventId}/process → mark an event as processed
 *   GET    /api/migrations/events/table/{tableName} → events touching a specific table
 *   GET    /api/migrations/stats               → summary statistics
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS THIS CONTROLLER DEMONSTRATING?
 * ═══════════════════════════════════════════════════════
 * The migration_events table is populated by the Postgres DDL event trigger (V3 migration).
 * This controller exposes those captured events as a REST API.
 *
 * It answers the question: "what schema changes has anyone made to this database,
 * from ANY tool (DBeaver, psql, pgAdmin, Flyway in another service) — not just our app?"
 *
 * This is the passive monitoring capability that sets this project apart.
 * Most tools only track changes made through THEIR interface. Our trigger tracks everything.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @Transactional ON A CONTROLLER METHOD?
 * ═══════════════════════════════════════════════════════
 * Normally, @Transactional belongs on @Service methods, not controllers.
 * The "transaction should start at the service layer" is a common principle.
 *
 * We use it on one controller method here (processEvent) because that method
 * coordinates two repository operations that MUST be atomic:
 *   1. Load the event
 *   2. Mark it as processed
 * If step 2 fails after step 1 succeeds, the event is incorrectly marked as "in progress"
 * (lost between the two calls). Wrapping them in a transaction means both succeed or both fail.
 *
 * WHY NOT MOVE THIS TO A SERVICE?
 * For a portfolio project, this is acceptable. In a production codebase with more complex
 * processing logic, we'd have a MigrationEventProcessingService that owns the transaction.
 */
@Slf4j
@RestController
@RequestMapping("/api/migrations")
@RequiredArgsConstructor
public class MigrationController {

    private final MigrationEventRepository eventRepository;

    /**
     * GET /api/migrations/events?limit=50
     * List all captured DDL events, newest first.
     *
     * WHAT YOU'LL SEE IN RESPONSE:
     * After your app starts with the DDL trigger installed (V3 migration), every
     * CREATE/ALTER/DROP you run in DBeaver or psql appears here automatically.
     *
     * WHY LIMIT PARAMETER:
     * A busy database can have thousands of DDL events. Returning all of them without
     * pagination would be slow and memory-intensive. We default to 50 — enough to see
     * recent activity without overwhelming the response.
     * A production API would use cursor-based pagination (WHERE id < :cursor LIMIT 50)
     * rather than OFFSET-based (OFFSET 1000 LIMIT 50) because OFFSET scans and discards
     * rows — gets slower as offset increases. Cursor-based is O(1) regardless of page depth.
     */
    @GetMapping("/events")
    public ResponseEntity<List<MigrationEvent>> listEvents(
            @RequestParam(defaultValue = "50") int limit) {

        log.debug("GET /api/migrations/events — limit={}", limit);
        // Spring Data's findAll(Pageable) with Sort handles the ORDER BY occurred_at DESC
        var pageable = org.springframework.data.domain.PageRequest.of(
                0, Math.min(limit, 200),  // cap at 200 — protect against ?limit=999999
                org.springframework.data.domain.Sort.by("occurredAt").descending());
        return ResponseEntity.ok(eventRepository.findAll(pageable).getContent());
    }

    /**
     * GET /api/migrations/events/unprocessed
     * List events captured by the DDL trigger that haven't been analyzed yet.
     *
     * WHY THIS ENDPOINT IS USEFUL:
     * After leaving the app running overnight, a developer might have run ALTER TABLE
     * directly in DBeaver. This endpoint shows those unprocessed events.
     * A cron job (or scheduled @Scheduled method) could poll this and automatically
     * run risk assessment on each — a natural extension to add after the portfolio demo.
     *
     * THE PARTIAL INDEX PAYS OFF HERE:
     * The DB has: CREATE INDEX idx_events_unprocessed ON migration_events (occurred_at)
     *             WHERE NOT processed;
     * This query (WHERE NOT processed ORDER BY occurred_at ASC) uses that index directly.
     * Result: O(unprocessed_count) instead of O(total_event_count).
     * As millions of events accumulate and get processed, this query stays fast.
     */
    @GetMapping("/events/unprocessed")
    public ResponseEntity<List<MigrationEvent>> listUnprocessed() {
        log.debug("GET /api/migrations/events/unprocessed");
        return ResponseEntity.ok(eventRepository.findUnprocessedEvents());
    }

    /**
     * GET /api/migrations/events/{eventId}
     * Get a single DDL event by its UUID.
     *
     * The eventId is the UUID generated by gen_random_uuid() in the DDL trigger function.
     * Not to be confused with the database auto-increment id (Long).
     * We expose the UUID in the API (not the internal Long id) because:
     *   - UUIDs are stable across database dumps/restores
     *   - Internal auto-increment ids leak database implementation details
     *   - UUIDs are common in distributed systems (can be generated before DB write)
     */
    @GetMapping("/events/{eventId}")
    public ResponseEntity<MigrationEvent> getEvent(@PathVariable String eventId) {
        log.debug("GET /api/migrations/events/{}", eventId);
        MigrationEvent event = eventRepository.findByEventId(eventId)
                .orElseThrow(() -> new NoSuchElementException("Event not found: " + eventId));
        return ResponseEntity.ok(event);
    }

    /**
     * POST /api/migrations/events/{eventId}/process
     * Mark a DDL event as processed (analyzed, rollback SQL generated, etc.).
     *
     * WHY POST AND NOT PUT OR PATCH?
     * HTTP verb semantics for state transitions:
     *   PUT   → replace the ENTIRE resource with the request body (idempotent)
     *   PATCH → partially update the resource (idempotent)
     *   POST  → trigger an ACTION on a resource (not necessarily idempotent)
     *
     * "Process this event" is an ACTION, not a data update.
     * Using POST /events/{id}/process (a "sub-resource action") is the REST pattern for this.
     * Alternative REST pattern: PATCH /events/{id} with body {"processed": true}
     * Both are valid. The action-based URL is more explicit about intent.
     *
     * WHAT IS @Transactional HERE:
     * findByEventId() and markProcessed() are two DB operations.
     * If they're in the same transaction:
     *   - Both see the same database state (consistent read)
     *   - If markProcessed() fails, findByEventId() result is rolled back (no partial state)
     * Spring's @Transactional on this method wraps everything between the method enter
     * and exit in one database transaction.
     */
    @PostMapping("/events/{eventId}/process")
    @Transactional
    public ResponseEntity<Map<String, Object>> processEvent(@PathVariable String eventId) {
        log.info("POST /api/migrations/events/{}/process", eventId);

        MigrationEvent event = eventRepository.findByEventId(eventId)
                .orElseThrow(() -> new NoSuchElementException("Event not found: " + eventId));

        if (event.isProcessed()) {
            // Idempotent: already processed is not an error — return current state
            return ResponseEntity.ok(Map.of(
                    "eventId", eventId,
                    "processed", true,
                    "message", "Event was already processed"
            ));
        }

        eventRepository.markProcessed(List.of(event.getId()));

        return ResponseEntity.ok(Map.of(
                "eventId", eventId,
                "processed", true,
                "message", "Event marked as processed"
        ));
    }

    /**
     * GET /api/migrations/events/table/{tableName}
     * Find all DDL events that touched a specific table, newest first.
     *
     * EXAMPLE USE CASE:
     * "Show me the history of changes to the 'users' table across all migrations."
     * This queries migration_events.object_identity ILIKE '%tableName%'.
     *
     * WHAT IS ILIKE?
     * ILIKE is Postgres's case-insensitive LIKE operator.
     * LIKE '%users%'  → case-sensitive: matches "public.users" but not "PUBLIC.USERS"
     * ILIKE '%users%' → case-insensitive: matches both
     * Standard SQL has no ILIKE — it's a Postgres extension.
     * MySQL uses LIKE (case-insensitive by default for most collations).
     *
     * The pattern "%" + tableName + "%" matches any object_identity containing the table name:
     *   "public.users"         → matched by ILIKE '%users%'
     *   "public.users_pkey"    → also matched (idx on users table)
     * Imprecise but useful for exploration. A production system might use exact schema.table matching.
     */
    @GetMapping("/events/table/{tableName}")
    public ResponseEntity<List<MigrationEvent>> getEventsByTable(
            @PathVariable String tableName,
            @RequestParam(defaultValue = "20") int limit) {

        log.debug("GET /api/migrations/events/table/{}", tableName);
        String pattern = "%" + tableName + "%";
        return ResponseEntity.ok(
                eventRepository.findByObjectIdentityPattern(pattern, Math.min(limit, 100)));
    }

    /**
     * GET /api/migrations/stats
     * Summary statistics about the DDL event log.
     *
     * RESPONSE (JSON):
     * {
     *   "totalEvents": 47,
     *   "unprocessedEvents": 3,
     *   "processedEvents": 44
     * }
     *
     * WHY Map<String, Object> AND NOT A STATS DTO?
     * For a simple 3-field summary returned once, a DTO class is overkill.
     * Map.of() produces a clean JSON object. If this endpoint grows (more fields,
     * nested objects, breakdown by command_tag), a dedicated StatsResponse DTO
     * would become the right choice.
     *
     * WHAT IS Map.of()?
     * Java 9+: creates an immutable map from alternating key-value pairs.
     * Map.of("key1", val1, "key2", val2, ...) — up to 10 pairs.
     * For more pairs, use Map.ofEntries(Map.entry(...), ...).
     * The resulting Map throws UnsupportedOperationException on put() — truly immutable.
     * Jackson serializes it to a JSON object just like a mutable HashMap.
     */
    @GetMapping("/stats")
    public ResponseEntity<Map<String, Object>> getStats() {
        long total = eventRepository.count();               // SELECT COUNT(*) FROM migration_events
        long unprocessed = eventRepository.countUnprocessedEvents(); // uses partial index

        return ResponseEntity.ok(Map.of(
                "totalEvents", total,
                "unprocessedEvents", unprocessed,
                "processedEvents", total - unprocessed
        ));
    }
}