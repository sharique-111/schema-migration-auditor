package com.auditor.controller;

import com.auditor.model.DiffResult;
import com.auditor.model.SchemaSnapshot;
import com.auditor.service.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

/**
 * SchemaController — REST API for snapshot capture and schema diff operations.
 *
 * BASE PATH: /api/schemas
 *
 * ENDPOINTS:
 *   POST   /api/schemas/snapshot              → capture a new schema snapshot
 *   GET    /api/schemas/snapshots             → list recent snapshots
 *   GET    /api/schemas/snapshots/{version}   → get one snapshot by version UUID
 *   GET    /api/schemas/diff/{v1}/{v2}        → diff two snapshots (risk + rollback SQL)
 *   GET    /api/schemas/diff/{v1}/{v2}/ai     → diff + AI explanation
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @RestController?
 * ═══════════════════════════════════════════════════════
 * @RestController = @Controller + @ResponseBody.
 *
 * @Controller marks this class as a Spring MVC controller — Spring scans for it
 * and registers its @RequestMapping methods as HTTP endpoints.
 *
 * @ResponseBody on each method would mean: "serialize the return value to JSON
 * and write it directly to the HTTP response body" (instead of treating the return
 * value as a view name for template rendering).
 *
 * @RestController applies @ResponseBody to ALL methods at once — the standard choice
 * for JSON REST APIs. If you were building a server-side HTML app (Thymeleaf, JSP),
 * you'd use @Controller without @ResponseBody.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @RequestMapping?
 * ═══════════════════════════════════════════════════════
 * @RequestMapping at the class level sets the BASE PATH for all methods in the class.
 * All endpoints here start with /api/schemas — we write it once at the class level,
 * not repeated on every method.
 *
 * Method-level annotations (@GetMapping, @PostMapping) add to the base path:
 *   @RequestMapping("/api/schemas") + @GetMapping("/snapshots") = GET /api/schemas/snapshots
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS ResponseEntity<T>?
 * ═══════════════════════════════════════════════════════
 * ResponseEntity<T> is Spring's wrapper for an HTTP response. It contains:
 *   - The response body (the T)
 *   - HTTP status code (200, 201, 404, etc.)
 *   - HTTP headers (Content-Type, Location, etc.)
 *
 * WHY USE ResponseEntity INSTEAD OF RETURNING T DIRECTLY?
 * Returning T directly always produces HTTP 200. But:
 *   - POST /snapshot should return 201 CREATED (not 200 OK)
 *   - 201 CREATED should include a Location header pointing to the new resource
 *   - Error cases need non-200 codes (handled by GlobalExceptionHandler)
 * ResponseEntity gives us explicit control over all of this.
 *
 * BUILDER PATTERN:
 *   ResponseEntity.status(HttpStatus.CREATED).body(snapshot) → 201 with body
 *   ResponseEntity.ok(result)                                → 200 with body
 *   ResponseEntity.noContent().build()                       → 204 with no body
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @PathVariable vs @RequestParam vs @RequestBody?
 * ═══════════════════════════════════════════════════════
 * @PathVariable: extracts a value FROM THE URL PATH.
 *   @GetMapping("/diff/{v1}/{v2}") + @PathVariable String v1
 *   → GET /api/schemas/diff/abc-123/def-456 → v1="abc-123", v2="def-456"
 *
 * @RequestParam: extracts a value from the QUERY STRING (?key=value).
 *   @GetMapping("/snapshots") + @RequestParam(defaultValue="public") String schema
 *   → GET /api/schemas/snapshots?schema=analytics → schema="analytics"
 *   → GET /api/schemas/snapshots               → schema="public" (default)
 *
 * @RequestBody: deserializes the HTTP request body (JSON) into a Java object.
 *   Used for POST/PUT where the client sends JSON data.
 *   → POST /api/schemas/snapshot with body {"schema":"public","label":"pre-release"}
 *
 * ═══════════════════════════════════════════════════════
 * CONTROLLER RESPONSIBILITY (THIN LAYER PRINCIPLE)
 * ═══════════════════════════════════════════════════════
 * Controllers should be THIN. Their job is:
 *   1. Receive the HTTP request, extract parameters
 *   2. Call the appropriate service(s)
 *   3. Wrap the result in a ResponseEntity with the right HTTP status
 *   4. Return it
 *
 * Controllers should NOT contain business logic. No SQL, no diffing, no risk calculations.
 * Everything interesting happens in the service layer.
 * This makes controllers easy to test with MockMvc (mock the services, test the HTTP layer only).
 * This makes services easy to test without HTTP at all (just call the method directly).
 */
