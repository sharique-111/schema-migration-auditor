package com.auditor;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/**
 * SchemaAuditorApplication — Spring Boot entry point.
 *
 * @SpringBootApplication is a composite annotation that enables:
 *   - @Configuration: this class can declare @Bean methods
 *   - @EnableAutoConfiguration: Spring Boot auto-configures DataSource, JPA, Flyway, etc.
 *     based on what's on the classpath (e.g., sees postgresql driver → configures DataSource)
 *   - @ComponentScan: scans com.auditor.** for @Service, @Repository, @Controller, @Component
 *
 * STARTUP SEQUENCE (what happens when you hit Run in IntelliJ):
 *   1. Spring Boot reads application.yml
 *   2. HikariCP connection pool initializes, connects to Postgres
 *   3. Flyway runs: checks flyway_schema_history table, applies V1/V2/V3 if not yet applied
 *   4. Hibernate validates our JPA entities against the DB schema
 *   5. Spring scans and wires all beans (@Service, @Repository, @Controller)
 *   6. Embedded Tomcat starts on port 8080
 *   7. App is ready
 *
 * If step 2 fails (DB not reachable) → app exits immediately with clear error.
 * If step 3 fails (bad SQL in migration) → app exits with Flyway error.
 * If step 4 fails (entity doesn't match DB) → app exits with SchemaValidationException.
 * This fail-fast behavior is intentional — better to die at startup than silently misbehave.
 */
@SpringBootApplication
public class SchemaAuditorApplication {

    public static void main(String[] args) {
        SpringApplication.run(SchemaAuditorApplication.class, args);
    }
}
