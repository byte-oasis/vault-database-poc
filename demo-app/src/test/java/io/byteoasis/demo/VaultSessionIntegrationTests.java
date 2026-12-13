package io.byteoasis.demo;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import javax.sql.DataSource;

import io.byteoasis.vault.dbcredentials.VaultDbCredentialsHealthIndicator;
import io.byteoasis.vault.dbcredentials.VaultDbCredentialsStatus;
import io.byteoasis.vault.dbcredentials.VaultDbCredentialsStatus.TokenState;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.vault.authentication.LifecycleAwareSessionManager;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.support.VaultToken;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end with AppRole auth and a periodic token: the startup self-check passes (and would stop the
 * app if it didn't), and a token renewal that hits a Vault outage keeps the token instead of dropping it,
 * so the database credentials (whose leases belong to that token) are kept too.
 */
@SpringBootTest(properties = {
        "vault.db-credentials.role=" + LocalInfrastructure.LONG_ROLE,
        "spring.cloud.vault.authentication=APPROLE",
        "spring.cloud.vault.token=",
        // the demo role issues tokens with a 1h period: renew every 10 minutes, re-login below 55 minutes
        "spring.cloud.vault.session.lifecycle.refresh-before-expiry=50m",
        "spring.cloud.vault.session.lifecycle.expiry-threshold=55m",
        "spring.cloud.vault.read-timeout=2000",
        "spring.cloud.vault.connection-timeout=2000",
        "vault.db-credentials.self-check.fail-on-warning=true" })
@EnabledIf("dockerAvailable")
class VaultSessionIntegrationTests {

    @Autowired
    SessionManager sessionManager;

    @Autowired
    VaultDbCredentialsStatus status;

    @Autowired
    VaultDbCredentialsHealthIndicator health;

    @Autowired
    MeterRegistry meters;

    @Autowired
    DataSource dataSource;

    static boolean dockerAvailable() {
        return LocalInfrastructure.dockerAvailable();
    }

    @BeforeAll
    static void startInfrastructure() throws Exception {
        LocalInfrastructure.start();
        System.setProperty("spring.cloud.vault.uri", LocalInfrastructure.vaultAddr());
        System.setProperty("spring.datasource.url", LocalInfrastructure.jdbcUrl());
        System.setProperty("VAULT_ROLE_ID", LocalInfrastructure.roleId());
        System.setProperty("VAULT_SECRET_ID", LocalInfrastructure.newSecretId());
    }

    @AfterAll
    static void clearProperties() {
        System.clearProperty("spring.cloud.vault.uri");
        System.clearProperty("spring.datasource.url");
        System.clearProperty("VAULT_ROLE_ID");
        System.clearProperty("VAULT_SECRET_ID");
    }

    @Test
    void selfCheckPassesForAPeriodicToken() throws Exception {
        assertThat(status.selfCheckDone()).isTrue();
        assertThat(status.selfCheckWarnings()).isEmpty();
        assertThat(status.tokenState()).isEqualTo(TokenState.ACTIVE);
        assertThat(currentUser()).startsWith("v-");
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);
        assertThat(meters.find("vault.db.credentials.issued").functionCounter()).isNotNull();
    }

    @Test
    void renewalDuringAnOutageKeepsTheToken() {
        assertThat(sessionManager).isInstanceOf(LifecycleAwareSessionManager.class);
        LifecycleAwareSessionManager manager = (LifecycleAwareSessionManager) sessionManager;
        VaultToken before = manager.getSessionToken();
        long loginsBefore = status.tokenLogins();
        long failuresBefore = status.tokenRenewalFailures();
        long dbIssuesBefore = status.issued();

        LocalInfrastructure.pauseVault();
        boolean renewed;
        try {
            renewed = manager.renewToken(); // times out after spring.cloud.vault.read-timeout
        }
        finally {
            LocalInfrastructure.unpauseVault();
        }

        assertThat(renewed).isFalse();
        assertThat(status.tokenRenewalFailures()).isEqualTo(failuresBefore + 1);
        assertThat(status.tokenState()).isEqualTo(TokenState.RENEWAL_FAILED);

        // Same token, no new login: with Spring Vault's default (dropOnError) this would be a new token.
        VaultToken after = manager.getSessionToken();
        assertThat(after.getToken()).isEqualTo(before.getToken());
        assertThat(status.tokenLogins()).isEqualTo(loginsBefore);
        // and so no new database user either: leases belong to the token, which was kept
        assertThat(status.issued()).isEqualTo(dbIssuesBefore);

        // Vault is back: the next renewal succeeds with the same token.
        assertThat(manager.renewToken()).isTrue();
        assertThat(status.tokenState()).isEqualTo(TokenState.ACTIVE);
        assertThat(manager.getSessionToken().getToken()).isEqualTo(before.getToken());
    }

    private String currentUser() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select current_user")) {
            rs.next();
            return rs.getString(1);
        }
    }
}
