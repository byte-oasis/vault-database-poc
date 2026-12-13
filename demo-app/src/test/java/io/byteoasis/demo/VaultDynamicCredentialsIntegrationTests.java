package io.byteoasis.demo;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;

import javax.sql.DataSource;

import io.byteoasis.vault.dbcredentials.DbCredentialManager;
import io.byteoasis.vault.dbcredentials.DbCredentials;
import io.byteoasis.vault.dbcredentials.VaultDbCredentialsHealthIndicator;
import io.byteoasis.vault.dbcredentials.VaultDbCredentialsStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end with TOKEN auth against real Vault and PostgreSQL in Docker. Leases last 30 s and at most 75 s,
 * so the whole life of one set of credentials (issue, renewals, rotation before max TTL, old user dropped by
 * Vault) fits in about a minute and a half.
 */
@SpringBootTest(properties = {
        "vault.db-credentials.role=" + LocalInfrastructure.ROLE,
        "vault.db-credentials.rotate-before=10s",
        "vault.db-credentials.retry-interval=2s",
        "vault.db-credentials.min-rotate-interval=1s" })
@EnabledIf("dockerAvailable")
class VaultDynamicCredentialsIntegrationTests {

    @Autowired
    DataSource dataSource;

    @Autowired
    DbCredentialManager credentials;

    @Autowired
    VaultDbCredentialsStatus status;

    @Autowired
    VaultDbCredentialsHealthIndicator health;

    static boolean dockerAvailable() {
        return LocalInfrastructure.dockerAvailable();
    }

    @BeforeAll
    static void startInfrastructure() throws Exception {
        LocalInfrastructure.start();
        System.setProperty("spring.cloud.vault.uri", LocalInfrastructure.vaultAddr());
        System.setProperty("spring.cloud.vault.token", "root");
        System.setProperty("spring.datasource.url", LocalInfrastructure.jdbcUrl());
    }

    @AfterAll
    static void clearProperties() {
        System.clearProperty("spring.cloud.vault.uri");
        System.clearProperty("spring.cloud.vault.token");
        System.clearProperty("spring.datasource.url");
    }

    @Test
    void connectsAsADynamicUserAndFlagsTheRootToken() throws Exception {
        String user = currentUser();
        assertThat(user).startsWith("v-").isEqualTo(credentials.current().username());
        assertThat(isMemberOfAppRw(user)).isTrue();
        assertThat(status.selfCheckWarnings()).singleElement().asString().contains("never expires");
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);
    }

    @Test
    void renewsThenRotatesBeforeMaxTtlAndTheOldUserDisappears() throws Exception {
        DbCredentials first = credentials.current();
        String oldUser = currentUser();
        long renewalsBefore = status.renewals();
        long rotationsBefore = status.rotations();

        waitUntil(Duration.ofSeconds(100), () -> status.rotations() > rotationsBefore);
        assertThat(status.renewals()).as("renewed before rotating").isGreaterThan(renewalsBefore);
        String newUser = currentUser();
        assertThat(newUser).isNotEqualTo(oldUser).isEqualTo(credentials.current().username());
        assertThat(first.remaining(java.time.Instant.now())).as("old user still valid when replaced").isPositive();

        // The pool retires the old user's connections right away ...
        waitUntil(Duration.ofSeconds(15), () -> sessionsOf(oldUser) == 0);
        // ... and Vault drops the old user when its lease ends.
        waitUntil(Duration.ofSeconds(40), () -> !roleExists(oldUser));
        assertThat(currentUser()).isEqualTo(newUser);
    }

    @Test
    void recoversWhenTheLeaseIsRevokedEarly() throws Exception {
        DbCredentials before = credentials.current();
        currentUser();
        long retriesBefore = status.authFailureRetries();
        Thread.sleep(1_100); // past min-rotate-interval

        LocalInfrastructure.revokeLease(before.leaseId()); // Vault terminates the sessions and drops the user
        waitUntil(Duration.ofSeconds(10), () -> !roleExists(before.username()));

        String user = currentUser(); // dead pooled connection discarded, new one refused once, retried
        assertThat(user).isNotEqualTo(before.username());
        assertThat(status.authFailureRetries()).isGreaterThan(retriesBefore);
    }

    private String currentUser() throws Exception {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select current_user")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static long sessionsOf(String user) throws Exception {
        return count("select count(*) from pg_stat_activity where usename = ?", user);
    }

    private static boolean roleExists(String user) throws Exception {
        return count("select count(*) from pg_roles where rolname = ?", user) > 0;
    }

    private static boolean isMemberOfAppRw(String user) throws Exception {
        return count("select count(*) from pg_auth_members m join pg_roles g on g.oid = m.roleid "
                + "join pg_roles u on u.oid = m.member where g.rolname = 'app_rw' and u.rolname = ?", user) > 0;
    }

    private static long count(String sql, String arg) throws Exception {
        try (Connection c = LocalInfrastructure.admin(); PreparedStatement ps = c.prepareStatement(sql)) {
            ps.setString(1, arg);
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    interface Check {
        boolean test() throws Exception;
    }

    static void waitUntil(Duration timeout, Check condition) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (!condition.test()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("Condition not met within " + timeout);
            }
            Thread.sleep(250);
        }
    }
}
