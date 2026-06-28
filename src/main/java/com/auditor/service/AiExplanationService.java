package com.auditor.service;

import com.auditor.model.DiffResult;
import com.auditor.model.RiskLevel;
import com.auditor.model.SchemaChange;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * AiExplanationService — calls the Anthropic Claude API to generate plain-English
 * explanations of migration risk, targeted at developers, not DBAs.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS THE ANTHROPIC MESSAGES API?
 * ═══════════════════════════════════════════════════════
 * The Anthropic API is a REST API. The endpoint is:
 *   POST https://api.anthropic.com/v1/messages
 *
 * Request body (JSON):
 * {
 *   "model": "claude-sonnet-4-6",
 *   "max_tokens": 1500,
 *   "messages": [
 *     {"role": "user", "content": "Your prompt here"}
 *   ]
 * }
 *
 * Response body (JSON):
 * {
 *   "content": [
 *     {"type": "text", "text": "Claude's response here"}
 *   ],
 *   "usage": {"input_tokens": 150, "output_tokens": 300}
 * }
 *
 * WHAT IS RestClient (Spring 6)?
 * Spring 6 / Boot 3.x introduced RestClient as a fluent HTTP client API.
 * The builder pattern: .post().uri(...).body(...).retrieve().body(...)
 * Each method call returns the next builder step. No intermediate variables needed.
 *
 * WHAT IS .retrieve().body(String.class)?
 * .retrieve() — executes the HTTP request and "retrieves" the response
 * .body(String.class) — deserializes the response body to the given type.
 * Here we get the raw JSON string, then parse it manually with ObjectMapper.
 * Alternative: .body(Map.class) would auto-deserialize via Jackson.
 * We use String here so we can log the raw response for debugging.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS PROMPT ENGINEERING (briefly)?
 * ═══════════════════════════════════════════════════════
 * Prompt engineering = crafting the input text to a language model to get the
 * output you want. Key techniques we use here:
 *
 * 1. ROLE ASSIGNMENT: "You are a senior database engineer..."
 *    → Sets the persona and expertise level for the response.
 *
 * 2. TASK SPECIFICATION: "Explain these schema changes to a Java developer..."
 *    → Defines exactly what we want.
 *
 * 3. STRUCTURED INPUT: We list each change with type + risk level.
 *    → Gives Claude structured data to reason about.
 *
 * 4. OUTPUT FORMAT: "Respond in 3-5 sentences per change."
 *    → Controls response length and format.
 *
 * 5. AUDIENCE AWARENESS: "developer, not a DBA"
 *    → Adjusts vocabulary and assumed knowledge.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS GRACEFUL DEGRADATION?
 * ═══════════════════════════════════════════════════════
 * Our app works without AI. If CLAUDE_API_KEY is not set (="disabled") or the API call
 * fails (network issue, rate limit, etc.), we return the diff result without AI explanations.
 * The risk assessment and rollback SQL (generated locally) are still fully useful.
 * This design principle: never let an OPTIONAL enrichment break the CORE functionality.
 *
 * WHAT IS @Qualifier?
 * When multiple beans of the same type exist (here: multiple String beans in AiConfig),
 * Spring doesn't know which to inject by type alone.
 * @Qualifier("claudeModel") tells Spring: "inject the bean named 'claudeModel'".
 * The bean names come from the @Bean method names in AiConfig.
 */
@Slf4j
@Service
public class AiExplanationService {

    private final RestClient restClient;
    private final ObjectMapper objectMapper;
    private final String model;
    private final Integer maxTokens;
    private final String apiKey;

    public AiExplanationService(
            RestClient claudeRestClient,
            ObjectMapper objectMapper,
            @Qualifier("claudeModel") String model,
            @Qualifier("claudeMaxTokens") Integer maxTokens,
            @Qualifier("claudeApiKey") String apiKey) {
        this.restClient   = claudeRestClient;
        this.objectMapper = objectMapper;
        this.model        = model;
        this.maxTokens    = maxTokens;
        this.apiKey       = apiKey;
    }

    /**
     * Enrich a DiffResult with an AI-generated summary.
     * Returns the same DiffResult with aiSummary set.
     * If AI is disabled or the API call fails: returns the result unchanged.
     *
     * @param result the fully risk-assessed + rollback-SQL-generated DiffResult
     * @return result with aiSummary set (or unchanged if AI unavailable)
     */
    public DiffResult explainDiff(DiffResult result) {
        if (isAiDisabled()) {
            log.info("AI explanation skipped: CLAUDE_API_KEY not configured");
            return result;
        }

        try {
            String summary = callClaudeForSummary(result);
            // Return a new DiffResult with aiSummary set
            // WHY NOT result.setAiSummary(): DiffResult uses @Builder.
            // We could call the setter directly (Lombok @Data generates setters).
            // Here we use the setter for simplicity — the result is mutable at this point.
            result.setAiSummary(summary);
            return result;
        } catch (Exception e) {
            log.warn("AI explanation failed (non-fatal): {}", e.getMessage());
            return result; // graceful degradation
        }
    }

