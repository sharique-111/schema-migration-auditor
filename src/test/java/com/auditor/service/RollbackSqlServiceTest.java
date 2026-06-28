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
 * RollbackSqlServiceTest — verifies that rollback SQL is syntactically correct
 * and contains the right DDL keywords for each change type.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT ARE WE TESTING HERE?
 * ═══════════════════════════════════════════════════════
 * RollbackSqlService has NO dependencies — it's pure string generation (switch + formatted()).
 * We instantiate it directly (no Mockito needed).
 *
 * We are NOT executing the generated SQL against a real database.
 * We're verifying:
 *   1. The rollbackSql field is NOT null/blank after processing
 *   2. The SQL contains expected DDL keywords for the change type
 *   3. The SQL references the correct table name, column name, object name
 *
 * WHY NOT EXECUTE THE SQL?
 * Executing rollback SQL requires a real database schema in a known state.
 * That's an integration test — SchemaSnapshotIntegrationTest covers real Postgres.
 * Unit tests verify the GENERATION LOGIC, not the DB execution.
 * This separation keeps unit tests fast (milliseconds) and reliable (no DB setup).
 *
 * WHAT IS containsIgnoringCase()?
 * AssertJ string assertion: checks that the string contains the substring,
 * ignoring upper/lower case differences.
 * "ALTER TABLE users" containsIgnoringCase "alter table" → true
 * Robust against minor formatting changes (all-caps SQL keywords, etc.).
 *
 * WHAT IS satisfiesAnyOf()?
 * AssertJ assertion that passes if ANY of the provided conditions is true.
 * Used when rollback SQL could be phrased in multiple valid ways.
 * Example: "DROP INDEX x" or "DROP INDEX IF EXISTS x" — both are valid rollbacks.
 */
class RollbackSqlServiceTest {

    private RollbackSqlService service;
    private RiskAssessmentService riskService;

    @BeforeEach
    void setUp() {
        service = new RollbackSqlService();
        riskService = new RiskAssessmentService();
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    /**
     * Build a DiffResult with one pre-assessed change and run rollback SQL generation.
     * Risk is set directly (bypassing RiskAssessmentService) for test control.
     *
     * WHAT IS withRisk()?
     * SchemaChange.withRisk() returns a new SchemaChange with riskLevel and riskReason set.
     * Defined in Phase 2 — the immutable enrichment pattern. We use it here to create
     * pre-assessed changes without calling RiskAssessmentService.
     */
    private SchemaChange rollbackFor(SchemaChange rawChange) {
        // First assess (so riskLevel is set — rollback service doesn't require it, but good practice)
        DiffResult diff = DiffResult.builder()
                .versionBefore("v1").versionAfter("v2").computedAt(Instant.now())
                .changes(List.of(rawChange)).build();
        DiffResult assessed = riskService.assess(diff);
        DiffResult withSql  = service.generateRollbackSql(assessed);
        return withSql.getChanges().get(0);
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Table-level rollbacks")
    class TableRollbacks {

        @Test
        @DisplayName("TABLE_ADDED rollback → DROP TABLE <tableName>")
        void tableAdded_rollbackIsDropTable() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.TABLE_ADDED)
                    .tableName("payments")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .isNotBlank()
                    .containsIgnoringCase("DROP TABLE")
                    .containsIgnoringCase("payments");
        }

        @Test
        @DisplayName("TABLE_DROPPED rollback → CREATE TABLE stub with limitation comment")
        void tableDropped_rollbackIsCreateTableStub() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.TABLE_DROPPED)
                    .tableName("old_orders")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .isNotBlank()
                    .containsIgnoringCase("CREATE TABLE")
                    .containsIgnoringCase("old_orders");

            // Must warn about data loss — the comment is critical for safety
            assertThat(result.getRollbackSql())
                    .satisfiesAnyOf(
                            sql -> assertThat(sql).containsIgnoringCase("data"),
                            sql -> assertThat(sql).containsIgnoringCase("backup"),
                            sql -> assertThat(sql).containsIgnoringCase("critical")
                    );
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Column addition rollbacks — all three types drop the column")
    class ColumnAdditionRollbacks {

