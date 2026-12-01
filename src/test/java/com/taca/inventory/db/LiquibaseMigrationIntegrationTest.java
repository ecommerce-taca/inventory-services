package com.taca.inventory.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import liquibase.Contexts;
import liquibase.LabelExpression;
import liquibase.Liquibase;
import liquibase.database.Database;
import liquibase.database.DatabaseFactory;
import liquibase.database.jvm.JdbcConnection;
import liquibase.resource.ClassLoaderResourceAccessor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.mysql.MySQLContainer;

class LiquibaseMigrationIntegrationTest {

    private static final String CHANGELOG = "db/changelog/db.changelog-master.yaml";

    private static final List<String> EXPECTED_TABLES = List.of(
            "inventory_items",
            "stock_reservations",
            "stock_reservation_items",
            "stock_movements",
            "idempotency_keys",
            "outbox_events",
            "inventory_audits"
    );

    private static MySQLContainer mysqlContainer;
    private static String adminJdbcUrl;
    private static String dbUsername;
    private static String dbPassword;

    private String testSchema;
    private String testSchemaJdbcUrl;

    @BeforeAll
    static void initMySqlConnection() {
        String configuredUrl = resolveSetting("test.mysql.url", "TEST_MYSQL_URL");
        if (configuredUrl != null && !configuredUrl.isBlank()) {
            adminJdbcUrl = ensureJdbcParams(configuredUrl);
            dbUsername = resolveSetting("test.mysql.username", "TEST_MYSQL_USERNAME", "root");
            dbPassword = resolveSetting("test.mysql.password", "TEST_MYSQL_PASSWORD", "root");
        } else {
            mysqlContainer = new MySQLContainer("mysql:8.4")
                    .withDatabaseName("inventorydb")
                    .withUsername("root")
                    .withPassword("root");
            mysqlContainer.start();
            adminJdbcUrl = ensureJdbcParams(mysqlContainer.getJdbcUrl());
            dbUsername = mysqlContainer.getUsername();
            dbPassword = mysqlContainer.getPassword();
        }
    }

    @AfterAll
    static void stopMySqlContainer() {
        if (mysqlContainer != null) {
            mysqlContainer.stop();
        }
    }

    @BeforeEach
    void createIsolatedSchema() throws SQLException {
        String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        testSchema = "inventorydb_test_" + suffix;
        try (Connection conn = DriverManager.getConnection(adminJdbcUrl, dbUsername, dbPassword);
             Statement st = conn.createStatement()) {
            st.execute("CREATE DATABASE `" + testSchema + "`");
        }
        testSchemaJdbcUrl = replaceDatabaseName(adminJdbcUrl, testSchema);
    }

    @AfterEach
    void dropIsolatedSchema() throws SQLException {
        if (testSchema == null) {
            return;
        }
        try (Connection conn = DriverManager.getConnection(adminJdbcUrl, dbUsername, dbPassword);
             Statement st = conn.createStatement()) {
            st.execute("DROP DATABASE IF EXISTS `" + testSchema + "`");
        }
    }

