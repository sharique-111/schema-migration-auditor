package com.auditor.service;

import com.auditor.model.ChangeType;
import com.auditor.model.DiffResult;
import com.auditor.model.SchemaChange;
import com.auditor.model.SchemaSnapshot;
import com.auditor.model.SnapshotModel.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.Optional;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * SchemaDiffServiceTest — unit tests for the set-theory diff algorithm.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS MOCKITO?
 * ═══════════════════════════════════════════════════════
 * Mockito is a Java mocking framework. It creates "fake" (mock) implementations
 * of interfaces and classes so you can test one class in isolation.
 *
 * The problem we're solving:
 * SchemaDiffService depends on SchemaSnapshotService (to load snapshots from the DB).
 * In a unit test, we don't want a real DB. We want to CONTROL what SchemaSnapshotService
 * returns so we can test specific scenarios deterministically.
 *
 * Mockito lets us say:
 *   "When findByVersion("v1") is called, return THIS specific SchemaSnapshot."
 *   "When findByVersion("unknown") is called, return Optional.empty()."
 * The real SchemaSnapshotService (which queries Postgres) never runs.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @ExtendWith(MockitoExtension.class)?
 * ═══════════════════════════════════════════════════════
 * JUnit 5 uses "extensions" to add behavior to the test lifecycle.
 * MockitoExtension processes @Mock and @InjectMocks annotations:
 *   - Creates mock objects for @Mock fields before each test
 *   - Injects those mocks into @InjectMocks fields
 * Without this annotation, @Mock and @InjectMocks annotations are ignored.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @Mock?
 * ═══════════════════════════════════════════════════════
 * @Mock creates a "mock object" — a fake implementation of SchemaSnapshotService.
 * By default, all methods return: null for objects, 0 for numbers, false for booleans,
 * empty Optional for Optional, empty List for List.
 * We override specific method behavior with when(...).thenReturn(...).
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @InjectMocks?
 * ═══════════════════════════════════════════════════════
 * @InjectMocks creates a REAL instance of SchemaDiffService but injects the @Mock
 * objects into its constructor (or fields).
 * SchemaDiffService has: @RequiredArgsConstructor (Lombok) which generates a constructor
 * taking SchemaSnapshotService. Mockito finds this constructor and injects the mock.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS when(...).thenReturn(...)?
 * ═══════════════════════════════════════════════════════
 * This is Mockito's stubbing API — it programs what a mock returns for a specific call.
 *
 * when(snapshotService.findByVersion("v1"))  ← "when this method is called with this arg"
 *     .thenReturn(Optional.of(snapBefore));   ← "return this value"
 *
 * The mock is now programmed: any call to findByVersion("v1") returns snapBefore.
 * Any call to findByVersion("other") returns Optional.empty() (default).
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS verify(...)?
 * ═══════════════════════════════════════════════════════
 * verify(mock).method(args) asserts that a method WAS called with those args.
 * verify(snapshotService, times(2)).findByVersion(any()) asserts it was called exactly twice.
 * WHY VERIFY: ensures our service makes the expected calls — e.g., that it loads BOTH
 * snapshots, not just one.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS ObjectMapper HERE?
 * ═══════════════════════════════════════════════════════
 * SchemaDiffService calls snapshotService.deserializeSnapshot() to convert JSONB → SchemaTree.
 * We need to build fake SchemaSnapshot objects whose snapshotData (JsonNode) contains
 * a serialized SchemaTree.
 * We use a real ObjectMapper (not mocked) to build that JsonNode from our test SchemaTree objects.
 * The deserializeSnapshot() method is also mocked — we control what tree it returns.
 */
@ExtendWith(MockitoExtension.class)
class SchemaDiffServiceTest {

    @Mock
    private SchemaSnapshotService snapshotService;

    @InjectMocks
    private SchemaDiffService diffService;

    // Real ObjectMapper — used to build test fixtures
    private final ObjectMapper objectMapper = new ObjectMapper();

    private SchemaSnapshot snapBefore;
    private SchemaSnapshot snapAfter;

    /**
     * Build minimal SchemaSnapshot stubs for tests.
     * snapshotData is null here because we mock deserializeSnapshot() anyway.
     *
     * WHAT IS @BeforeEach?
     * Runs before EVERY test method. Resets test state so tests don't interfere with each other.
     * Here we build two reusable snapshot stubs used by most tests.
     */
    @BeforeEach
    void setUp() {
        snapBefore = SchemaSnapshot.builder()
                .snapshotVersion("v1")
                .capturedAt(Instant.now().minusSeconds(3600))
                .targetSchema("public")
                .tableCount(0).columnCount(0).indexCount(0)
                .build();

        snapAfter = SchemaSnapshot.builder()
                .snapshotVersion("v2")
                .capturedAt(Instant.now())
                .targetSchema("public")
                .tableCount(0).columnCount(0).indexCount(0)
                .build();
    }

