package io.byteoasis.vault.dbcredentials;

import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Properties;
import java.util.function.Supplier;
import java.util.logging.Logger;

import javax.sql.DataSource;

import org.slf4j.LoggerFactory;

/**
 * The DataSource Hikari uses to open each new physical connection. Every connection is opened with
 * the credentials currently held by the {@link StaticCredentialStore}, so the pool never holds a
 * stale password. If the database refuses them (SQLState class 28), Vault is re-read and the
 * connection is attempted once more. Existing pooled connections are not affected by a rotation.
 */
public class VaultCredentialDataSource implements DataSource {

    private static final org.slf4j.Logger log = LoggerFactory.getLogger(VaultCredentialDataSource.class);

    private final String jdbcUrl;
    private final String driverClassName;
    private final Properties baseProperties = new Properties();
    private final Supplier<StaticCredentialStore> store;
    private final VaultDbCredentialsStatus status;
    private volatile Driver driver;
    private volatile PrintWriter logWriter;
    private volatile int loginTimeoutSeconds;

    public VaultCredentialDataSource(String jdbcUrl, String driverClassName, Properties dataSourceProperties,
                                     Supplier<StaticCredentialStore> store, VaultDbCredentialsStatus status) {
        this.jdbcUrl = jdbcUrl;
        this.driverClassName = driverClassName;
        if (dataSourceProperties != null) {
            this.baseProperties.putAll(dataSourceProperties);
        }
        this.store = store;
        this.status = status;
    }

    @Override
    public Connection getConnection() throws SQLException {
        StaticCredentialStore credentialStore = store.get();
        StaticCredentials used = credentialStore.current();
        try {
            return connect(used);
        }
        catch (SQLException ex) {
            if (!isAuthenticationFailure(ex)) {
                throw ex;
            }
            boolean newer;
            try {
                newer = credentialStore.refreshAfterAuthFailure(used);
            }
            catch (RuntimeException vaultFailure) {
                ex.addSuppressed(vaultFailure);
                throw ex;
            }
            if (!newer) {
                throw ex;
            }
            log.warn("Database refused the credentials (SQLState {}); retrying once with credentials re-read from Vault",
                    ex.getSQLState());
            status.recordAuthFailureRetry();
            return connect(credentialStore.current());
        }
    }

    /** Credentials always come from Vault; the arguments are ignored. */
    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        return getConnection();
    }

    private Connection connect(StaticCredentials credentials) throws SQLException {
        Properties props = new Properties();
        props.putAll(baseProperties);
        props.setProperty("user", credentials.username());
        props.setProperty("password", credentials.password());
        Connection connection = driver().connect(jdbcUrl, props);
        if (connection == null) {
            throw new SQLException("No JDBC driver accepts the URL " + jdbcUrl);
        }
        return connection;
    }

    private Driver driver() throws SQLException {
        Driver d = driver;
        if (d == null) {
            if (driverClassName != null && !driverClassName.isBlank()) {
                try {
                    Class.forName(driverClassName, true, Thread.currentThread().getContextClassLoader());
                }
                catch (ClassNotFoundException ex) {
                    throw new SQLException("JDBC driver class not found: " + driverClassName, ex);
                }
            }
            d = DriverManager.getDriver(jdbcUrl);
            driver = d;
        }
        return d;
    }

    /** True for SQLState class 28 (invalid authorization), e.g. PostgreSQL 28P01, anywhere in the cause chain. */
    static boolean isAuthenticationFailure(Throwable ex) {
        for (Throwable t = ex; t != null; t = (t.getCause() == t) ? null : t.getCause()) {
            if (t instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("28")) {
                return true;
            }
        }
        return false;
    }

    @Override
    public PrintWriter getLogWriter() {
        return logWriter;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        this.logWriter = out;
    }

    @Override
    public void setLoginTimeout(int seconds) {
        this.loginTimeoutSeconds = seconds;
    }

    @Override
    public int getLoginTimeout() {
        return loginTimeoutSeconds;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Not a wrapper for " + iface.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface.isInstance(this);
    }
}
