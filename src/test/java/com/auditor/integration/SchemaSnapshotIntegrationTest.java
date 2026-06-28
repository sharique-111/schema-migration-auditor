package com.auditor.integration;

import com.auditor.model.SchemaSnapshot;
import com.auditor.model.SnapshotModel.SchemaTree;
import com.auditor.model.SnapshotModel.TableInfo;
import com.auditor.service.SchemaSnapshotService;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * SchemaSnapshotIntegrationTest — tests pg_catalog queries against a REAL Postgres instance.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS AN INTEGRATION TEST?
 * ═══════════════════════════════════════════════════════
 * An integration test verifies that MULTIPLE components work together correctly.
 * Here: SchemaSnapshotService + JdbcTemplate + real Postgres + real pg_catalog.
 *
 * WHY WE NEED REAL POSTGRES (cannot use H2):
 * Our JdbcTemplate queries target:
 *   - pg_catalog.pg_indexes (Postgres-only system view)
 *   - pg_catalog.pg_constraint (Postgres-only system catalog)
 *   - pg_catalog.pg_class, pg_attribute (Postgres-only)
 *   - obj_description() (Postgres-only function)
 *   - pg_get_constraintdef() (Postgres-only function)
 *   - The DDL event trigger (V3) is Postgres-only
 * H2's compatibility mode doesn't have any of these. There is no substitute — we NEED
 * a real Postgres instance for this test to be meaningful.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS TESTCONTAINERS?
 * ═══════════════════════════════════════════════════════
 * Testcontainers is a Java library that manages Docker containers in tests.
 * It:
 *   1. Pulls the Postgres Docker image (if not cached locally)
 *   2. Starts a container on a RANDOM available port (avoids port conflicts)
 *   3. Waits until Postgres is ready to accept connections (health check)
 *   4. Provides the connection URL, username, password via container.getJdbcUrl() etc.
 *   5. Tears down the container after the test class finishes
 *
 * Testcontainers containers are created ONCE per test class (not per test method)
 * because starting a container takes ~5-10 seconds.
 * All test methods share the same container — they must clean up after themselves.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @Testcontainers?
 * ═══════════════════════════════════════════════════════
 * JUnit 5 extension that processes @Container annotations.
 * It manages the container lifecycle: starts before the test class, stops after.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @Container?
 * ═══════════════════════════════════════════════════════
 * Marks a field as a Testcontainers-managed container.
 * static = container is shared across all test methods (started ONCE).
 * Non-static = new container per test method (expensive — avoid).
 *
 * PostgreSQLContainer("postgres:14.4") pulls the specific postgres:14.4 image.
 * We match our dev environment's Postgres version. This ensures we test against
 * the same Postgres version as production.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @DynamicPropertySource?
 * ═══════════════════════════════════════════════════════
 * The Testcontainers container starts on a RANDOM port (e.g., 54321).
 * Our application.yml says port 5432. That's wrong for the test container.
 *
 * @DynamicPropertySource overrides Spring properties AFTER the container starts
 * but BEFORE the Spring context initializes. It tells Spring:
 *   "Use THIS datasource URL (with the container's random port), not application.yml"
 *
 * This is the bridge between Testcontainers and Spring Boot.
 * Without it, Spring would try to connect to localhost:5432 (your dev DB) — tests
 * would interfere with your real database. With it, tests use an isolated container.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @SpringBootTest?
 * ═══════════════════════════════════════════════════════
 * Loads the FULL Spring application context (unlike @WebMvcTest which is a slice).
 * Starts: DataSource, JPA, Flyway, all service beans, all repository beans.
 * Does NOT start a real Tomcat by default (webEnvironment = NONE is the default).
 *
 * Flyway runs our V1, V2, V3 migrations on the Testcontainers database.
 * V3 installs the DDL event trigger. All our application tables are created.
 * We then create test tables in @BeforeEach and clean them up in @AfterEach.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @ActiveProfiles("test")?
 * ═══════════════════════════════════════════════════════
 * Activates the "test" Spring profile, which loads application-test.yml ON TOP OF
 * application.yml. application-test.yml disables AI (claude.api.key = disabled)
 * so tests never make real API calls to Anthropic.
 * @DynamicPropertySource then overrides the datasource URL to point to the container.
 */