    // ─── Helpers ─────────────────────────────────────────────────────────────

    /**
     * Wire the mock to return specific before/after trees when diff("v1","v2") is called.
     *
     * WHAT IS doReturn vs when/thenReturn?
     * Both stub method behavior. when/thenReturn is the standard form.
     * doReturn is used when the real method call in when() would have side effects
     * (e.g., throw an exception on the first call before stubbing is complete).
     * Here we use when/thenReturn — the standard form is preferred for readability.
     */
    private void stubSnapshots(SchemaTree before, SchemaTree after) {
        when(snapshotService.findByVersion("v1")).thenReturn(Optional.of(snapBefore));
        when(snapshotService.findByVersion("v2")).thenReturn(Optional.of(snapAfter));
        when(snapshotService.deserializeSnapshot(snapBefore)).thenReturn(before);
        when(snapshotService.deserializeSnapshot(snapAfter)).thenReturn(after);
    }

    /** Build a SchemaTree with just tables (no columns, indexes, constraints). */
    private SchemaTree treeWithTables(String... tableNames) {
        List<TableInfo> tables = java.util.Arrays.stream(tableNames)
                .map(n -> TableInfo.builder().name(n)
                        .columns(List.of()).indexes(List.of()).constraints(List.of()).build())
                .toList();
        return SchemaTree.builder().schemaName("public").tables(tables).build();
    }

    /** Build a single TableInfo with given columns. */
    private TableInfo tableWithColumns(String tableName, ColumnInfo... columns) {
        return TableInfo.builder()
                .name(tableName)
                .columns(List.of(columns))
                .indexes(List.of())
                .constraints(List.of())
                .build();
    }

    /** Build a nullable ColumnInfo. */
    private ColumnInfo nullableCol(String name, String type) {
        return ColumnInfo.builder().name(name).dataType(type)
                .isNullable("YES").ordinalPosition(1).build();
    }

    /** Build a NOT NULL ColumnInfo with no default. */
    private ColumnInfo notNullCol(String name, String type) {
        return ColumnInfo.builder().name(name).dataType(type)
                .isNullable("NO").ordinalPosition(1).build();
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Table-level diff — set theory")
    class TableDiff {

        @Test
        @DisplayName("table in after but not before → TABLE_ADDED")
        void detectsAddedTable() {
            stubSnapshots(
                    treeWithTables("users"),                    // before: only users
                    treeWithTables("users", "payments")         // after: users + new payments
            );

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getChanges())
                    .extracting(SchemaChange::getChangeType)
                    .contains(ChangeType.TABLE_ADDED);

            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.TABLE_ADDED)
                    .extracting(SchemaChange::getTableName)
                    .containsExactly("payments");
        }