@Slf4j
@RestController
@RequestMapping("/api/schemas")
@RequiredArgsConstructor
public class SchemaController {

    private final SchemaSnapshotService snapshotService;
    private final SchemaDiffService diffService;
    private final RiskAssessmentService riskService;
    private final RollbackSqlService rollbackService;
    private final AiExplanationService aiService;

    // ─────────────────────────────────────────────────────────────────────────
    // SNAPSHOT ENDPOINTS
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * POST /api/schemas/snapshot
     * Capture a new snapshot of the target schema.
     *
     * REQUEST BODY (JSON):
     * {
     *   "schema": "public",          // optional, defaults to "public"
     *   "label": "before-release"    // optional, human label
     * }
     *
     * RESPONSE: 201 CREATED with the saved SchemaSnapshot as JSON body.
     *
     * WHAT IS @RequestBody Map<String, String>?
     * We accept a simple key-value JSON object. We could create a dedicated
     * SnapshotRequest DTO class, but Map<String, String> is sufficient for 2 fields.
     * In a production API with validation requirements (@NotBlank, @Size), a DTO with
     * Bean Validation annotations (@Valid) would be the correct choice.
     *
     * WHY 201 AND NOT 200?
     * HTTP semantics:
     *   200 OK     → request succeeded, returning existing data
     *   201 CREATED → request succeeded AND created a new resource
     * POST /snapshot creates a new row in schema_snapshots → 201 is semantically correct.
     * Senior engineers notice this distinction. Default @PostMapping returns 200 without
     * ResponseEntity — using ResponseEntity.status(CREATED) shows HTTP literacy.
     */
    @PostMapping("/snapshot")
    public ResponseEntity<SchemaSnapshot> captureSnapshot(
            @RequestBody(required = false) Map<String, String> body) {

        // Extract parameters with defaults — defensive null handling
        String schema = body != null ? body.getOrDefault("schema", "public") : "public";
        String label  = body != null ? body.get("label") : null;

        log.info("POST /api/schemas/snapshot — schema={}, label={}", schema, label);
        SchemaSnapshot snapshot = snapshotService.captureSnapshot(schema, label);
        return ResponseEntity.status(201).body(snapshot);
    }

    /**
     * GET /api/schemas/snapshots?schema=public&limit=10
     * List recent snapshots for a schema, newest first.
     *
     * WHAT IS @RequestParam(defaultValue = "...")?
     * If the query parameter is not present in the URL, Spring uses the defaultValue.
     * GET /api/schemas/snapshots              → schema="public", limit=10
     * GET /api/schemas/snapshots?schema=analytics&limit=5 → overrides both
     *
     * RESPONSE: 200 OK with List<SchemaSnapshot> as JSON array.
     * The Jackson ObjectMapper (auto-configured by Spring Boot) serializes the List
     * to a JSON array. Each SchemaSnapshot becomes a JSON object.
     * The JSONB snapshotData field (stored as JsonNode) is included inline — the full
     * schema tree is in the response. For large schemas this could be verbose.
     * A production API would use a projection DTO that excludes snapshotData from the list
     * endpoint and includes it only in the single-item GET endpoint.
     */
    @GetMapping("/snapshots")
    public ResponseEntity<List<SchemaSnapshot>> listSnapshots(
            @RequestParam(defaultValue = "public") String schema,
            @RequestParam(defaultValue = "10") int limit) {

        log.debug("GET /api/schemas/snapshots — schema={}, limit={}", schema, limit);
        List<SchemaSnapshot> snapshots = snapshotService.listRecentSnapshots(schema, limit);
        return ResponseEntity.ok(snapshots);
    }