    /**
     * Ask Claude to explain the most important risks in plain English.
     *
     * WHAT DOES THE PROMPT CONTAIN?
     * We build a structured summary of all changes: their type, table, and risk level.
     * We then ask Claude to explain the DANGEROUS and WARNING changes to a developer.
     *
     * WHY ONLY DANGEROUS + WARNING IN THE PROMPT?
     * SAFE changes are self-explanatory. Explaining 10 SAFE changes wastes tokens.
     * We focus Claude's attention (and our token budget) on what the developer needs to act on.
     *
     * WHAT IS max_tokens?
     * The maximum number of tokens Claude can generate in its response.
     * Tokens ≈ words / 0.75 (English text). 1500 tokens ≈ ~1100 words.
     * Setting a limit prevents runaway responses and controls API cost.
     * Claude may generate fewer tokens than the max — it stops when it's done.
     *
     * WHAT IS token?
     * A token is the basic unit of text that language models process.
     * In English: roughly 1 token = 0.75 words.
     * "schema migration" = 2 tokens. "ALTER TABLE users DROP COLUMN" = 7 tokens.
     * Claude Sonnet 4.6 has a context window of ~200,000 tokens.
     * Input tokens (our prompt) + output tokens (Claude's response) are both billed.
     */
    private String callClaudeForSummary(DiffResult result) throws Exception {
        // Build prompt from the diff result
        String prompt = buildSummaryPrompt(result);

        // Build the request payload as a Map (Jackson serializes it to JSON)
        // WHAT IS Map.of()?
        // Java 9+: creates an immutable Map with literal key-value pairs.
        // Equivalent to new HashMap<>() + put() calls, but concise and immutable.
        Map<String, Object> requestBody = Map.of(
                "model", model,
                "max_tokens", maxTokens,
                "messages", List.of(
                        Map.of("role", "user", "content", prompt)
                )
        );

        // Execute the HTTP POST via RestClient (configured with base URL + headers in AiConfig)
        String rawResponse = restClient
                .post()
                .uri("/messages")           // relative to https://api.anthropic.com/v1
                .body(requestBody)          // Jackson serializes Map → JSON body
                .retrieve()
                .body(String.class);        // get raw response JSON string

        // Parse the response JSON to extract Claude's text
        // RESPONSE STRUCTURE: {"content": [{"type": "text", "text": "..."}], "usage": {...}}
        // WHAT IS objectMapper.readTree()?
        // Parses a JSON string into a JsonNode tree — the Jackson "DOM" for JSON.
        // We traverse: root → content array → first element → text field → string value.
        var responseNode = objectMapper.readTree(rawResponse);
        return responseNode
                .path("content")     // → the content array
                .path(0)             // → first element
                .path("text")        // → the text field
                .asText();           // → String value (empty string if path not found, not NPE)
    }

    /**
     * Build the prompt for the Claude API call.
     *
     * WHAT IS A "PROMPT TEMPLATE"?
     * A fixed structure with variable slots filled in from our data.
     * We describe the task, provide the data (changes list), and specify the output format.
     *
     * WHY TEXT BLOCKS HERE:
     * The prompt spans multiple lines and mixes fixed text with variable data.
     * Text blocks + String.formatted() make this readable and maintainable.
     */
    private String buildSummaryPrompt(DiffResult result) {
        // Only include WARNING and DANGEROUS changes in the prompt — SAFE ones are boring
        List<SchemaChange> importantChanges = result.getChanges().stream()
                .filter(c -> c.getRiskLevel() != RiskLevel.SAFE)
                .toList();

        if (importantChanges.isEmpty()) {
            return "A database schema migration was analyzed. All " + result.getSafeCount() +
                   " detected changes are SAFE (additive only). Please confirm this is safe to apply.";
        }

        // Build the changes list for the prompt
        // WHAT IS Collectors.joining("\n")?
        // Joins all stream elements into a single String, separated by newlines.
        // Equivalent to: StringBuilder sb; for each element: sb.append(element + "\n");
        String changesList = importantChanges.stream()
                .map(c -> String.format("  - [%s] %s on table '%s'%s: %s",
                        c.getRiskLevel(),
                        c.getChangeType(),
                        c.getTableName(),
                        c.getColumnName() != null ? "."+c.getColumnName() : "",
                        c.getRiskReason()))
                .collect(Collectors.joining("\n"));

        return """
                You are a senior database engineer reviewing a schema migration before deployment.
                
                A diff between two schema snapshots detected the following WARNING and DANGEROUS changes:
                
                %s
                
                Total changes: %d safe, %d warning, %d dangerous.
                
                Please provide a concise, practical explanation (3-5 sentences) for a Java developer 
                (not a DBA) covering:
                1. What is the most critical risk in this migration?
                2. What should they check or do BEFORE applying these changes to production?
                3. Any safe migration patterns they should follow instead of the current approach.
                
                Be direct and actionable. Use plain language. No bullet points — write in paragraphs.
                """.formatted(
                changesList,
                result.getSafeCount(),
                result.getWarningCount(),
                result.getDangerousCount()
        );
    }

    /**
     * Check if AI is disabled.
     * AI is disabled when no API key is configured (the value is "disabled" from application.yml).
     */
    private boolean isAiDisabled() {
        return "disabled".equalsIgnoreCase(apiKey) || apiKey == null || apiKey.isBlank();
    }
}