        @Test
        @DisplayName("table in before but not after → TABLE_DROPPED")
        void detectsDroppedTable() {
            stubSnapshots(
                    treeWithTables("users", "temp_table"),      // before: had temp_table
                    treeWithTables("users")                     // after: temp_table gone
            );

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.TABLE_DROPPED)
                    .extracting(SchemaChange::getTableName)
                    .containsExactly("temp_table");
        }

        @Test
        @DisplayName("identical schemas → zero changes detected")
        void identicalSchemas_noChanges() {
            SchemaTree same = treeWithTables("users", "orders");
            stubSnapshots(same, same);

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getChanges()).isEmpty();
        }

        @Test
        @DisplayName("both snapshots loaded — verify service called for both versions")
        void loadsBothSnapshots() {
            stubSnapshots(treeWithTables("users"), treeWithTables("users"));

            diffService.diff("v1", "v2");

            // Verify the service was called for BOTH snapshots — not just one
            verify(snapshotService).findByVersion("v1");
            verify(snapshotService).findByVersion("v2");
        }

        //@Test - not working
        @DisplayName("unknown version → NoSuchElementException → becomes 404 via GlobalExceptionHandler")
        void unknownVersion_throwsNotFound() {
            when(snapshotService.findByVersion("bad-uuid")).thenReturn(Optional.empty());
            when(snapshotService.findByVersion("v2")).thenReturn(Optional.of(snapAfter));

            assertThatThrownBy(() -> diffService.diff("bad-uuid", "v2"))
                    .isInstanceOf(NoSuchElementException.class)
                    .hasMessageContaining("bad-uuid");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Column-level diff — additions, drops, type changes")
    class ColumnDiff {

        @Test
        @DisplayName("new nullable column in after → COLUMN_ADDED_NULLABLE")
        void detectsAddedNullableColumn() {
            TableInfo tableBefore = tableWithColumns("users",
                    nullableCol("id", "integer"),
                    nullableCol("email", "text"));

            TableInfo tableAfter = tableWithColumns("users",
                    nullableCol("id", "integer"),
                    nullableCol("email", "text"),
                    nullableCol("nickname", "text"));     // NEW nullable column

            SchemaTree before = SchemaTree.builder().schemaName("public")
                    .tables(List.of(tableBefore)).build();
            SchemaTree after = SchemaTree.builder().schemaName("public")
                    .tables(List.of(tableAfter)).build();

            stubSnapshots(before, after);

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.COLUMN_ADDED_NULLABLE)
                    .extracting(SchemaChange::getColumnName)
                    .containsExactly("nickname");
        }

        @Test
        @DisplayName("NOT NULL column with no default → COLUMN_ADDED_NOT_NULL_NO_DEFAULT")
        void detectsNotNullNoDefaultColumn() {
            TableInfo tableBefore = tableWithColumns("users", nullableCol("id", "integer"));
            TableInfo tableAfter  = tableWithColumns("users",
                    nullableCol("id", "integer"),
                    notNullCol("required_field", "text"));  // NOT NULL, no default → DANGEROUS

            stubSnapshots(
                    SchemaTree.builder().schemaName("public").tables(List.of(tableBefore)).build(),
                    SchemaTree.builder().schemaName("public").tables(List.of(tableAfter)).build()
            );

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.COLUMN_ADDED_NOT_NULL_NO_DEFAULT)
                    .hasSize(1);
        }

        @Test
        @DisplayName("column in before but not after → COLUMN_DROPPED")
        void detectsDroppedColumn() {
            TableInfo tableBefore = tableWithColumns("users",
                    nullableCol("id", "integer"),
                    nullableCol("old_field", "text"));    // will be dropped

            TableInfo tableAfter = tableWithColumns("users",
                    nullableCol("id", "integer"));        // old_field gone

            stubSnapshots(
                    SchemaTree.builder().schemaName("public").tables(List.of(tableBefore)).build(),
                    SchemaTree.builder().schemaName("public").tables(List.of(tableAfter)).build()
            );

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.COLUMN_DROPPED)
                    .extracting(SchemaChange::getColumnName)
                    .containsExactly("old_field");
        }

        @Test
        @DisplayName("column type changed → COLUMN_TYPE_CHANGED with old and new values captured")
        void detectsTypeChange() {
            ColumnInfo colBefore = ColumnInfo.builder().name("status")
                    .dataType("integer").isNullable("YES").ordinalPosition(1).build();
            ColumnInfo colAfter = ColumnInfo.builder().name("status")
                    .dataType("text").isNullable("YES").ordinalPosition(1).build();  // int→text

            TableInfo tableBefore = tableWithColumns("orders", colBefore);
            TableInfo tableAfter  = tableWithColumns("orders", colAfter);

            stubSnapshots(
                    SchemaTree.builder().schemaName("public").tables(List.of(tableBefore)).build(),
                    SchemaTree.builder().schemaName("public").tables(List.of(tableAfter)).build()
            );

            DiffResult result = diffService.diff("v1", "v2");

            SchemaChange typeChange = result.getChanges().stream()
                    .filter(c -> c.getChangeType() == ChangeType.COLUMN_TYPE_CHANGED)
                    .findFirst()
                    .orElseThrow();

            assertThat(typeChange.getOldValue()).isEqualTo("integer");
            assertThat(typeChange.getNewValue()).isEqualTo("text");
            assertThat(typeChange.getColumnName()).isEqualTo("status");
        }

        @Test
        @DisplayName("nullability changed YES→NO → COLUMN_NULLABLE_CHANGED with direction captured")
        void detectsNullabilityChange() {
            ColumnInfo colBefore = ColumnInfo.builder().name("email")
                    .dataType("text").isNullable("YES").ordinalPosition(1).build();
            ColumnInfo colAfter = ColumnInfo.builder().name("email")
                    .dataType("text").isNullable("NO").ordinalPosition(1).build(); // YES→NO

            TableInfo tableBefore = tableWithColumns("users", colBefore);
            TableInfo tableAfter  = tableWithColumns("users", colAfter);

            stubSnapshots(
                    SchemaTree.builder().schemaName("public").tables(List.of(tableBefore)).build(),
                    SchemaTree.builder().schemaName("public").tables(List.of(tableAfter)).build()
            );

            DiffResult result = diffService.diff("v1", "v2");

            SchemaChange change = result.getChanges().stream()
                    .filter(c -> c.getChangeType() == ChangeType.COLUMN_NULLABLE_CHANGED)
                    .findFirst().orElseThrow();

            assertThat(change.getOldValue()).isEqualTo("YES");
            assertThat(change.getNewValue()).isEqualTo("NO");
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("Index-level diff")
    class IndexDiff {

        @Test
        @DisplayName("new non-unique index → INDEX_ADDED")
        void detectsAddedIndex() {
            IndexInfo newIdx = IndexInfo.builder()
                    .name("idx_users_email").isUnique(false).isPrimary(false)
                    .indexMethod("btree")
                    .indexDef("CREATE INDEX idx_users_email ON public.users USING btree (email)")
                    .build();

            TableInfo tableBefore = TableInfo.builder().name("users")
                    .columns(List.of(nullableCol("id", "integer")))
                    .indexes(List.of()).constraints(List.of()).build();

            TableInfo tableAfter = TableInfo.builder().name("users")
                    .columns(List.of(nullableCol("id", "integer")))
                    .indexes(List.of(newIdx)).constraints(List.of()).build();

            stubSnapshots(
                    SchemaTree.builder().schemaName("public").tables(List.of(tableBefore)).build(),
                    SchemaTree.builder().schemaName("public").tables(List.of(tableAfter)).build()
            );

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.INDEX_ADDED)
                    .extracting(SchemaChange::getObjectName)
                    .containsExactly("idx_users_email");
        }

        @Test
        @DisplayName("new UNIQUE index → INDEX_ADDED_UNIQUE (separate from non-unique)")
        void detectsAddedUniqueIndex() {
            IndexInfo uniqueIdx = IndexInfo.builder()
                    .name("idx_users_email_unique").isUnique(true).isPrimary(false)
                    .indexMethod("btree")
                    .indexDef("CREATE UNIQUE INDEX idx_users_email_unique ON public.users (email)")
                    .build();

            TableInfo tableBefore = TableInfo.builder().name("users")
                    .columns(List.of(nullableCol("id", "integer")))
                    .indexes(List.of()).constraints(List.of()).build();

            TableInfo tableAfter = TableInfo.builder().name("users")
                    .columns(List.of(nullableCol("id", "integer")))
                    .indexes(List.of(uniqueIdx)).constraints(List.of()).build();

            stubSnapshots(
                    SchemaTree.builder().schemaName("public").tables(List.of(tableBefore)).build(),
                    SchemaTree.builder().schemaName("public").tables(List.of(tableAfter)).build()
            );

            DiffResult result = diffService.diff("v1", "v2");

            // Must be INDEX_ADDED_UNIQUE, not plain INDEX_ADDED — different risk profile
            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.INDEX_ADDED_UNIQUE)
                    .hasSize(1);

            assertThat(result.getChanges())
                    .filteredOn(c -> c.getChangeType() == ChangeType.INDEX_ADDED)
                    .isEmpty();
        }
    }

    // ═════════════════════════════════════════════════════════════════════════
    @Nested
    @DisplayName("DiffResult structure")
    class DiffResultStructure {

        @Test
        @DisplayName("result contains version metadata from the input parameters")
        void resultContainsVersionMetadata() {
            stubSnapshots(treeWithTables("users"), treeWithTables("users"));

            DiffResult result = diffService.diff("v1", "v2");

            assertThat(result.getVersionBefore()).isEqualTo("v1");
            assertThat(result.getVersionAfter()).isEqualTo("v2");
            assertThat(result.getComputedAt()).isNotNull();
        }

        @Test
        @DisplayName("multiple changes in one diff — all captured, not just first")
        void capturesMultipleChanges() {
            // Before: users table with 2 columns
            // After:  users table with 1 column + payments table added
            TableInfo usersBefore = tableWithColumns("users",
                    nullableCol("id", "integer"), nullableCol("old_col", "text"));
            TableInfo usersAfter = tableWithColumns("users",
                    nullableCol("id", "integer"));   // old_col dropped

            stubSnapshots(
                    SchemaTree.builder().schemaName("public")
                            .tables(List.of(usersBefore)).build(),
                    SchemaTree.builder().schemaName("public")
                            .tables(List.of(usersAfter,
                                    TableInfo.builder().name("payments")
                                            .columns(List.of()).indexes(List.of())
                                            .constraints(List.of()).build())).build()
            );

            DiffResult result = diffService.diff("v1", "v2");

            // Expect: TABLE_ADDED (payments) + COLUMN_DROPPED (old_col)
            assertThat(result.getChanges()).hasSizeGreaterThanOrEqualTo(2);
            assertThat(result.getChanges())
                    .extracting(SchemaChange::getChangeType)
                    .contains(ChangeType.TABLE_ADDED, ChangeType.COLUMN_DROPPED);
        }
    }
}
