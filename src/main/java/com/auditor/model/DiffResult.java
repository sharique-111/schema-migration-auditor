package com.auditor.model;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.Instant;
import java.util.List;

/**
 * DiffResult — the complete output of comparing two schema snapshots.
 *
 * This is what GET /api/schemas/diff/{v1}/{v2} returns.
 * It is also what POST /api/migrations/analyze returns (enriched with rollback SQL + AI explanation).
 *
 * WHY NOT A JPA ENTITY:
 * DiffResult is computed on-demand by SchemaDiffService. It is never stored as its own table.
 * The individual SchemaChanges within it are also not stored as rows.
 * If we need to persist a diff result, we serialize the whole thing to JSON and store it
 * inside MigrationEvent.snapshot_data (JSONB). One row, one JSON blob, easy to retrieve.
 *
 * WHY INCLUDE SUMMARY COUNTS (safeCount, warningCount, dangerousCount):
 * The caller (a CI/CD pipeline, a developer dashboard) may want to make a fast decision:
 * "are there any DANGEROUS changes?" without iterating the full changes list.
 * Precomputed counts enable that: if (result.getDangerousCount() > 0) { fail the pipeline }
 *
 * WHY overallRisk:
 * The overall risk of a migration is its WORST single change.
 * If a diff has 10 SAFE changes and 1 DANGEROUS change, the overall risk is DANGEROUS.
 * This single field lets a CI gate check: if (overallRisk == DANGEROUS) { block deploy }
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DiffResult {

    /** UUID of the "before" snapshot */
    private String versionBefore;

    /** UUID of the "after" snapshot */
    private String versionAfter;

    /** When this diff was computed */
    private Instant computedAt;

    /** All detected schema changes, in order: tables first, then columns, then indexes, then constraints */
    private List<SchemaChange> changes;

    // --- Precomputed counts for fast pipeline decisions ---
    private int safeCount;
    private int warningCount;
    private int dangerousCount;

    /**
     * The worst risk level among all changes.
     * DANGEROUS if any change is DANGEROUS.
     * WARNING if any change is WARNING (and none are DANGEROUS).
     * SAFE if all changes are SAFE (or no changes detected).
     *
     * WHY COMPUTE THIS SEPARATELY AND NOT JUST SAY "check the list":
     * A CI/CD pipeline integration check looks like:
     *   if (result.getOverallRisk() == RiskLevel.DANGEROUS) { fail build }
     * That's one comparison, not a stream reduce over the changes list.
     */
    private RiskLevel overallRisk;

    /**
     * Summary-level AI explanation of the entire migration's risk profile.
     * Null if AI is disabled or not requested.
     * Individual changes also have their own aiExplanation field.
     */
    private String aiSummary;

    /**
     * Computed after the changes list is populated.
     * Called by SchemaDiffService once all changes are assembled.
     */
    public void computeSummary() {
        if (changes == null || changes.isEmpty()) {
            safeCount = 0;
            warningCount = 0;
            dangerousCount = 0;
            overallRisk = RiskLevel.SAFE;
            return;
        }

        safeCount = (int) changes.stream().filter(c -> c.getRiskLevel() == RiskLevel.SAFE).count();
        warningCount = (int) changes.stream().filter(c -> c.getRiskLevel() == RiskLevel.WARNING).count();
        dangerousCount = (int) changes.stream().filter(c -> c.getRiskLevel() == RiskLevel.DANGEROUS).count();

        // WHY THIS ORDER: DANGEROUS beats WARNING beats SAFE
        if (dangerousCount > 0) {
            overallRisk = RiskLevel.DANGEROUS;
        } else if (warningCount > 0) {
            overallRisk = RiskLevel.WARNING;
        } else {
            overallRisk = RiskLevel.SAFE;
        }
    }
}
