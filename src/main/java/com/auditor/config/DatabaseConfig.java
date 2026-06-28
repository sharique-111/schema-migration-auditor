package com.auditor.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * DatabaseConfig — explicit wiring of our JdbcTemplate.
 *
 * WHY DOES THIS CLASS EXIST IF SPRING BOOT AUTO-CONFIGURES JDBCTEMPLATE?
 * Spring Boot does auto-configure a JdbcTemplate bean if it sees a DataSource.
 * We declare it explicitly for two reasons:
 *
 *   1. INTERVIEW CLARITY: When you're asked "how does your JdbcTemplate get configured?",
 *      you can point to this class and explain it. Auto-magic is hard to explain.
 *
 *   2. FUTURE FLEXIBILITY: If we ever need two DataSources (e.g., one for our app tables,
 *      one for the target schema being audited), we'd need to @Qualifier them.
 *      Having explicit beans is the correct foundation for that.
 *
 * HikariCP (the connection pool) is auto-configured by Spring Boot from application.yml.
 * The pool settings (max-pool-size, min-idle, etc.) in application.yml flow through
 * HikariDataSource automatically — no Java code needed to configure Hikari.
 *
 * CONNECTION POOLING WHY:
 * Without a pool, every SQL query would open a TCP connection to Postgres, authenticate,
 * run the query, and close the connection. For pg_catalog queries (fast, many of them),
 * this overhead would dominate. HikariCP keeps connections open and reuses them.
 * HikariCP is the fastest Java connection pool (benchmarked). Spring Boot chose it as default
 * in Spring Boot 2.0+ for this reason.
 */
@Configuration
public class DatabaseConfig {

    /**
     * JdbcTemplate — used by SchemaSnapshotService to query pg_catalog.
     *
     * WHY JDBCTEMPLATE AND NOT PLAIN JDBC:
     * Plain JDBC requires: get connection from pool, create statement, execute,
     * handle ResultSet, close statement, close connection — all in try/finally blocks.
     * JdbcTemplate wraps all of that. You write the SQL and a row mapper. That's it.
     * Connection is returned to the HikariCP pool automatically even if an exception occurs.
     *
     * WHY NOT JPA/EntityManager FOR pg_catalog:
     * pg_catalog tables (pg_class, pg_attribute, pg_constraint, pg_index) have no
     * JPA entity mappings. They are Postgres internal system tables with OID-based
     * relationships. You cannot @Entity them. Raw SQL via JdbcTemplate is the correct tool.
     */
    @Bean
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        JdbcTemplate template = new JdbcTemplate(dataSource);

        // WHY SET FETCH SIZE:
        // pg_catalog queries can return many rows (e.g., all columns across all tables).
        // Fetch size controls how many rows the JDBC driver fetches per round-trip.
        // Default is 0 (driver-specific, often fetches all rows at once).
        // 100 is a good balance — fewer round-trips than 1, less memory than unbounded.
        template.setFetchSize(100);

        return template;
    }
}