    /**
     * GET /api/schemas/snapshots/{version}
     * Get a single snapshot by its version UUID.
     *
     * RESPONSE:
     *   200 OK   + SchemaSnapshot body  → found
     *   404 NOT FOUND (from GlobalExceptionHandler when NoSuchElementException is thrown)
     *
     * WHAT IS Optional.orElseThrow()?
     * SchemaSnapshotService.findByVersion() returns Optional<SchemaSnapshot>.
     * Optional.orElseThrow() either:
     *   - Returns the value if present
     *   - Throws the supplied exception if empty
     * We throw NoSuchElementException which GlobalExceptionHandler maps to 404.
     *
     * WHY NOT RETURN Optional<ResponseEntity> OR ResponseEntity<Optional<...>>?
     * Those patterns push the "not found" decision into the controller — messy.
     * Throwing an exception and letting the handler map it to 404 is cleaner and consistent.
     * All "not found" cases in the whole app produce the same 404 ProblemDetail structure.
     */
    @GetMapping("/snapshots/{version}")
    public ResponseEntity<SchemaSnapshot> getSnapshot(@PathVariable String version) {
        log.debug("GET /api/schemas/snapshots/{}", version);
        SchemaSnapshot snapshot = snapshotService.findByVersion(version)
                .orElseThrow(() -> new java.util.NoSuchElementException(
                        "Snapshot not found: " + version));
        return ResponseEntity.ok(snapshot);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // DIFF ENDPOINTS
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * GET /api/schemas/diff/{versionBefore}/{versionAfter}
     * Compare two snapshots. Returns full diff with risk assessment and rollback SQL.
     *
     * THIS IS THE CORE ENDPOINT — the one that demonstrates everything:
     *   1. SchemaDiffService computes the set-theory diff
     *   2. RiskAssessmentService classifies each change
     *   3. RollbackSqlService generates inverse DDL
     *   4. Returns DiffResult with all three enrichments
     *
     * PIPELINE PATTERN:
     * result = diff(v1, v2)         → raw changes, no risk
     * result = assess(result)       → risk levels + reasons added
     * result = rollback(result)     → rollback SQL added
     *
     * WHY THREE SEPARATE SERVICE CALLS AND NOT ONE SERVICE THAT DOES ALL THREE?
     * Each service has a single responsibility (SRP — Single Responsibility Principle):
     *   diffService    → find WHAT changed
     *   riskService    → judge HOW RISKY each change is
     *   rollbackService → generate HOW TO REVERSE each change
     * This separation means:
     *   - You can test each independently (unit tests don't need DB)
     *   - You can call them selectively (diff without rollback SQL for a quick check)
     *   - You can add a new service (e.g., ComplianceCheckService) without touching the others
     *
     * RESPONSE TIME EXPECTATION:
     * For a schema with 50 tables: diff is O(tables * columns) — fast, under 100ms.
     * For schemas with 500+ tables and deep JSONB: could be 500ms-1s.
     * Both snapshots are already in the DB — no pg_catalog queries here, just JSONB deserialization.
     */
    @GetMapping("/diff/{versionBefore}/{versionAfter}")
    public ResponseEntity<DiffResult> diffSnapshots(
            @PathVariable String versionBefore,
            @PathVariable String versionAfter) {

        log.info("GET /api/schemas/diff/{}/{}", versionBefore, versionAfter);

        if (versionBefore.equals(versionAfter)) {
            throw new IllegalArgumentException(
                    "versionBefore and versionAfter must be different snapshots");
        }

        DiffResult result = diffService.diff(versionBefore, versionAfter);
        result = riskService.assess(result);
        result = rollbackService.generateRollbackSql(result);

        return ResponseEntity.ok(result);
    }

    /**
     * GET /api/schemas/diff/{versionBefore}/{versionAfter}/ai
     * Same as above, but also calls Claude for a plain-English AI summary.
     *
     * WHY A SEPARATE /ai ENDPOINT AND NOT A QUERY PARAMETER?
     * Options:
     *   A) Query param:  GET /diff/{v1}/{v2}?ai=true
     *   B) Separate URL: GET /diff/{v1}/{v2}/ai   ← we chose this
     *
     * URL approach signals a DIFFERENT RESOURCE — a diff result with AI enrichment
     * is meaningfully different from one without. Separate URL makes it cacheable
     * separately (the non-AI result can be cached aggressively; the AI result is dynamic).
     * Also cleaner in API documentation — two separate entries with different response descriptions.
     * Query param is simpler but blurs the resource concept.
     *
     * PERFORMANCE NOTE:
     * This endpoint makes an external HTTP call to Anthropic (~1-3 seconds).
     * The non-AI endpoint (/diff/{v1}/{v2}) is pure in-memory computation (~50-200ms).
     * Separating them lets callers choose: fast local analysis OR slower AI-enriched analysis.
     */
    @GetMapping("/diff/{versionBefore}/{versionAfter}/ai")
    public ResponseEntity<DiffResult> diffSnapshotsWithAi(
            @PathVariable String versionBefore,
            @PathVariable String versionAfter) {

        log.info("GET /api/schemas/diff/{}/{}/ai", versionBefore, versionAfter);

        if (versionBefore.equals(versionAfter)) {
            throw new IllegalArgumentException(
                    "versionBefore and versionAfter must be different snapshots");
        }

        DiffResult result = diffService.diff(versionBefore, versionAfter);
        result = riskService.assess(result);
        result = rollbackService.generateRollbackSql(result);
        result = aiService.explainDiff(result);   // ← adds aiSummary

        return ResponseEntity.ok(result);
    }
}