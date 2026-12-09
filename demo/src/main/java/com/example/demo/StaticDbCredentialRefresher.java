package com.example.demo;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.annotation.Profile;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

/**
 * Keeps the Hikari pool in step with a Vault database STATIC role.
 *
 * Spring Cloud Vault reads static-creds once at startup and copies them into spring.datasource.*.
 * A static-creds response carries no renewable lease, so the lease lifecycle (min-renewal,
 * expiry-threshold) never re-reads it and no lease event fires after a rotation. This component
 * re-reads static-creds just after each rotation, using the "ttl" Vault returns (seconds until the
 * next rotation), and pushes changed credentials into Hikari.
 *
 * The auth-failure retry in AuthRetryDataSource covers the seconds between Vault rotating and this
 * re-read, and forced rotations that happen before the ttl runs out.
 */
@Component
@Profile("vault")
@ConditionalOnProperty(name = "spring.cloud.vault.database.static-role", havingValue = "true")
class StaticDbCredentialRefresher {

    private static final Logger log = LoggerFactory.getLogger(StaticDbCredentialRefresher.class);

    private static final Duration AFTER_ROTATION = Duration.ofSeconds(5);  // read just after Vault rotates
    private static final Duration MAX_WAIT = Duration.ofHours(1);          // safety net: re-check at least hourly
    private static final Duration ON_ERROR = Duration.ofSeconds(30);

    private final VaultOperations vault;
    private final ObjectProvider<DataSource> dataSource;
    private final VaultPoolUpdater poolUpdater;
    private final String path;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "vault-static-creds-refresh");
        t.setDaemon(true);
        return t;
    });

    StaticDbCredentialRefresher(VaultOperations vault,
                                ObjectProvider<DataSource> dataSource,
                                VaultPoolUpdater poolUpdater,
                                @Value("${spring.cloud.vault.database.backend:database}") String backend,
                                @Value("${spring.cloud.vault.database.role}") String role) {
        this.vault = vault;
        this.dataSource = dataSource;
        this.poolUpdater = poolUpdater;
        this.path = backend + "/static-creds/" + role;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        schedule(Duration.ZERO);
    }

    private void schedule(Duration delay) {
        if (!scheduler.isShutdown()) {
            scheduler.schedule(this::refresh, delay.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    private void refresh() {
        Duration next = ON_ERROR;
        try {
            VaultResponse response = vault.read(path);
            Map<String, Object> data = response == null ? null : response.getData();
            if (data == null) {
                log.warn("Vault returned no data for {}", path);
                return;
            }
            String username = (String) data.get("username");
            String password = (String) data.get("password");
            long ttlSeconds = data.get("ttl") instanceof Number n ? n.longValue() : 0L;

            DataSource ds = dataSource.getIfAvailable();
            if (ds != null) {
                HikariDataSource hikari = ds.unwrap(HikariDataSource.class);
                if (!password.equals(hikari.getPassword()) || !username.equals(hikari.getUsername())) {
                    poolUpdater.apply(data);   // sets username/password, soft-evicts; never logs the password
                    log.info("Rotated DB credentials picked up from {}", path);
                }
            }

            Duration untilRotation = Duration.ofSeconds(Math.max(ttlSeconds, 0)).plus(AFTER_ROTATION);
            next = untilRotation.compareTo(MAX_WAIT) > 0 ? MAX_WAIT : untilRotation;
            log.debug("Next static-creds check in {}", next);
        } catch (Exception e) {
            log.error("Could not refresh DB credentials from {}; retrying in {}", path, ON_ERROR, e);
        } finally {
            schedule(next);
        }
    }

    @PreDestroy
    void stop() {
        scheduler.shutdownNow();
    }
}