    @Test
    @DisplayName("Migration creates all 7 tables with InnoDB, utf8mb4_0900_ai_ci, columns, PKs, UQs, and FKs")
    void migrationCreatesAllSevenTablesColumnsKeysAndConstraints() throws Exception {
        runLiquibaseUpdate("prod");

        try (Connection conn = openTestConnection()) {
            assertThat(queryString(conn,
                    "SELECT DEFAULT_CHARACTER_SET_NAME FROM INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME = ?",
                    testSchema)).isEqualTo("utf8mb4");
            assertThat(queryString(conn,
                    "SELECT DEFAULT_COLLATION_NAME FROM INFORMATION_SCHEMA.SCHEMATA WHERE SCHEMA_NAME = ?",
                    testSchema)).isEqualTo("utf8mb4_0900_ai_ci");

            Map<String, TableMeta> tables = loadTables(conn);
            assertThat(tables.keySet()).containsAll(EXPECTED_TABLES);
            for (String table : EXPECTED_TABLES) {
                TableMeta meta = tables.get(table);
                assertThat(meta.engine()).as("engine for %s", table).isEqualToIgnoringCase("InnoDB");
                assertThat(meta.collation()).as("collation for %s", table).isEqualTo("utf8mb4_0900_ai_ci");
            }

            assertThat(loadColumns(conn, "inventory_items")).containsExactlyInAnyOrder(
                    "id", "sku_id", "product_id", "shop_id", "seller_sku", "status",
                    "qty_available", "qty_reserved", "version", "source_version", "created_at", "updated_at");
            assertThat(loadColumns(conn, "stock_reservations")).containsExactlyInAnyOrder(
                    "id", "order_intent_id", "order_id", "idempotency_key", "status",
                    "expires_at", "committed_at", "released_at", "release_reason", "expired_at",
                    "created_at", "updated_at");
            assertThat(loadColumns(conn, "stock_reservation_items")).containsExactlyInAnyOrder(
                    "id", "reservation_id", "sku_id", "quantity", "created_at");
            assertThat(loadColumns(conn, "stock_movements")).containsExactlyInAnyOrder(
                    "id", "sku_id", "reservation_id", "order_intent_id", "delta_available",
                    "delta_reserved", "reason", "source", "actor_user_id", "reference_id", "occurred_at");
            assertThat(loadColumns(conn, "idempotency_keys")).containsExactlyInAnyOrder(
                    "idempotency_key", "operation", "caller_scope", "request_hash",
                    "response_status", "response_snapshot", "status", "created_at", "expires_at");
            assertThat(loadColumns(conn, "outbox_events")).containsExactlyInAnyOrder(
                    "id", "aggregate_type", "aggregate_id", "event_type", "topic", "payload",
                    "traceparent", "tracestate", "request_id", "occurred_at", "published_at",
                    "attempt_count", "last_error", "dlq_at");
            assertThat(loadColumns(conn, "inventory_audits")).containsExactlyInAnyOrder(
                    "id", "actor_user_id", "actor_role", "shop_id", "sku_id", "operation",
                    "reason", "before_summary", "after_summary", "trace_id", "request_id", "occurred_at");

            assertIndexColumns(conn, "inventory_items", "uq_inventory_items_sku_id", true, List.of("sku_id"));
            assertIndexColumns(conn, "stock_reservations", "uq_stock_reservations_idem_intent", true,
                    List.of("idempotency_key", "order_intent_id"));
            assertIndexColumns(conn, "stock_reservation_items", "uq_stock_reservation_items_res_sku", true,
                    List.of("reservation_id", "sku_id"));
            assertIndexColumns(conn, "idempotency_keys", "PRIMARY", true,
                    List.of("idempotency_key", "operation", "caller_scope"));

            assertThat(hasForeignKey(conn, "stock_reservation_items",
                    "fk_stock_reservation_items_reservation", "reservation_id", "stock_reservations", "id"))
                    .isTrue();
        }
    }