        @Test
        @DisplayName("COLUMN_ADDED_NULLABLE rollback → ALTER TABLE DROP COLUMN")
        void nullableColumnAdded_rollbackIsDropColumn() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_ADDED_NULLABLE)
                    .tableName("users")
                    .columnName("nickname")
                    .newValue("text")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("ALTER TABLE")
                    .containsIgnoringCase("users")
                    .containsIgnoringCase("DROP COLUMN")
                    .containsIgnoringCase("nickname");
        }

        @Test
        @DisplayName("COLUMN_ADDED_NOT_NULL_WITH_DEFAULT rollback → ALTER TABLE DROP COLUMN")
        void notNullWithDefaultAdded_rollbackIsDropColumn() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_ADDED_NOT_NULL_WITH_DEFAULT)
                    .tableName("orders")
                    .columnName("is_active")
                    .newValue("boolean")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("DROP COLUMN")
                    .containsIgnoringCase("is_active");
        }

        @Test
        @DisplayName("COLUMN_ADDED_NOT_NULL_NO_DEFAULT rollback → ALTER TABLE DROP COLUMN")
        void notNullNoDefaultAdded_rollbackIsDropColumn() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_ADDED_NOT_NULL_NO_DEFAULT)
                    .tableName("products")
                    .columnName("required_code")
                    .newValue("varchar")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("DROP COLUMN")
                    .containsIgnoringCase("required_code");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Column modification rollbacks")
    class ColumnModificationRollbacks {

        @Test
        @DisplayName("COLUMN_DROPPED rollback → ADD COLUMN with old type, warns about data loss")
        void columnDropped_rollbackAddsColumnBack() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_DROPPED)
                    .tableName("users")
                    .columnName("legacy_field")
                    .oldValue("character varying")    // old type — from diff engine
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("ADD COLUMN")
                    .containsIgnoringCase("legacy_field")
                    .containsIgnoringCase("character varying");

            // Must warn about irreversible data loss
            assertThat(result.getRollbackSql()).containsIgnoringCase("data");
        }

        @Test
        @DisplayName("COLUMN_TYPE_CHANGED rollback → ALTER COLUMN TYPE back to old type")
        void typeChanged_rollbackRevertsType() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_TYPE_CHANGED)
                    .tableName("orders")
                    .columnName("amount")
                    .oldValue("integer")
                    .newValue("bigint")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("ALTER COLUMN")
                    .containsIgnoringCase("amount")
                    .containsIgnoringCase("integer");   // reverts to old type
        }

        @Test
        @DisplayName("COLUMN_NULLABLE_CHANGED YES→NO rollback → DROP NOT NULL")
        void nullableToNotNull_rollbackDropsNotNull() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_NULLABLE_CHANGED)
                    .tableName("users")
                    .columnName("phone")
                    .oldValue("YES")   // was nullable
                    .newValue("NO")    // made NOT NULL → rollback: drop NOT NULL
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("DROP NOT NULL");
        }

        @Test
        @DisplayName("COLUMN_NULLABLE_CHANGED NO→YES rollback → SET NOT NULL")
        void notNullToNullable_rollbackSetsNotNull() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_NULLABLE_CHANGED)
                    .tableName("users")
                    .columnName("email")
                    .oldValue("NO")    // was NOT NULL
                    .newValue("YES")   // made nullable → rollback: add NOT NULL back
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("SET NOT NULL");
        }

        @Test
        @DisplayName("COLUMN_DEFAULT_CHANGED with old default → SET DEFAULT old value")
        void defaultChanged_rollbackSetsOldDefault() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_DEFAULT_CHANGED)
                    .tableName("orders")
                    .columnName("status")
                    .oldValue("'pending'")
                    .newValue("'draft'")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("SET DEFAULT")
                    .containsIgnoringCase("pending");
        }

        @Test
        @DisplayName("COLUMN_DEFAULT_CHANGED with no prior default → DROP DEFAULT")
        void defaultAdded_rollbackDropsDefault() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.COLUMN_DEFAULT_CHANGED)
                    .tableName("users")
                    .columnName("score")
                    .oldValue(null)         // had no default before
                    .newValue("0")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("DROP DEFAULT");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Index rollbacks")
    class IndexRollbacks {

        @Test
        @DisplayName("INDEX_ADDED rollback → DROP INDEX <name>")
        void indexAdded_rollbackIsDropIndex() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.INDEX_ADDED)
                    .tableName("orders")
                    .objectName("idx_orders_user_id")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("DROP INDEX")
                    .containsIgnoringCase("idx_orders_user_id");
        }

        @Test
        @DisplayName("INDEX_DROPPED rollback → recreate with CONCURRENTLY from original indexDef")
        void indexDropped_rollbackRecreatesIndex() {
            String originalDef = "CREATE INDEX idx_orders_created_at ON public.orders USING btree (created_at)";

            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.INDEX_DROPPED)
                    .tableName("orders")
                    .objectName("idx_orders_created_at")
                    .oldValue(originalDef)   // stored by SchemaDiffService from pg_indexes.indexdef
                    .build();

            SchemaChange result = rollbackFor(change);

            // Must use the original definition AND add CONCURRENTLY for non-blocking recreation
            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("CREATE INDEX")
                    .containsIgnoringCase("CONCURRENTLY")
                    .containsIgnoringCase("idx_orders_created_at");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Constraint rollbacks")
    class ConstraintRollbacks {

        @Test
        @DisplayName("CONSTRAINT_ADDED rollback → DROP CONSTRAINT <name>")
        void constraintAdded_rollbackIsDropConstraint() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.CONSTRAINT_ADDED)
                    .tableName("orders")
                    .objectName("chk_positive_amount")
                    .newValue("CHECK ((amount > 0))")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("DROP CONSTRAINT")
                    .containsIgnoringCase("chk_positive_amount");
        }

        @Test
        @DisplayName("CONSTRAINT_DROPPED rollback → ADD CONSTRAINT with original definition")
        void constraintDropped_rollbackAddsConstraintBack() {
            SchemaChange change = SchemaChange.builder()
                    .changeType(ChangeType.CONSTRAINT_DROPPED)
                    .tableName("orders")
                    .objectName("fk_orders_user")
                    .oldValue("FOREIGN KEY (user_id) REFERENCES users(id)")
                    .build();

            SchemaChange result = rollbackFor(change);

            assertThat(result.getRollbackSql())
                    .containsIgnoringCase("ADD CONSTRAINT")
                    .containsIgnoringCase("fk_orders_user");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Bulk processing — all changes in a DiffResult get rollback SQL")
    class BulkProcessing {

        @Test
        @DisplayName("all changes in a DiffResult receive rollback SQL — none are skipped")
        void allChangesGetRollbackSql() {
            List<SchemaChange> changes = List.of(
                    SchemaChange.builder().changeType(ChangeType.TABLE_ADDED).tableName("t1").build(),
                    SchemaChange.builder().changeType(ChangeType.COLUMN_DROPPED)
                            .tableName("t2").columnName("c1").oldValue("text").build(),
                    SchemaChange.builder().changeType(ChangeType.INDEX_ADDED)
                            .tableName("t2").objectName("idx1").build()
            );

            DiffResult diff = DiffResult.builder()
                    .versionBefore("v1").versionAfter("v2").computedAt(Instant.now())
                    .changes(changes).build();

            DiffResult assessed = riskService.assess(diff);
            DiffResult withSql  = service.generateRollbackSql(assessed);

            // Every single change must have a non-blank rollbackSql
            assertThat(withSql.getChanges())
                    .allSatisfy(c -> assertThat(c.getRollbackSql())
                            .as("rollbackSql for %s", c.getChangeType())
                            .isNotBlank());
        }
    }
}
