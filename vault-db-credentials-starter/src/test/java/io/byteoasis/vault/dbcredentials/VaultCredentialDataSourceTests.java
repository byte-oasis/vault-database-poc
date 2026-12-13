package io.byteoasis.vault.dbcredentials;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

class VaultCredentialDataSourceTests {

    private static final String URL = "jdbc:fakevault:test";

    /** The password the "database" currently accepts. */
    private final AtomicReference<String> dbPassword = new AtomicReference<>("p1");
    /** The password Vault would issue next. */
    private final AtomicReference<String> vaultPassword = new AtomicReference<>("p1");
    private final AtomicInteger vaultIssues = new AtomicInteger(1);
    private final AtomicInteger connectAttempts = new AtomicInteger();
    private final AtomicReference<String> failWithState = new AtomicReference<>();
    private final MutableClock clock = new MutableClock();

    private final VaultDbCredentialsStatus status = new VaultDbCredentialsStatus();

    /** Hands out credentials; after a refused login it issues new ones if Vault has a different password. */
    private final CredentialSource source = new CredentialSource() {
        private DbCredentials current = creds("p1");

        @Override
        public DbCredentials current() {
            return current;
        }

        @Override
        public boolean replaceAfterAuthFailure(DbCredentials used) {
            if (vaultPassword.get().equals(used.password())) {
                return false;
            }
            vaultIssues.incrementAndGet();
            current = creds(vaultPassword.get());
            return true;
        }
    };

    private final VaultCredentialDataSource dataSource = new VaultCredentialDataSource(URL, null, new Properties(),
            () -> source, status);

    private DbCredentials creds(String password) {
        return new DbCredentials("v-app-" + password, password, "lease-" + password, Duration.ofHours(1), true,
                clock.instant(), clock.instant(), clock.instant().plus(Duration.ofHours(1)));
    }

    private FakeDriver driver;

    @BeforeEach
    void registerDriver() throws SQLException {
        driver = new FakeDriver();
        DriverManager.registerDriver(driver);
    }

    @AfterEach
    void deregisterDriver() throws SQLException {
        DriverManager.deregisterDriver(driver);
    }

    @Test
    void connectsWithVaultCredentials() throws SQLException {
        assertThat(dataSource.getConnection()).isNotNull();
        assertThat(connectAttempts).hasValue(1);
    }

    @Test
    void revokedUserIsRecoveredWithOneRetry() throws SQLException {
        dataSource.getConnection();
        dbPassword.set("p2");          // the lease was revoked early; Vault would now issue a new user ...
        vaultPassword.set("p2");

        assertThat(dataSource.getConnection()).isNotNull();
        assertThat(connectAttempts).hasValue(3); // ok, refused, ok
        assertThat(vaultIssues).hasValue(2);
        assertThat(status.authFailureRetries()).isEqualTo(1);
    }

    @Test
    void doesNotRetryWhenNoNewCredentialsCanBeHad() {
        dbPassword.set("p2");

        assertThatExceptionOfType(SQLException.class).isThrownBy(dataSource::getConnection)
                .satisfies(ex -> assertThat(ex.getSQLState()).isEqualTo("28P01"));
        assertThat(connectAttempts).hasValue(1);
    }

    @Test
    void otherErrorsAreNotRetried() {
        failWithState.set("08001");
        assertThatExceptionOfType(SQLException.class).isThrownBy(dataSource::getConnection);
        assertThat(connectAttempts).hasValue(1);
        assertThat(vaultIssues).hasValue(1);
    }

    @Test
    void detectsAuthenticationFailureInCauseChain() {
        SQLException auth = new SQLException("password authentication failed", "28P01");
        assertThat(VaultCredentialDataSource.isAuthenticationFailure(new RuntimeException(auth))).isTrue();
        assertThat(VaultCredentialDataSource.isAuthenticationFailure(new SQLException("timeout", "08001"))).isFalse();
    }

    private final class FakeDriver implements Driver {

        @Override
        public Connection connect(String url, Properties info) throws SQLException {
            if (!acceptsURL(url)) {
                return null;
            }
            connectAttempts.incrementAndGet();
            if (failWithState.get() != null) {
                throw new SQLException("connection refused", failWithState.get());
            }
            if (!dbPassword.get().equals(info.getProperty("password"))) {
                throw new SQLException("password authentication failed for user \"app_user\"", "28P01");
            }
            return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class },
                    (proxy, method, args) -> null);
        }

        @Override
        public boolean acceptsURL(String url) {
            return url != null && url.startsWith("jdbc:fakevault:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 1;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() throws SQLFeatureNotSupportedException {
            throw new SQLFeatureNotSupportedException();
        }
    }
}
