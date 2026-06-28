package com.auditor.service;

import com.auditor.controller.SchemaController;
import com.auditor.exception.GlobalExceptionHandler;
import com.auditor.model.*;
import com.auditor.service.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * SchemaControllerTest — tests the HTTP layer using MockMvc.
 * All services are replaced with Mockito mocks.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @WebMvcTest?
 * ═══════════════════════════════════════════════════════
 * @WebMvcTest is a "slice test" — it starts ONLY the web layer of Spring:
 *   - Spring MVC (DispatcherServlet, controllers, exception handlers)
 *   - MockMvc (the fake HTTP client)
 *   - Jackson (JSON serialization)
 *
 * It does NOT start:
 *   - JPA / Hibernate
 *   - Flyway
 *   - DataSource / connection pool
 *   - Service beans (they must be @MockBean'd explicitly)
 *
 * WHY THIS MATTERS:
 * A @SpringBootTest test starts the ENTIRE context (~15-30 seconds, needs DB).
 * A @WebMvcTest test starts only the web layer (~2-5 seconds, no DB needed).
 * We test HTTP concerns here: status codes, response JSON structure, error handling.
 * Business logic is tested in service unit tests (no HTTP overhead).
 *
 * @WebMvcTest(SchemaController.class) — only loads SchemaController.
 * We also include GlobalExceptionHandler so 404/400 error responses are tested.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS MockMvc?
 * ═══════════════════════════════════════════════════════
 * MockMvc is Spring's test utility for making fake HTTP requests to controllers
 * WITHOUT starting a real HTTP server (no Tomcat, no actual network socket).
 *
 * It intercepts the request in the DispatcherServlet, processes it through the
 * controller, and returns the response — all in memory, in milliseconds.
 *
 * FLUENT API:
 * mockMvc.perform(get("/api/schemas/snapshots"))     ← define the request
 *        .andExpect(status().isOk())                 ← assert HTTP status
 *        .andExpect(content().contentType(JSON))     ← assert Content-Type header
 *        .andExpect(jsonPath("$[0].snapshotVersion") ← assert JSON body
 *            .value("v1"));
 *
 * WHAT IS jsonPath()?
 * JSONPath is an expression language for querying JSON, like XPath for XML.
 *   "$"          → root element
 *   "$[0]"       → first element of a root array
 *   "$.version"  → "version" field of root object
 *   "$.changes[0].changeType" → changeType of first change in changes array
 * Spring's jsonPath() uses the Jayway JSONPath library (included with spring-boot-starter-test).
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @MockBean?
 * ═══════════════════════════════════════════════════════
 * @MockBean is like @Mock but it registers the mock in the Spring context.
 * @WebMvcTest needs the service beans to exist in the context so they can be
 * injected into the controller's constructor.
 * @MockBean creates a mock AND adds it to the Spring context.
 * @Mock (Mockito-only) does NOT add to Spring context — useless in @WebMvcTest.
 *
 * The controller gets the mock injected via @RequiredArgsConstructor.
 * All service methods return null/empty by default until we stub them with when().
 */
@WebMvcTest(controllers = {SchemaController.class, GlobalExceptionHandler.class})
class SchemaControllerTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    // All 5 dependencies of SchemaController must be @MockBean'd
    @MockBean private SchemaSnapshotService snapshotService;
    @MockBean private SchemaDiffService diffService;
    @MockBean private RiskAssessmentService riskService;
    @MockBean private RollbackSqlService rollbackService;
    @MockBean private AiExplanationService aiService;

    // ─── Shared test fixtures ─────────────────────────────────────────────────
    private SchemaSnapshot buildSnapshot(String version) {
        return SchemaSnapshot.builder()
                .id(1L)
                .snapshotVersion(version)
                .capturedAt(Instant.now())
                .targetSchema("public")
                .tableCount(3).columnCount(12).indexCount(4)
                .build();
    }

    private DiffResult buildDiffResult(String v1, String v2) {
        SchemaChange change = SchemaChange.builder()
                .changeType(ChangeType.TABLE_ADDED)
                .tableName("payments")
                .riskLevel(RiskLevel.SAFE)
                .riskReason("Additive change")
                .rollbackSql("DROP TABLE IF EXISTS payments;")
                .build();

        DiffResult result = DiffResult.builder()
                .versionBefore(v1)
                .versionAfter(v2)
                .computedAt(Instant.now())
                .changes(List.of(change))
                .build();
        result.computeSummary();
        return result;
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("POST /api/schemas/snapshot")
    class CaptureSnapshot {

        @Test
        @DisplayName("valid request → 201 CREATED with snapshot body")
        void captureSnapshot_returns201() throws Exception {
            SchemaSnapshot snapshot = buildSnapshot("abc-123");
            when(snapshotService.captureSnapshot(anyString(), any()))
                    .thenReturn(snapshot);

            mockMvc.perform(post("/api/schemas/snapshot")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"schema\":\"public\",\"label\":\"pre-release\"}"))
                    .andExpect(status().isCreated())                           // 201, not 200
                    .andExpect(jsonPath("$.snapshotVersion").value("abc-123"))
                    .andExpect(jsonPath("$.tableCount").value(3));
        }

        @Test
        @DisplayName("no request body → defaults to schema=public, returns 201")
        void captureSnapshot_noBody_usesDefaults() throws Exception {
            SchemaSnapshot snapshot = buildSnapshot("def-456");
            when(snapshotService.captureSnapshot(eq("public"), isNull()))
                    .thenReturn(snapshot);

            // Empty body — controller should handle missing body gracefully
            mockMvc.perform(post("/api/schemas/snapshot")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{}"))
                    .andExpect(status().isCreated());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("GET /api/schemas/snapshots")
    class ListSnapshots {

        @Test
        @DisplayName("returns 200 with JSON array of snapshots")
        void listSnapshots_returns200WithArray() throws Exception {
            when(snapshotService.listRecentSnapshots(eq("public"), eq(10)))
                    .thenReturn(List.of(buildSnapshot("v1"), buildSnapshot("v2")));

            mockMvc.perform(get("/api/schemas/snapshots"))
                    .andExpect(status().isOk())
                    .andExpect(content().contentType(MediaType.APPLICATION_JSON))
                    .andExpect(jsonPath("$.length()").value(2))
                    .andExpect(jsonPath("$[0].snapshotVersion").value("v1"))
                    .andExpect(jsonPath("$[1].snapshotVersion").value("v2"));
        }

        @Test
        @DisplayName("empty schema → returns 200 with empty array")
        void listSnapshots_empty_returns200WithEmptyArray() throws Exception {
            when(snapshotService.listRecentSnapshots(anyString(), anyInt()))
                    .thenReturn(List.of());

            mockMvc.perform(get("/api/schemas/snapshots"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.length()").value(0));
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("GET /api/schemas/snapshots/{version}")
    class GetSnapshot {

        @Test
        @DisplayName("existing version → 200 OK with snapshot")
        void getSnapshot_found_returns200() throws Exception {
            when(snapshotService.findByVersion("abc-123"))
                    .thenReturn(Optional.of(buildSnapshot("abc-123")));

            mockMvc.perform(get("/api/schemas/snapshots/abc-123"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.snapshotVersion").value("abc-123"));
        }

        @Test
        @DisplayName("unknown version → 404 with RFC 9457 ProblemDetail body")
        void getSnapshot_notFound_returns404() throws Exception {
            when(snapshotService.findByVersion("bad-uuid"))
                    .thenReturn(Optional.empty());

            mockMvc.perform(get("/api/schemas/snapshots/bad-uuid"))
                    .andExpect(status().isNotFound())
                    // RFC 9457 ProblemDetail fields
                    .andExpect(jsonPath("$.status").value(404))
                    .andExpect(jsonPath("$.title").value("Resource Not Found"))
                    .andExpect(jsonPath("$.detail").exists());
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("GET /api/schemas/diff/{v1}/{v2}")
    class DiffSnapshots {

        @Test
        @DisplayName("valid diff request → 200 with DiffResult containing changes")
        void diff_valid_returns200WithDiffResult() throws Exception {
            DiffResult raw      = buildDiffResult("v1", "v2");
            DiffResult assessed = buildDiffResult("v1", "v2");
            DiffResult withSql  = buildDiffResult("v1", "v2");

            when(diffService.diff("v1", "v2")).thenReturn(raw);
            when(riskService.assess(raw)).thenReturn(assessed);
            when(rollbackService.generateRollbackSql(assessed)).thenReturn(withSql);

            mockMvc.perform(get("/api/schemas/diff/v1/v2"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.versionBefore").value("v1"))
                    .andExpect(jsonPath("$.versionAfter").value("v2"))
                    .andExpect(jsonPath("$.overallRisk").value("SAFE"))
                    .andExpect(jsonPath("$.changes").isArray())
                    .andExpect(jsonPath("$.changes[0].changeType").value("TABLE_ADDED"))
                    .andExpect(jsonPath("$.changes[0].rollbackSql").exists());
        }

        @Test
        @DisplayName("same version for both → 400 Bad Request")
        void diff_sameVersion_returns400() throws Exception {
            mockMvc.perform(get("/api/schemas/diff/v1/v1"))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.status").value(400));
        }

        @Test
        @DisplayName("unknown version → 404 propagated from service")
        void diff_unknownVersion_returns404() throws Exception {
            when(diffService.diff("bad", "v2"))
                    .thenThrow(new NoSuchElementException("Snapshot not found: bad"));

            mockMvc.perform(get("/api/schemas/diff/bad/v2"))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.detail").value(org.hamcrest.Matchers.containsString("bad")));
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("GET /api/schemas/diff/{v1}/{v2}/ai")
    class DiffWithAi {

        @Test
        @DisplayName("AI endpoint adds aiSummary field to response")
        void diffWithAi_addsSummary() throws Exception {
            DiffResult withSql = buildDiffResult("v1", "v2");

            DiffResult withAi = buildDiffResult("v1", "v2");
            withAi.setAiSummary("This migration is safe. The payments table addition is purely additive.");

            when(diffService.diff("v1", "v2")).thenReturn(buildDiffResult("v1", "v2"));
            when(riskService.assess(any())).thenReturn(buildDiffResult("v1", "v2"));
            when(rollbackService.generateRollbackSql(any())).thenReturn(withSql);
            when(aiService.explainDiff(any())).thenReturn(withAi);

            mockMvc.perform(get("/api/schemas/diff/v1/v2/ai"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.aiSummary").exists())
                    .andExpect(jsonPath("$.aiSummary").isString());
        }
    }
}