@SpringBootTest
@Testcontainers
@ActiveProfiles("test")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SchemaSnapshotIntegrationTest {

    /**
     * The Postgres container — shared across all test methods in this class.
     *
     * WHY static:
     * static = one container for the whole class (created once, ~8 seconds).
     * Non-static = new container per test method (8s * N tests = very slow).
     *
     * .withReuse(false): don't reuse containers across test runs.
     * Reuse can cause state leakage between test runs (tables from run 1 still exist in run 2).
     * For CI/CD, always fresh containers are safer.
     */
    @Container
    static PostgreSQLContainer<?> postgres = new PostgreSQLContainer<>("postgres:14.4")
            .withDatabaseName("schema_auditor_test")
            .withUsername("test")
            .withPassword("test")
            .withReuse(false);

    /**
     * Override the Spring datasource to use the Testcontainers DB, not application.yml.
     *
     * WHAT IS DynamicPropertyRegistry?
     * A callback that lets you add/override Spring Environment properties programmatically.
     * The lambda () -> postgres.getJdbcUrl() is called AFTER the container starts
     * (so getJdbcUrl() returns the actual running container's URL, not null).
     */
    @DynamicPropertySource
    static void overrideDataSource(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", postgres::getJdbcUrl);
        registry.add("spring.datasource.username", postgres::getUsername);
        registry.add("spring.datasource.password", postgres::getPassword);
        // Flyway also needs the datasource — Spring Boot auto-wires it from the above properties
    }

    @Autowired
    private SchemaSnapshotService snapshotService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    // ─── Test table constants ─────────────────────────────────────────────────
    private static final String TEST_TABLE    = "it_test_users";
    private static final String TARGET_SCHEMA = "public";

    /**
     * Create a test table in the Testcontainers Postgres before each test.
     * This gives SchemaSnapshotService something real to snapshot.
     *
     * WHY CREATE TABLES IN TESTS AND NOT USE FLYWAY FIXTURES?
     * Test tables need to be isolated per test method (each test creates/drops its own tables).
     * Flyway migrations run once at startup — they can't be per-test-method.
     * We use raw JdbcTemplate DDL for test fixtures.
     * This is also a test of the DDL trigger — creating tables fires the trigger.
     *
     * WHY @BeforeEach AND NOT @BeforeAll?
     * @BeforeAll runs once before the class — all test methods share the same DB state.
     * Tests that drop tables would break subsequent tests.
     * @BeforeEach gives each test a fresh starting state. Safer.
     */
    @BeforeEach
    void createTestTable() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS " + TEST_TABLE);
        jdbcTemplate.execute("""
                CREATE TABLE %s (
                    id          BIGSERIAL PRIMARY KEY,
                    username    VARCHAR(100) NOT NULL UNIQUE,
                    email       TEXT,
                    score       INTEGER DEFAULT 0,
                    created_at  TIMESTAMPTZ NOT NULL DEFAULT NOW()
                )
                """.formatted(TEST_TABLE));
    }

    /**
     * Clean up after each test — drop the test table so it doesn't affect other tests.
     *
     * WHY DROP IF EXISTS:
     * If the test itself dropped the table (testing DROP detection), this won't fail.
     * IF EXISTS makes the cleanup idempotent — safe to run even if the table doesn't exist.
     */
    @AfterEach
    void dropTestTable() {
        jdbcTemplate.execute("DROP TABLE IF EXISTS " + TEST_TABLE);
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Test
    @Order(1)
    @DisplayName("captureSnapshot: persists snapshot and pg_catalog queries succeed")
    void captureSnapshot_persistsAndQuerysCatalog() {
        SchemaSnapshot snapshot = snapshotService.captureSnapshot(TARGET_SCHEMA, "integration-test-snap");

        assertThat(snapshot.getId()).isNotNull();
        assertThat(snapshot.getSnapshotVersion()).isNotBlank().hasSize(36); // UUID length
        assertThat(snapshot.getCapturedAt()).isNotNull();
        assertThat(snapshot.getTargetSchema()).isEqualTo(TARGET_SCHEMA);
        assertThat(snapshot.getLabel()).isEqualTo("integration-test-snap");

        // Our test table should be in the snapshot — proves pg_catalog query worked
        assertThat(snapshot.getTableCount()).isGreaterThan(0);
        assertThat(snapshot.getColumnCount()).isGreaterThan(0);

        // JSONB must be populated (not null, not empty)
        assertThat(snapshot.getSnapshotData()).isNotNull();
        assertThat(snapshot.getSnapshotData().has("tables")).isTrue();
    }

    @Test
    @Order(2)
    @DisplayName("captureSnapshot: test table columns are captured correctly from information_schema")
    void captureSnapshot_capturesColumnsCorrectly() {
        SchemaSnapshot snapshot = snapshotService.captureSnapshot(TARGET_SCHEMA, null);
        SchemaTree tree = snapshotService.deserializeSnapshot(snapshot);

        // Find our test table in the tree
        Optional<TableInfo> testTable = tree.getTables().stream()
                .filter(t -> t.getName().equals(TEST_TABLE))
                .findFirst();

        assertThat(testTable).isPresent();

        TableInfo table = testTable.get();
        // Our table has 5 columns: id, username, email, score, created_at
        assertThat(table.getColumns()).hasSizeGreaterThanOrEqualTo(5);

        // Verify column names are present
        var colNames = table.getColumns().stream()
                .map(c -> c.getName()).toList();
        assertThat(colNames).contains("id", "username", "email", "score", "created_at");
    }

    @Test
    @Order(3)
    @DisplayName("captureSnapshot: indexes detected — PRIMARY KEY and UNIQUE indexes captured")
    void captureSnapshot_capturesIndexes() {
        SchemaSnapshot snapshot = snapshotService.captureSnapshot(TARGET_SCHEMA, null);
        SchemaTree tree = snapshotService.deserializeSnapshot(snapshot);

        TableInfo testTable = tree.getTables().stream()
                .filter(t -> t.getName().equals(TEST_TABLE))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Test table not found in snapshot"));

        // PRIMARY KEY on 'id' → Postgres creates an index for it
        // UNIQUE on 'username' → Postgres creates a unique index
        assertThat(testTable.getIndexes()).hasSizeGreaterThanOrEqualTo(2);

        var indexNames = testTable.getIndexes().stream()
                .map(i -> i.getName()).toList();

        // Postgres names: <tablename>_pkey for PK, <tablename>_<col>_key for UNIQUE
        assertThat(indexNames).anyMatch(name -> name.contains("pkey"));
        assertThat(indexNames).anyMatch(name -> name.contains("username"));
    }

    @Test
    @Order(4)
    @DisplayName("captureSnapshot: PRIMARY KEY constraint captured from pg_constraint")
    void captureSnapshot_capturesConstraints() {
        SchemaSnapshot snapshot = snapshotService.captureSnapshot(TARGET_SCHEMA, null);
        SchemaTree tree = snapshotService.deserializeSnapshot(snapshot);

        TableInfo testTable = tree.getTables().stream()
                .filter(t -> t.getName().equals(TEST_TABLE))
                .findFirst().orElseThrow();

        // Must have at least: PRIMARY KEY constraint
        assertThat(testTable.getConstraints()).isNotEmpty();

        var constraintTypes = testTable.getConstraints().stream()
                .map(c -> c.getConstraintType()).toList();
        assertThat(constraintTypes).contains("PRIMARY KEY");
    }

    @Test
    @Order(5)
    @DisplayName("findByVersion: retrieves stored snapshot by UUID")
    void findByVersion_returnsStoredSnapshot() {
        SchemaSnapshot saved = snapshotService.captureSnapshot(TARGET_SCHEMA, "find-by-version-test");

        Optional<SchemaSnapshot> found = snapshotService.findByVersion(saved.getSnapshotVersion());

        assertThat(found).isPresent();
        assertThat(found.get().getSnapshotVersion()).isEqualTo(saved.getSnapshotVersion());
        assertThat(found.get().getLabel()).isEqualTo("find-by-version-test");
    }

    @Test
    @Order(6)
    @DisplayName("findByVersion: unknown UUID → Optional.empty() (not an exception)")
    void findByVersion_unknownUuid_returnsEmpty() {
        Optional<SchemaSnapshot> result = snapshotService.findByVersion("00000000-0000-0000-0000-000000000000");
        assertThat(result).isEmpty();
    }

    @Test
    @Order(7)
    @DisplayName("listRecentSnapshots: returns snapshots newest-first")
    void listRecentSnapshots_newestFirst() throws InterruptedException {
        // Capture two snapshots with a small delay between them
        SchemaSnapshot snap1 = snapshotService.captureSnapshot(TARGET_SCHEMA, "first");
        Thread.sleep(50); // ensure different capturedAt timestamps
        SchemaSnapshot snap2 = snapshotService.captureSnapshot(TARGET_SCHEMA, "second");

        List<SchemaSnapshot> recent = snapshotService.listRecentSnapshots(TARGET_SCHEMA, 10);

        assertThat(recent).hasSizeGreaterThanOrEqualTo(2);

        // Newest first: snap2 should appear before snap1
        // Find positions
        int pos1 = -1, pos2 = -1;
        for (int i = 0; i < recent.size(); i++) {
            if (recent.get(i).getSnapshotVersion().equals(snap1.getSnapshotVersion())) pos1 = i;
            if (recent.get(i).getSnapshotVersion().equals(snap2.getSnapshotVersion())) pos2 = i;
        }
        assertThat(pos2).isLessThan(pos1); // snap2 appears earlier (lower index = newer)
    }

    @Test
    @Order(8)
    @DisplayName("DDL event trigger: CREATE TABLE fires trigger and inserts into migration_events")
    void ddlTrigger_createTableFiresTrigger() {
        // The @BeforeEach already CREATE'd the test table.
        // The DDL event trigger should have fired and inserted a row into migration_events.
        Long count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM migration_events WHERE object_identity ILIKE ?",
                Long.class,
                "%" + TEST_TABLE + "%");

        // At minimum, the CREATE TABLE from @BeforeEach should be in migration_events
        assertThat(count).isGreaterThanOrEqualTo(1);
    }

    @Test
    @Order(9)
    @DisplayName("DDL event trigger: captures the triggering user (current_user)")
    void ddlTrigger_capturesTriggeredBy() {
        String triggeredBy = jdbcTemplate.queryForObject(
                "SELECT triggered_by FROM migration_events WHERE object_identity ILIKE ? LIMIT 1",
                String.class,
                "%" + TEST_TABLE + "%");

        // In the Testcontainers Postgres, the user is "test" (from .withUsername("test"))
        assertThat(triggeredBy).isEqualTo("test");
    }

    @Test
    @Order(10)
    @DisplayName("deserialization: JSONB round-trip — serialize to DB, read back, deserialize to SchemaTree")
    void jsonbRoundTrip_serializeAndDeserialize() {
        SchemaSnapshot saved = snapshotService.captureSnapshot(TARGET_SCHEMA, "round-trip-test");

        // Reload from DB (simulates reading after a restart — fresh from JSONB)
        SchemaSnapshot reloaded = snapshotService.findByVersion(saved.getSnapshotVersion())
                .orElseThrow();

        // Deserialize the JSONB back to SchemaTree
        SchemaTree tree = snapshotService.deserializeSnapshot(reloaded);

        assertThat(tree).isNotNull();
        assertThat(tree.getSchemaName()).isEqualTo(TARGET_SCHEMA);
        assertThat(tree.getTables()).isNotEmpty();

        // The round-tripped tree should contain our test table
        assertThat(tree.getTables())
                .extracting(TableInfo::getName)
                .contains(TEST_TABLE);
    }
}
