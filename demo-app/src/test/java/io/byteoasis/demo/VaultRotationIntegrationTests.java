package io.byteoasis.demo;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.BooleanSupplier;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import io.byteoasis.vault.dbcredentials.StaticCredentialStore;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.testcontainers.DockerClientFactory;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.vault.core.VaultOperations;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * End-to-end: real Vault and PostgreSQL in Docker. Proves the app keeps opening connections after
 * (1) a scheduled rotation and (2) a forced rotation, with no restart.
 */
@SpringBootTest(properties = "vault.db-credentials.min-reread-interval=1s")
@EnabledIf("dockerAvailable")
class VaultRotationIntegrationTests {

    @Autowired
    DataSource dataSource;

    @Autowired
    StaticCredentialStore store;

    @Autowired
    VaultOperations vault;

    static boolean dockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        }
        catch (Throwable ex) {
            return false;
        }
    }

    @BeforeAll
    static void startInfrastructure() throws Exception {
        LocalInfrastructure.start();
    }

    @AfterAll
    static void stopInfrastructure() {
        LocalInfrastructure.stop();
    }

    @Test
    void followsScheduledRotation() throws Exception {
        assertThat(currentUser()).isEqualTo("app_user");
        String before = vaultPassword();

        waitUntil(Duration.ofSeconds(60), () -> !vaultPassword().equals(before));
        String after = vaultPassword();

        // The scheduler re-reads ttl + 2 s after the previous read.
        waitUntil(Duration.ofSeconds(30), () -> after.equals(store.current().password()));

        evictPooledConnections();
        assertThat(currentUser()).isEqualTo("app_user");
    }

    @Test
    void recoversFromForcedRotation() throws Exception {
        assertThat(currentUser()).isEqualTo("app_user");
        Thread.sleep(1_100); // let min-reread-interval (1 s) pass since the last read

        vault.write("database/rotate-role/" + LocalInfrastructure.ROLE, Map.of());
        evictPooledConnections();

        // The first new connection is refused, Vault is re-read, and the retry succeeds.
        assertThat(currentUser()).isEqualTo("app_user");
        assertThat(store.current().password()).isEqualTo(vaultPassword());
    }

    private String currentUser() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select current_user")) {
            rs.next();
            return rs.getString(1);
        }
    }

    private void evictPooledConnections() throws SQLException {
        dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean().softEvictConnections();
    }

    private String vaultPassword() {
        return (String) vault.read("database/static-creds/" + LocalInfrastructure.ROLE).getData().get("password");
    }

    private static void waitUntil(Duration timeout, BooleanSupplier condition) throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (!condition.getAsBoolean()) {
            if (Instant.now().isAfter(deadline)) {
                throw new AssertionError("Condition not met within " + timeout);
            }
            Thread.sleep(500);
        }
    }
}