    @Test
    @DisplayName("Migration creates all 13 secondary indexes with exact column ordering")
    void migrationCreatesAllThirteenSecondaryIndexes() throws Exception {
        runLiquibaseUpdate("prod");

        try (Connection conn = openTestConnection()) {
            assertIndexColumns(conn, "inventory_items", "idx_inventory_items_shop_status_updated", false,
                    List.of("shop_id", "status", "updated_at"));
            assertIndexColumns(conn, "inventory_items", "idx_inventory_items_product_status", false,
                    List.of("product_id", "status"));

            assertIndexColumns(conn, "stock_reservations", "idx_stock_reservations_intent_status", false,
                    List.of("order_intent_id", "status"));
            assertIndexColumns(conn, "stock_reservations", "idx_stock_reservations_status_expires", false,
                    List.of("status", "expires_at"));

            assertIndexColumns(conn, "stock_reservation_items", "idx_stock_reservation_items_sku_res", false,
                    List.of("sku_id", "reservation_id"));

            assertIndexColumns(conn, "stock_movements", "idx_stock_movements_sku_occurred", false,
                    List.of("sku_id", "occurred_at"));
            assertIndexColumns(conn, "stock_movements", "idx_stock_movements_res_occurred", false,
                    List.of("reservation_id", "occurred_at"));
            assertIndexColumns(conn, "stock_movements", "idx_stock_movements_ref_reason", false,
                    List.of("reference_id", "reason"));

            assertIndexColumns(conn, "idempotency_keys", "idx_idempotency_keys_expires", false,
                    List.of("expires_at"));

            assertIndexColumns(conn, "outbox_events", "idx_outbox_events_pub_occurred", false,
                    List.of("published_at", "occurred_at"));
            assertIndexColumns(conn, "outbox_events", "idx_outbox_events_agg_occurred", false,
                    List.of("aggregate_type", "aggregate_id", "occurred_at"));

            assertIndexColumns(conn, "inventory_audits", "idx_inventory_audits_sku_occurred", false,
                    List.of("sku_id", "occurred_at"));
            assertIndexColumns(conn, "inventory_audits", "idx_inventory_audits_shop_occurred", false,
                    List.of("shop_id", "occurred_at"));
        }
    }

