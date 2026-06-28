package com.auditor.service;

import com.auditor.model.ChangeType;
import com.auditor.model.DiffResult;
import com.auditor.model.RiskLevel;
import com.auditor.model.SchemaChange;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * RiskAssessmentServiceTest — pure unit tests for risk classification logic.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS A UNIT TEST?
 * ═══════════════════════════════════════════════════════
 * A unit test verifies ONE unit of code (a class or method) in COMPLETE ISOLATION.
 * "Isolation" means:
 *   - No database connections
 *   - No network calls
 *   - No Spring context (no @SpringBootTest)
 *   - No real filesystem access
 *   - Dependencies are replaced with test doubles (mocks, stubs, fakes)
 *
 * RiskAssessmentService has NO dependencies — it's pure logic (switch on ChangeType).
 * This means we can instantiate it directly: new RiskAssessmentService().
 * No mocking framework needed. No @ExtendWith(MockitoExtension.class).
 * Test runs in milliseconds (no startup overhead).
 *
 * WHY NO SPRING CONTEXT IN UNIT TESTS?
 * @SpringBootTest starts the ENTIRE Spring application context: loads beans, connects
 * to the DB, runs Flyway migrations, starts Tomcat. Takes 10-30 seconds.
 * A unit test should take milliseconds. Spring context is for integration tests only.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS AssertJ?
 * ═══════════════════════════════════════════════════════
 * AssertJ is a fluent assertion library. It comes with Spring Boot's test dependencies.
 * Classic JUnit style:
 *   assertEquals(RiskLevel.DANGEROUS, change.getRiskLevel());
 * AssertJ style:
 *   assertThat(change.getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
 *
 * WHY AssertJ over JUnit assertions?
 *   - Reads like English: assertThat(x).isEqualTo(y).isNotNull().contains(z)
 *   - Better failure messages: "Expected SAFE but was DANGEROUS" vs "expected <SAFE> but was <DANGEROUS>"
 *   - Chainable: multiple assertions on the same object without repeating assertThat(x)
 *   - Rich API for collections: assertThat(list).hasSize(3).extracting(...).containsExactly(...)
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @Nested?
 * ═══════════════════════════════════════════════════════
 * JUnit 5 @Nested allows test classes inside test classes.
 * Used to GROUP related tests under a shared heading.
 * In IntelliJ's test output:
 *   RiskAssessmentServiceTest
 *     ├── TableLevelChanges
 *     │     ├── tableAdded_isSafe
 *     │     └── tableDropped_isDangerous
 *     ├── ColumnAdditions
 *     │     ├── nullableColumn_isSafe
 *     │     └── notNullNoDefault_isDangerous
 *     └── ...
 * Much clearer than a flat list of 20 test methods.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @DisplayName?
 * ═══════════════════════════════════════════════════════
 * Sets a human-readable name for the test in IntelliJ and Maven Surefire reports.
 * Without: test method name is shown (e.g., "tableAdded_isSafe")
 * With: custom sentence (e.g., "TABLE_ADDED → SAFE: additive, no data affected")
 * Makes the test output readable as a specification document.
 * This is "living documentation" — the tests describe the system's behavior in plain English.
 *
 * ═══════════════════════════════════════════════════════
 * NAMING CONVENTION: given_when_then OR methodName_condition_expectedResult
 * ═══════════════════════════════════════════════════════
 * We use: action_expectedOutcome
 *   tableDropped_isDangerous → when table is dropped, risk should be DANGEROUS
 *   nullableColumn_isSafe    → when nullable column added, risk should be SAFE
 * The @DisplayName provides the full readable description.
 */
class RiskAssessmentServiceTest {

    // No @Mock, no @Autowired — direct instantiation. RiskAssessmentService has no dependencies.
    private RiskAssessmentService service;

    @BeforeEach
    void setUp() {
        service = new RiskAssessmentService();
    }

    // ─── Helper: build a minimal DiffResult with one change ──────────────────
    // WHY A HELPER METHOD AND NOT REPEATING THE BUILDER EVERYWHERE?
    // DRY principle. buildDiffWith() creates the boilerplate; each test just
    // provides the SchemaChange it cares about. Makes tests 3 lines each instead of 10.
    private DiffResult buildDiffWith(SchemaChange change) {
        DiffResult diff = DiffResult.builder()
                .versionBefore("v1")
                .versionAfter("v2")
                .computedAt(Instant.now())
                .changes(List.of(change))
                .build();
        diff.computeSummary();
        return diff;
    }

    // ─── Helper: extract the first (and only) change after assessment ─────────
    private SchemaChange assessFirst(SchemaChange change) {
        return service.assess(buildDiffWith(change)).getChanges().get(0);
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Table-level changes")
    class TableLevelChanges {

        @Test
        @DisplayName("TABLE_ADDED → SAFE: additive change, no existing data affected")
        void tableAdded_isSafe() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.TABLE_ADDED)
                    .tableName("new_feature_table")
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.SAFE);
            assertThat(assessed.getRiskReason()).isNotBlank();
        }

        @Test
        @DisplayName("TABLE_DROPPED → DANGEROUS: all data permanently destroyed")
        void tableDropped_isDangerous() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.TABLE_DROPPED)
                    .tableName("orders")
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
            // The reason must mention data loss — this is what developers need to act on
            assertThat(assessed.getRiskReason()).containsIgnoringCase("data");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Column additions — three distinct risk profiles")
    class ColumnAdditions {

        @Test
        @DisplayName("COLUMN_ADDED_NULLABLE → SAFE: existing rows get NULL, no rewrite")
        void nullableColumn_isSafe() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_ADDED_NULLABLE)
                    .tableName("users")
                    .columnName("nickname")
                    .newValue("text")
                    .build();

            assertThat(assessFirst(raw).getRiskLevel()).isEqualTo(RiskLevel.SAFE);
        }

        @Test
        @DisplayName("COLUMN_ADDED_NOT_NULL_WITH_DEFAULT → WARNING: safe on PG11+, was O(n) on PG10")
        void notNullWithDefault_isWarning() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_ADDED_NOT_NULL_WITH_DEFAULT)
                    .tableName("users")
                    .columnName("is_active")
                    .newValue("boolean")
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.WARNING);
            // Must mention Postgres version context — this is nuanced behavior
            assertThat(assessed.getRiskReason()).containsIgnoringCase("postgres");
        }

        @Test
        @DisplayName("COLUMN_ADDED_NOT_NULL_NO_DEFAULT → DANGEROUS: will fail on non-empty table")
        void notNullNoDefault_isDangerous() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_ADDED_NOT_NULL_NO_DEFAULT)
                    .tableName("users")
                    .columnName("required_field")
                    .newValue("varchar")
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
            // Must mention the actual error and the safe migration pattern
            assertThat(assessed.getRiskReason()).containsIgnoringCase("fail");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Column drops and modifications")
    class ColumnModifications {

        @Test
        @DisplayName("COLUMN_DROPPED → DANGEROUS: data is permanently lost")
        void columnDropped_isDangerous() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_DROPPED)
                    .tableName("orders")
                    .columnName("legacy_reference")
                    .oldValue("varchar")
                    .build();

            assertThat(assessFirst(raw).getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
        }

        @Test
        @DisplayName("COLUMN_NULLABLE_CHANGED: YES→NO (tightening) → DANGEROUS")
        void nullableToNotNull_isDangerous() {
            // YES (was nullable) → NO (now NOT NULL) = tightening
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_NULLABLE_CHANGED)
                    .tableName("users")
                    .columnName("email")
                    .oldValue("YES")   // was nullable
                    .newValue("NO")    // now NOT NULL
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
            assertThat(assessed.getRiskReason()).containsIgnoringCase("null");
        }

        @Test
        @DisplayName("COLUMN_NULLABLE_CHANGED: NO→YES (loosening) → SAFE")
        void notNullToNullable_isSafe() {
            // NO (was NOT NULL) → YES (now nullable) = loosening constraint
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_NULLABLE_CHANGED)
                    .tableName("users")
                    .columnName("phone")
                    .oldValue("NO")    // was NOT NULL
                    .newValue("YES")   // now nullable
                    .build();

            assertThat(assessFirst(raw).getRiskLevel()).isEqualTo(RiskLevel.SAFE);
        }

        @Test
        @DisplayName("COLUMN_DEFAULT_CHANGED → WARNING: future INSERTs affected, not existing rows")
        void defaultChanged_isWarning() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_DEFAULT_CHANGED)
                    .tableName("orders")
                    .columnName("status")
                    .oldValue("'pending'")
                    .newValue("'draft'")
                    .build();

            assertThat(assessFirst(raw).getRiskLevel()).isEqualTo(RiskLevel.WARNING);
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Type changes — widening vs narrowing vs cross-family")
    class TypeChanges {

        @Test
        @DisplayName("integer→bigint widening → WARNING (safe but worth noting)")
        void intToBigint_isWarning() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_TYPE_CHANGED)
                    .tableName("orders")
                    .columnName("item_count")
                    .oldValue("integer")
                    .newValue("bigint")
                    .build();

            assertThat(assessFirst(raw).getRiskLevel()).isEqualTo(RiskLevel.WARNING);
        }

        @Test
        @DisplayName("varchar→varchar ambiguous change → WARNING (could be widening or narrowing)")
        void varcharToVarchar_isWarning() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_TYPE_CHANGED)
                    .tableName("users")
                    .columnName("name")
                    .oldValue("character varying")
                    .newValue("character varying")
                    .build();

            assertThat(assessFirst(raw).getRiskLevel()).isEqualTo(RiskLevel.WARNING);
        }

        @Test
        @DisplayName("text→integer cross-family change → DANGEROUS: cast will fail on non-numeric values")
        void textToInteger_isDangerous() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_TYPE_CHANGED)
                    .tableName("products")
                    .columnName("code")
                    .oldValue("text")
                    .newValue("integer")
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
            assertThat(assessed.getRiskReason()).containsIgnoringCase("cast");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Index changes")
    class IndexChanges {

        @Test
        @DisplayName("INDEX_ADDED (non-unique) → WARNING: SHARE LOCK blocks writes during build")
        void indexAdded_isWarning() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.INDEX_ADDED)
                    .tableName("orders")
                    .objectName("idx_orders_created_at")
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.WARNING);
            // Must mention CONCURRENTLY as the safe alternative
            assertThat(assessed.getRiskReason()).containsIgnoringCase("concurrently");
        }

        @Test
        @DisplayName("INDEX_ADDED_UNIQUE → DANGEROUS: fails if duplicates exist in data")
        void uniqueIndexAdded_isDangerous() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.INDEX_ADDED_UNIQUE)
                    .tableName("users")
                    .objectName("idx_users_email_unique")
                    .build();

            assertThat(assessFirst(raw).getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
        }

        @Test
        @DisplayName("INDEX_DROPPED → DANGEROUS: silent performance regression in production")
        void indexDropped_isDangerous() {
            SchemaChange raw = SchemaChange.builder()
                    .changeType(ChangeType.INDEX_DROPPED)
                    .tableName("orders")
                    .objectName("idx_orders_user_id")
                    .oldValue("CREATE INDEX idx_orders_user_id ON orders (user_id)")
                    .build();

            SchemaChange assessed = assessFirst(raw);

            assertThat(assessed.getRiskLevel()).isEqualTo(RiskLevel.DANGEROUS);
            assertThat(assessed.getRiskReason()).containsIgnoringCase("sequential scan");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("DiffResult summary computation")
    class SummaryComputation {

        @Test
        @DisplayName("overallRisk is DANGEROUS if any change is DANGEROUS, even with many SAFE changes")
        void overallRisk_isDangerousIfAnyChangeDangerous() {
            // Mix: 2 SAFE + 1 DANGEROUS
            List<SchemaChange> changes = List.of(
                    SchemaChange.builder().changeType(ChangeType.TABLE_ADDED).tableName("t1").build(),
                    SchemaChange.builder().changeType(ChangeType.COLUMN_ADDED_NULLABLE).tableName("t1").columnName("c").build(),
                    SchemaChange.builder().changeType(ChangeType.TABLE_DROPPED).tableName("old_table").build()
            );
            DiffResult diff = DiffResult.builder()
                    .versionBefore("v1").versionAfter("v2").computedAt(Instant.now())
                    .changes(changes).build();

            DiffResult assessed = service.assess(diff);

            // The SAFE changes don't save you — one DANGEROUS change means overall is DANGEROUS
            assertThat(assessed.getOverallRisk()).isEqualTo(RiskLevel.DANGEROUS);
            assertThat(assessed.getSafeCount()).isEqualTo(2);
            assertThat(assessed.getWarningCount()).isEqualTo(0);
            assertThat(assessed.getDangerousCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("overallRisk is SAFE if all changes are SAFE")
        void overallRisk_isSafeIfAllSafe() {
            List<SchemaChange> changes = List.of(
                    SchemaChange.builder().changeType(ChangeType.TABLE_ADDED).tableName("t1").build(),
                    SchemaChange.builder().changeType(ChangeType.COLUMN_ADDED_NULLABLE)
                            .tableName("t1").columnName("c").build()
            );
            DiffResult diff = DiffResult.builder()
                    .versionBefore("v1").versionAfter("v2").computedAt(Instant.now())
                    .changes(changes).build();

            DiffResult assessed = service.assess(diff);

            assertThat(assessed.getOverallRisk()).isEqualTo(RiskLevel.SAFE);
            assertThat(assessed.getDangerousCount()).isZero();
            assertThat(assessed.getWarningCount()).isZero();
        }

        @Test
        @DisplayName("empty diff → overallRisk is SAFE, all counts are zero")
        void emptyDiff_isSafe() {
            DiffResult diff = DiffResult.builder()
                    .versionBefore("v1").versionAfter("v2").computedAt(Instant.now())
                    .changes(List.of()).build();

            DiffResult assessed = service.assess(diff);

            assertThat(assessed.getOverallRisk()).isEqualTo(RiskLevel.SAFE);
            assertThat(assessed.getSafeCount()).isZero();
            assertThat(assessed.getDangerousCount()).isZero();
        }
    }
}