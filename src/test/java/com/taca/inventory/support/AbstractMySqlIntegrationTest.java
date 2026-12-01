package com.taca.inventory.support;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.UUID;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.mysql.MySQLContainer;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
                "inventory.security.internal-token=" + AbstractMySqlIntegrationTest.INTERNAL_TOKEN,
                "spring.liquibase.contexts=test",
                "spring.kafka.listener.auto-startup=false",
                "inventory.expiry.enabled=false",
                "inventory.outbox.enabled=false",
                "spring.datasource.hikari.maximum-pool-size=20",
                "spring.datasource.hikari.connection-timeout=10000"
        })
@AutoConfigureMockMvc
public abstract class AbstractMySqlIntegrationTest {

    protected static final String INTERNAL_TOKEN = "test-internal-token";

    protected static final UUID SKU_A = UUID.fromString("01938000-0000-7000-8000-000000001001");
    protected static final UUID SKU_B = UUID.fromString("01938000-0000-7000-8000-000000001002");
    protected static final UUID SKU_C = UUID.fromString("01938000-0000-7000-8000-000000001003");
    protected static final UUID SKU_D = UUID.fromString("01938000-0000-7000-8000-000000001004");

    private static final String JDBC_URL;
    private static final String USERNAME;
    private static final String PASSWORD;
    private static final MySQLContainer MYSQL_CONTAINER;

    static {
        String externalUrl = resolveConfig("test.mysql.url", "TEST_MYSQL_URL", null);
        if (externalUrl != null) {
            String normalizedExternal = ensureJdbcParams(externalUrl);
            String user = resolveConfig("test.mysql.username", "TEST_MYSQL_USERNAME", "root");
            String pass = resolveConfig("test.mysql.password", "TEST_MYSQL_PASSWORD", "root");
            String schemaName = "inventorydb_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
            String adminUrl = replaceDatabase(normalizedExternal, "");

            createEphemeralSchema(adminUrl, user, pass, schemaName);
            registerCleanupHook(adminUrl, user, pass, schemaName);

            JDBC_URL = replaceDatabase(normalizedExternal, schemaName);
            USERNAME = user;
            PASSWORD = pass;
            MYSQL_CONTAINER = null;
        } else {
            MYSQL_CONTAINER = new MySQLContainer("mysql:8.4")
                    .withDatabaseName("inventorydb")
                    .withUsername("inventory")
                    .withPassword("inventory");
            MYSQL_CONTAINER.start();

            JDBC_URL = ensureJdbcParams(MYSQL_CONTAINER.getJdbcUrl());
            USERNAME = MYSQL_CONTAINER.getUsername();
            PASSWORD = MYSQL_CONTAINER.getPassword();
        }
    }

    @DynamicPropertySource
    static void registerDataSourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> JDBC_URL);
        registry.add("spring.datasource.username", () -> USERNAME);
        registry.add("spring.datasource.password", () -> PASSWORD);
        registry.add("spring.liquibase.contexts", () -> "test");
    }

    private static void createEphemeralSchema(String adminUrl, String user, String pass, String schemaName) {
        try (Connection connection = DriverManager.getConnection(adminUrl, user, pass);
             Statement statement = connection.createStatement()) {
            statement.execute(
                    "CREATE DATABASE IF NOT EXISTS `" + schemaName + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci");
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to create ephemeral integration test schema: " + schemaName, ex);
        }
    }

    private static void registerCleanupHook(String adminUrl, String user, String pass, String schemaName) {
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            try (Connection connection = DriverManager.getConnection(adminUrl, user, pass);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS `" + schemaName + "`");
            } catch (Exception ignored) {
                // Best-effort cleanup on JVM exit after Spring context shutdown.
            }
        }, "it-mysql-schema-cleanup"));
    }

    private static String resolveConfig(String sysProp, String envVar, String defaultValue) {
        String value = System.getProperty(sysProp);
        if (value == null || value.isBlank()) {
            value = System.getenv(envVar);
        }
        return (value == null || value.isBlank()) ? defaultValue : value.trim();
    }

    private static String ensureJdbcParams(String url) {
        String sep = url.contains("?") ? "&" : "?";
        StringBuilder sb = new StringBuilder(url);
        if (!url.contains("useSSL=")) {
            sb.append(sep).append("useSSL=false");
            sep = "&";
        }
        if (!url.contains("allowPublicKeyRetrieval=")) {
            sb.append(sep).append("allowPublicKeyRetrieval=true");
            sep = "&";
        }
        if (!url.contains("serverTimezone=")) {
            sb.append(sep).append("serverTimezone=UTC");
        }
        return sb.toString();
    }

    private static String replaceDatabase(String jdbcUrl, String databaseName) {
        int queryIdx = jdbcUrl.indexOf('?');
        String base = queryIdx >= 0 ? jdbcUrl.substring(0, queryIdx) : jdbcUrl;
        String query = queryIdx >= 0 ? jdbcUrl.substring(queryIdx) : "";

        int schemeEnd = base.indexOf("://");
        if (schemeEnd < 0) {
            throw new IllegalArgumentException("Invalid MySQL JDBC URL: " + jdbcUrl);
        }
        int pathStart = base.indexOf('/', schemeEnd + 3);
        String authority = pathStart >= 0 ? base.substring(0, pathStart) : base;
        String path = (databaseName == null || databaseName.isEmpty()) ? "/" : "/" + databaseName;
        return authority + path + query;
    }
}