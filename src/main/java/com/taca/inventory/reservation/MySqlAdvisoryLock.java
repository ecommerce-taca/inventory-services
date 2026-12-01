package com.taca.inventory.reservation;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Objects;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class MySqlAdvisoryLock {

    private static final Logger log = LoggerFactory.getLogger(MySqlAdvisoryLock.class);
    private static final String GET_LOCK_SQL = "SELECT GET_LOCK(?, ?)";
    private static final String RELEASE_LOCK_SQL = "SELECT RELEASE_LOCK(?)";

    private final DataSource dataSource;

    public MySqlAdvisoryLock(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource must not be null");
    }

    public <T> T withAdvisoryLock(
            String lockName,
            int timeoutSeconds,
            Supplier<T> action,
            Supplier<T> onLockBusy
    ) {
        Objects.requireNonNull(lockName, "lockName must not be null");
        Objects.requireNonNull(action, "action must not be null");
        Objects.requireNonNull(onLockBusy, "onLockBusy must not be null");

        Connection conn = null;
        boolean acquired = false;
        try {
            conn = dataSource.getConnection();
            if (!conn.getAutoCommit()) {
                conn.setAutoCommit(true);
            }

            try (PreparedStatement ps = conn.prepareStatement(GET_LOCK_SQL)) {
                ps.setString(1, lockName);
                ps.setInt(2, timeoutSeconds);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next() && rs.getObject(1) != null && rs.getInt(1) == 1) {
                        acquired = true;
                    }
                }
            }

            if (acquired) {
                return action.get();
            }
            return onLockBusy.get();
        } catch (SQLException ex) {
            throw new IllegalStateException("Failed to execute MySQL advisory lock: " + lockName, ex);
        } finally {
            if (conn != null) {
                if (acquired) {
                    releaseQuietly(conn, lockName);
                }
                closeQuietly(conn);
            }
        }
    }

    private static void releaseQuietly(Connection conn, String lockName) {
        try (PreparedStatement ps = conn.prepareStatement(RELEASE_LOCK_SQL)) {
            ps.setString(1, lockName);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
            }
        } catch (SQLException ex) {
            log.warn("Failed to release MySQL advisory lock '{}'", lockName, ex);
        }
    }

    private static void closeQuietly(Connection conn) {
        try {
            conn.close();
        } catch (SQLException ex) {
            log.warn("Failed to close advisory lock connection", ex);
        }
    }
}