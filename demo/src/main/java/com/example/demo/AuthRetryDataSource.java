package com.example.demo;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.datasource.DelegatingDataSource;

/**
 * If getConnection() fails with a PostgreSQL authentication error (SQLState class 28), re-read the
 * credentials from Vault, update the pool, and retry once. Hikari reports a failed connect as a
 * timeout whose cause chain holds the original error, so the whole chain is checked.
 * Note: the failing call waits for Hikari's connection-timeout before this logic runs.
 */
class AuthRetryDataSource extends DelegatingDataSource implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(AuthRetryDataSource.class);

    private final ObjectProvider<VaultPoolUpdater> updater;

    AuthRetryDataSource(DataSource target, ObjectProvider<VaultPoolUpdater> updater) {
        super(target);
        this.updater = updater;
    }

    @Override
    public Connection getConnection() throws SQLException {
        try {
            return super.getConnection();
        } catch (SQLException e) {
            if (isAuthFailure(e)) {
                VaultPoolUpdater u = updater.getIfAvailable();
                if (u != null && u.refreshFromVault()) {
                    log.warn("DB authentication failed; retrying once with credentials re-read from Vault");
                    return super.getConnection();
                }
            }
            throw e;
        }
    }

    private static boolean isAuthFailure(Throwable t) {
        for (int depth = 0; t != null && depth < 10; depth++, t = t.getCause()) {
            if (t instanceof SQLException s && s.getSQLState() != null && s.getSQLState().startsWith("28")) {
                return true; // 28P01 invalid_password, 28000 invalid_authorization_specification
            }
        }
        return false;
    }

    /** Lets Spring close the wrapped Hikari pool on shutdown (destroy method is inferred as "close"). */
    @Override
    public void close() throws Exception {
        if (getTargetDataSource() instanceof AutoCloseable c) {
            c.close();
        }
    }
}
