package com.abhi.jobengine.support;

import org.testcontainers.postgresql.PostgreSQLContainer;

/**
 * One PostgreSQL 16 container for all engine integration tests in the JVM, started on first use
 * and removed by Testcontainers when the JVM exits. Same major version as {@code compose.yaml}.
 */
public final class PostgresTestContainer {

    private static final PostgreSQLContainer CONTAINER = new PostgreSQLContainer("postgres:16")
            .withDatabaseName("job_engine_test");

    static {
        CONTAINER.start();
    }

    private PostgresTestContainer() {
    }

    public static String jdbcUrl() {
        return CONTAINER.getJdbcUrl();
    }

    public static String username() {
        return CONTAINER.getUsername();
    }

    public static String password() {
        return CONTAINER.getPassword();
    }
}
