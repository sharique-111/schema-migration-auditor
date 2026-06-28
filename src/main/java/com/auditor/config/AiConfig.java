package com.auditor.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.client.RestClient;

/**
 * AiConfig — configures the HTTP client for Claude API calls.
 *
 * WHY RESTCLIENT AND NOT RESTTEMPLATE:
 * RestTemplate is Spring's older synchronous HTTP client. Spring 6 (Boot 3.x) introduced
 * RestClient as a modern fluent replacement. RestClient has a cleaner API and is the
 * recommended choice for new Spring Boot 3.x projects.
 * We do NOT use WebClient (reactive) because our app is servlet-based (not reactive).
 * Mixing reactive and servlet is complex and unnecessary for a portfolio project.
 *
 * WHY NOT A DEDICATED ANTHROPIC SDK:
 * The Anthropic Java SDK exists but adds a dependency for functionality we can implement
 * in ~50 lines. For a portfolio project, owning the HTTP call demonstrates you understand
 * what the SDK wraps. For production, the SDK is the right choice.
 *
 * WHY @Value AND NOT @ConfigurationProperties:
 * We have 4 Claude-related config values. @ConfigurationProperties is better for
 * large groups of related config (it binds a whole POJO). For 4 values, @Value
 * with ${...} expressions is simpler and just as readable.
 */
@Configuration
public class AiConfig {

    // WHY :disabled AS DEFAULT:
    // If CLAUDE_API_KEY is not set in the environment, this is "disabled".
    // AiExplanationService checks for this string and returns a graceful message
    // instead of making an HTTP call that would fail with 401 Unauthorized.
    @Value("${claude.api.key:disabled}")
    private String apiKey;

    @Value("${claude.api.base-url:https://api.anthropic.com/v1}")
    private String baseUrl;

    @Value("${claude.api.model:claude-sonnet-4-6}")
    private String model;

    @Value("${claude.api.max-tokens:1500}")
    private int maxTokens;

    /**
     * RestClient pre-configured with Anthropic's base URL and required headers.
     *
     * WHY SET DEFAULT HEADERS HERE AND NOT IN EACH REQUEST:
     * The Anthropic API requires three headers on every request:
     *   - Content-Type: application/json
     *   - x-api-key: your key
     *   - anthropic-version: the API version
     * Setting them once in the bean means AiExplanationService just calls .post()
     * without re-specifying headers every time. DRY principle.
     *
     * WHY anthropic-version HEADER:
     * Anthropic versions their API (e.g., "2023-06-01"). If they change the response
     * format in a new version, your code continues to work because you pinned a version.
     * This is good practice for any versioned API.
     */
    @Bean
    public RestClient claudeRestClient() {
        return RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader("Content-Type", "application/json")
                .defaultHeader("x-api-key", apiKey)
                .defaultHeader("anthropic-version", "2023-06-01")
                .build();
    }

    // Expose these so AiExplanationService can use them without @Value repetition
    @Bean
    public String claudeModel() {
        return model;
    }

    @Bean
    public Integer claudeMaxTokens() {
        return maxTokens;
    }

    @Bean
    public String claudeApiKey() {
        return apiKey;
    }
}