    @Test
    @DisplayName("CHECK, UNIQUE, and FK constraints reject invalid data")
    void checkUniqueAndForeignKeyConstraintsEnforceDomainInvariants() throws Exception {
        runLiquibaseUpdate("prod");

        try (Connection conn = openTestConnection()) {
            assertSqlException(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-1', 'ACTIVE', -1, 0, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-2', 'ACTIVE', 1000000000, 0, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-3', 'ACTIVE', 0, -1, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-4', 'ACTIVE', 0, 1000000000, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-5', 'ACTIVE', 0, 0, -1, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-6', 'DELETED', 0, 0, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");

            String dupSkuHex = UUID.randomUUID().toString().replace("-", "");
            execute(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + dupSkuHex + "'), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-DUP', 'ACTIVE', 1, 0, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO inventory_items (id, sku_id, product_id, shop_id, seller_sku, status, qty_available, qty_reserved, version, source_version, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + dupSkuHex + "'), UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'SKU-DUP-2', 'ACTIVE', 1, 0, 0, 1, UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");

            assertSqlException(conn,
                    "INSERT INTO stock_reservations (id, order_intent_id, idempotency_key, status, expires_at, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), 'idem-bad', 'CANCELLED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");

            String resIdHex = UUID.randomUUID().toString().replace("-", "");
            String intentIdHex = UUID.randomUUID().toString().replace("-", "");
            execute(conn,
                    "INSERT INTO stock_reservations (id, order_intent_id, idempotency_key, status, expires_at, created_at, updated_at) "
                            + "VALUES (UNHEX('" + resIdHex + "'), UNHEX('" + intentIdHex + "'), 'idem-ok', 'RESERVED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO stock_reservations (id, order_intent_id, idempotency_key, status, expires_at, created_at, updated_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + intentIdHex + "'), 'idem-ok', 'RESERVED', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), UTC_TIMESTAMP(6))");

            assertSqlException(conn,
                    "INSERT INTO stock_reservation_items (id, reservation_id, sku_id, quantity, created_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + resIdHex + "'), UNHEX(REPLACE(UUID(),'-','')), 0, UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO stock_reservation_items (id, reservation_id, sku_id, quantity, created_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + resIdHex + "'), UNHEX(REPLACE(UUID(),'-','')), 1000000000, UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO stock_reservation_items (id, reservation_id, sku_id, quantity, created_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + dupSkuHex + "'), 1, UTC_TIMESTAMP(6))");
            execute(conn,
                    "INSERT INTO stock_reservation_items (id, reservation_id, sku_id, quantity, created_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + resIdHex + "'), UNHEX('" + dupSkuHex + "'), 1, UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO stock_reservation_items (id, reservation_id, sku_id, quantity, created_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + resIdHex + "'), UNHEX('" + dupSkuHex + "'), 2, UTC_TIMESTAMP(6))");

            assertSqlException(conn,
                    "INSERT INTO stock_movements (id, sku_id, delta_available, delta_reserved, reason, source, reference_id, occurred_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + dupSkuHex + "'), 1, 0, 'INVALID_REASON', 'SYSTEM', 'ref-1', UTC_TIMESTAMP(6))");
            assertSqlException(conn,
                    "INSERT INTO stock_movements (id, sku_id, delta_available, delta_reserved, reason, source, reference_id, occurred_at) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), UNHEX('" + dupSkuHex + "'), 1, 0, 'INITIALIZE', 'BUYER', 'ref-2', UTC_TIMESTAMP(6))");

            assertSqlException(conn,
                    "INSERT INTO outbox_events (id, aggregate_type, aggregate_id, event_type, topic, payload, occurred_at, attempt_count) "
                            + "VALUES (UNHEX(REPLACE(UUID(),'-','')), 'RESERVATION', UNHEX(REPLACE(UUID(),'-','')), 'inventory.reserved', 'inventory.events.v1', '{}', UTC_TIMESTAMP(6), -1)");
        }
    }

    @Test
    @DisplayName("Seed fixtures (011) are skipped in prod context")
    void seedFixturesSkippedInProdContext() throws Exception {
        runLiquibaseUpdate("prod");

        try (Connection conn = openTestConnection()) {
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM inventory_items")).isZero();
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM stock_reservations")).isZero();
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM stock_reservation_items")).isZero();
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM stock_movements")).isZero();
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM idempotency_keys")).isZero();
        }
    }

    @Test
    @DisplayName("Seed fixtures (011) populate reconciled balances, reservations, movements, and idempotency key in test context")
    void seedFixturesAppliedAndReconciledInTestContext() throws Exception {
        runLiquibaseUpdate("test");

        try (Connection conn = openTestConnection()) {
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM inventory_items")).isEqualTo(4);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM inventory_items WHERE status = 'ACTIVE' AND qty_available = 10 AND qty_reserved = 0"))
                    .isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM inventory_items WHERE status = 'ACTIVE' AND qty_available = 0 AND qty_reserved = 0"))
                    .isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM inventory_items WHERE status = 'DISABLED' AND qty_available = 0 AND qty_reserved = 0"))
                    .isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM inventory_items WHERE status = 'ACTIVE' AND qty_available = 5 AND qty_reserved = 5"))
                    .isEqualTo(1);

            assertThat(queryLong(conn, "SELECT COUNT(*) FROM stock_reservations")).isEqualTo(5);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM stock_reservations WHERE status = 'RESERVED' AND expires_at > UTC_TIMESTAMP(6)"))
                    .isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM stock_reservations WHERE status = 'RESERVED' AND expires_at < UTC_TIMESTAMP(6)"))
                    .isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM stock_reservations WHERE status = 'COMMITTED'")).isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM stock_reservations WHERE status = 'RELEASED'")).isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM stock_reservations WHERE status = 'EXPIRED'")).isEqualTo(1);

            assertThat(queryLong(conn, "SELECT COUNT(*) FROM stock_reservation_items")).isEqualTo(5);
            assertThat(queryLong(conn,
                    "SELECT COALESCE(SUM(sri.quantity), 0) "
                            + "FROM stock_reservation_items sri "
                            + "JOIN stock_reservations sr ON sr.id = sri.reservation_id "
                            + "WHERE sr.status = 'RESERVED'"))
                    .isEqualTo(5);

            long mismatchedRows = queryLong(conn,
                    "SELECT COUNT(*) FROM inventory_items ii "
                            + "LEFT JOIN ("
                            + "  SELECT sku_id, COALESCE(SUM(delta_available), 0) AS sum_avail, "
                            + "         COALESCE(SUM(delta_reserved), 0) AS sum_res "
                            + "  FROM stock_movements GROUP BY sku_id"
                            + ") sm ON sm.sku_id = ii.sku_id "
                            + "WHERE COALESCE(sm.sum_avail, 0) <> ii.qty_available "
                            + "   OR COALESCE(sm.sum_res, 0) <> ii.qty_reserved");
            assertThat(mismatchedRows).as("unreconciled inventory_items rows").isZero();

            assertThat(queryLong(conn, "SELECT COUNT(*) FROM idempotency_keys")).isEqualTo(1);
            assertThat(queryLong(conn,
                    "SELECT COUNT(*) FROM idempotency_keys "
                            + "WHERE operation = 'RESERVE' "
                            + "  AND expires_at > UTC_TIMESTAMP(6) "
                            + "  AND expires_at <= DATE_ADD(UTC_TIMESTAMP(6), INTERVAL 25 HOUR)"))
                    .isEqualTo(1);
        }
    }

    @Test
    @DisplayName("Rollback to tag 'baseline' drops all 7 tables and re-applying test context restores all 4 reconciled SKUs")
    void rollbackToBaselineAndReapplyRestoresSchemaAndFixtures() throws Exception {
        runLiquibaseUpdate("test");
        runLiquibaseRollback("baseline", "test");

        try (Connection conn = openTestConnection()) {
            Set<String> remainingTables = loadTables(conn).keySet();
            assertThat(remainingTables).doesNotContainAnyElementsOf(EXPECTED_TABLES);
        }

        runLiquibaseUpdate("test");

        try (Connection conn = openTestConnection()) {
            assertThat(loadTables(conn).keySet()).containsAll(EXPECTED_TABLES);
            assertThat(queryLong(conn, "SELECT COUNT(*) FROM inventory_items")).isEqualTo(4);
            long mismatchedRows = queryLong(conn,
                    "SELECT COUNT(*) FROM inventory_items ii "
                            + "LEFT JOIN ("
                            + "  SELECT sku_id, COALESCE(SUM(delta_available), 0) AS sum_avail, "
                            + "         COALESCE(SUM(delta_reserved), 0) AS sum_res "
                            + "  FROM stock_movements GROUP BY sku_id"
                            + ") sm ON sm.sku_id = ii.sku_id "
                            + "WHERE COALESCE(sm.sum_avail, 0) <> ii.qty_available "
                            + "   OR COALESCE(sm.sum_res, 0) <> ii.qty_reserved");
            assertThat(mismatchedRows).isZero();
        }
    }

    @SuppressWarnings("deprecation")
    private void runLiquibaseUpdate(String contexts) throws Exception {
        try (Connection conn = openTestConnection()) {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(conn));
            try (Liquibase liquibase = new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database)) {
                liquibase.update(new Contexts(contexts), new LabelExpression());
            }
        }
    }

    @SuppressWarnings("deprecation")
    private void runLiquibaseRollback(String tag, String contexts) throws Exception {
        try (Connection conn = openTestConnection()) {
            Database database = DatabaseFactory.getInstance()
                    .findCorrectDatabaseImplementation(new JdbcConnection(conn));
            try (Liquibase liquibase = new Liquibase(CHANGELOG, new ClassLoaderResourceAccessor(), database)) {
                liquibase.rollback(tag, new Contexts(contexts), new LabelExpression());
            }
        }
    }

    private Connection openTestConnection() throws SQLException {
        return DriverManager.getConnection(testSchemaJdbcUrl, dbUsername, dbPassword);
    }

    private static void execute(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement()) {
            st.execute(sql);
        }
    }

    private static void assertSqlException(Connection conn, String sql) {
        assertThatThrownBy(() -> execute(conn, sql))
                .as("Expected SQLException for: %s", sql)
                .isInstanceOf(SQLException.class);
    }

    private Map<String, TableMeta> loadTables(Connection conn) throws SQLException {
        String sql = "SELECT TABLE_NAME, ENGINE, TABLE_COLLATION "
                + "FROM INFORMATION_SCHEMA.TABLES WHERE TABLE_SCHEMA = ?";
        Map<String, TableMeta> result = new LinkedHashMap<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, testSchema);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString(1).toLowerCase(),
                            new TableMeta(rs.getString(2), rs.getString(3)));
                }
            }
        }
        return result;
    }

    private List<String> loadColumns(Connection conn, String tableName) throws SQLException {
        String sql = "SELECT COLUMN_NAME FROM INFORMATION_SCHEMA.COLUMNS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ?";
        List<String> cols = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, testSchema);
            ps.setString(2, tableName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    cols.add(rs.getString(1).toLowerCase());
                }
            }
        }
        return cols;
    }

    private void assertIndexColumns(Connection conn, String tableName, String indexName,
                                    boolean unique, List<String> expectedCols) throws SQLException {
        String sql = "SELECT COLUMN_NAME, NON_UNIQUE FROM INFORMATION_SCHEMA.STATISTICS "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND INDEX_NAME = ? ORDER BY SEQ_IN_INDEX";
        List<String> actualCols = new ArrayList<>();
        Boolean actualUnique = null;
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, testSchema);
            ps.setString(2, tableName);
            ps.setString(3, indexName);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    actualCols.add(rs.getString(1).toLowerCase());
                    actualUnique = (rs.getInt(2) == 0);
                }
            }
        }
        assertThat(actualCols)
                .as("index %s on %s", indexName, tableName)
                .containsExactlyElementsOf(expectedCols);
        assertThat(actualUnique)
                .as("uniqueness of index %s on %s", indexName, tableName)
                .isEqualTo(unique);
    }

    private boolean hasForeignKey(Connection conn, String tableName, String constraintName,
                                  String columnName, String refTable, String refColumn) throws SQLException {
        String sql = "SELECT COUNT(*) FROM INFORMATION_SCHEMA.KEY_COLUMN_USAGE "
                + "WHERE TABLE_SCHEMA = ? AND TABLE_NAME = ? AND CONSTRAINT_NAME = ? "
                + "AND COLUMN_NAME = ? AND REFERENCED_TABLE_NAME = ? AND REFERENCED_COLUMN_NAME = ?";
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, testSchema);
            ps.setString(2, tableName);
            ps.setString(3, constraintName);
            ps.setString(4, columnName);
            ps.setString(5, refTable);
            ps.setString(6, refColumn);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1) == 1L;
            }
        }
    }

    private static long queryLong(Connection conn, String sql) throws SQLException {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            rs.next();
            return rs.getLong(1);
        }
    }

    private static String queryString(Connection conn, String sql, String param) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, param);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getString(1);
            }
        }
    }

    private static String resolveSetting(String sysProp, String envVar) {
        String v = System.getProperty(sysProp);
        if (v != null && !v.isBlank()) {
            return v;
        }
        return System.getenv(envVar);
    }

    private static String resolveSetting(String sysProp, String envVar, String defaultValue) {
        String v = resolveSetting(sysProp, envVar);
        return (v != null && !v.isBlank()) ? v : defaultValue;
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

    private static String replaceDatabaseName(String jdbcUrl, String newDb) {
        int queryIdx = jdbcUrl.indexOf('?');
        String base = queryIdx >= 0 ? jdbcUrl.substring(0, queryIdx) : jdbcUrl;
        String query = queryIdx >= 0 ? jdbcUrl.substring(queryIdx) : "";
        int lastSlash = base.lastIndexOf('/');
        return base.substring(0, lastSlash + 1) + newDb + query;
    }

    private record TableMeta(String engine, String collation) {
    }
}

