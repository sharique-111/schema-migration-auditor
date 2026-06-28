package com.auditor.exception;

import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.net.URI;
import java.time.Instant;
import java.util.NoSuchElementException;

/**
 * GlobalExceptionHandler — centralizes all HTTP error responses.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @RestControllerAdvice?
 * ═══════════════════════════════════════════════════════
 * @RestControllerAdvice = @ControllerAdvice + @ResponseBody.
 *
 * @ControllerAdvice marks a class as a "global interceptor" for all @Controller classes
 * in the application. When any @RestController method throws an exception, Spring MVC
 * looks here FIRST before returning a generic 500.
 *
 * @ResponseBody means every method in this class automatically serializes its return
 * value to JSON (same as @RestController's implicit @ResponseBody).
 *
 * WHY THIS MATTERS:
 * Without this class, unhandled exceptions produce Spring Boot's default error response:
 *   {"timestamp": "...", "status": 500, "error": "Internal Server Error", "path": "/..."}
 * That tells the caller NOTHING about what went wrong.
 * With @RestControllerAdvice, we control exactly what JSON the client receives for each
 * exception type.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS ProblemDetail (RFC 9457)?
 * ═══════════════════════════════════════════════════════
 * ProblemDetail is a Spring 6 class implementing the RFC 9457 "Problem Details for HTTP APIs"
 * standard. It defines a standardized JSON error format:
 * {
 *   "type": "https://auditor.example.com/errors/not-found",
 *   "title": "Not Found",
 *   "status": 404,
 *   "detail": "Snapshot not found: abc-123",
 *   "instance": "/api/schemas/abc-123",
 *   "timestamp": "2024-01-15T10:30:00Z"
 * }
 *
 * WHY RFC 9457 AND NOT A CUSTOM ERROR POJO?
 * A custom error POJO (class ErrorResponse { int status; String message; }) is fine but:
 *   - Every project invents its own format → callers have to learn a new format each time
 *   - RFC 9457 is an industry standard → any HTTP client library can handle it
 *   - ProblemDetail is built into Spring 6 — no extra code needed
 *   - It's testable: Spring MockMvc has built-in assertions for ProblemDetail
 * Using RFC 9457 signals awareness of HTTP API standards — good interview talking point.
 *
 * ═══════════════════════════════════════════════════════
 * WHAT IS @ExceptionHandler?
 * ═══════════════════════════════════════════════════════
 * @ExceptionHandler(SomeException.class) marks a method that handles that specific exception
 * (and subclasses). When a controller throws SomeException, Spring calls this method instead
 * of producing a default error response.
 * The method return value is serialized to JSON and sent to the client.
 */
@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * 404 NOT FOUND — when a snapshot UUID doesn't exist in the database.
     * Thrown by SchemaSnapshotService and SchemaDiffService.
     *
     * WHAT IS NoSuchElementException?
     * A standard Java exception (java.util.NoSuchElementException) thrown when an
     * Optional.get() is called on an empty Optional, or when we explicitly throw it
     * (as we do in SchemaDiffService: .orElseThrow(() -> new NoSuchElementException(...))).
     * We chose this over a custom SnapshotNotFoundException to keep the code lean.
     * A production codebase would have custom exceptions for better categorization.
     */
    @ExceptionHandler(NoSuchElementException.class)
    public ProblemDetail handleNotFound(NoSuchElementException ex) {
        log.warn("Resource not found: {}", ex.getMessage());

        ProblemDetail detail = ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, ex.getMessage());
        detail.setTitle("Resource Not Found");
        detail.setType(URI.create("https://schema-auditor/errors/not-found"));
        detail.setProperty("timestamp", Instant.now());
        return detail;
    }

    /**
     * 400 BAD REQUEST — invalid arguments passed to a service or controller.
     *
     * WHAT IS IllegalArgumentException?
     * Standard Java exception signaling a method received an illegal or inappropriate argument.
     * Example: requesting a diff where versionBefore == versionAfter (comparing a snapshot
     * to itself is meaningless).
     */
    @ExceptionHandler(IllegalArgumentException.class)
    public ProblemDetail handleBadRequest(IllegalArgumentException ex) {
        log.warn("Bad request: {}", ex.getMessage());

        ProblemDetail detail = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, ex.getMessage());
        detail.setTitle("Bad Request");
        detail.setType(URI.create("https://schema-auditor/errors/bad-request"));
        detail.setProperty("timestamp", Instant.now());
        return detail;
    }

    /**
     * 500 INTERNAL SERVER ERROR — anything unexpected.
     * This is the catch-all. If a RuntimeException reaches here, it means we didn't
     * anticipate it. We log the full stack trace (for debugging) but return only a
     * safe message to the client (no stack traces in API responses — security risk).
     *
     * WHAT IS the difference between log.error and log.warn?
     * log.warn → "something unexpected but recoverable happened"
     * log.error → "something broke and likely needs human attention"
     * We use log.error here because any unhandled RuntimeException is a bug to fix.
     * The second argument (ex) makes SLF4J include the full stack trace in the log.
     */
    @ExceptionHandler(RuntimeException.class)
    public ProblemDetail handleUnexpected(RuntimeException ex) {
        log.error("Unexpected error in schema auditor", ex);

        ProblemDetail detail = ProblemDetail.forStatusAndDetail(
                HttpStatus.INTERNAL_SERVER_ERROR,
                "An unexpected error occurred. Check application logs for details.");
        detail.setTitle("Internal Server Error");
        detail.setType(URI.create("https://schema-auditor/errors/internal"));
        detail.setProperty("timestamp", Instant.now());
        return detail;
    }
}