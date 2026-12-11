package com.example.tasks.api;

import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The shared, migrated PostgreSQL container of {@link TaskApiIntegrationTest} and its directory
 * users, for integration tests in other packages. Touching any field starts the container once.
 */
public final class TaskApiIntegrationTestAccess {

    public static final JdbcTemplate ADMIN = TaskApiIntegrationTest.ADMIN;
    public static final String JDBC_URL = TaskApiIntegrationTest.JDBC_URL;
    public static final String APP_PASSWORD = TaskApiIntegrationTest.APP_PASSWORD;
    public static final UUID CREATOR = TaskApiIntegrationTest.CREATOR;
    public static final UUID ASSIGNEE = TaskApiIntegrationTest.ASSIGNEE;
    public static final UUID REPLACEMENT = TaskApiIntegrationTest.REPLACEMENT;
    public static final UUID OUTSIDER = TaskApiIntegrationTest.OUTSIDER;

    private TaskApiIntegrationTestAccess() {
    }
}
