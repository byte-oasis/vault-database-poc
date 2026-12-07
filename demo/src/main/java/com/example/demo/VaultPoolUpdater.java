package com.example.demo;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

/** Pushes credentials into Hikari, and can re-read static credentials from Vault on demand. */
@Component
@Profile("vault")
class VaultPoolUpdater {

    private static final Logger log = LoggerFactory.getLogger(VaultPoolUpdater.class);
    private static final long MIN_INTERVAL_NANOS = TimeUnit.SECONDS.toNanos(10);

    private final ObjectProvider<DataSource> dataSource;
    private final VaultOperations vault;
    private final String backend;
    private final String role;
    private final boolean staticRole;
    private final AtomicLong lastRefreshNanos = new AtomicLong(0);

    VaultPoolUpdater(ObjectProvider<DataSource> dataSource,
                     VaultOperations vault,
                     @Value("${spring.cloud.vault.database.backend:database}") String backend,
                     @Value("${spring.cloud.vault.database.role}") String role,
                     @Value("${spring.cloud.vault.database.static-role:false}") boolean staticRole) {
        this.dataSource = dataSource;
        this.vault = vault;
        this.backend = backend;
        this.role = role;
        this.staticRole = staticRole;
    }

    /** Apply new credentials to the pool and retire old connections. Never logs the password. */
    void apply(Map<String, Object> secrets) {
        DataSource ds = dataSource.getIfAvailable();
        if (ds == null || secrets == null) {
            return; // initial secret arrives via properties before the pool exists
        }
        try {
            HikariDataSource hikari = ds.unwrap(HikariDataSource.class);
            hikari.getHikariConfigMXBean().setUsername((String) secrets.get("username"));
            hikari.getHikariConfigMXBean().setPassword((String) secrets.get("password"));
            if (hikari.getHikariPoolMXBean() != null) {
                hikari.getHikariPoolMXBean().softEvictConnections();
            }
            log.info("Applied Vault DB credentials to pool (user={})", secrets.get("username"));
        } catch (Exception e) {
            log.error("Failed to apply Vault credentials to the pool", e);
        }
    }

    /**
     * Re-read the current static credentials. Used after an authentication failure.
     * Returns true if new credentials were applied. Rate limited to avoid hammering Vault.
     * Not done for dynamic roles: reading creds/ again would create another account.
     */
    boolean refreshFromVault() {
        if (!staticRole) {
            return false;
        }
        long now = System.nanoTime();
        long last = lastRefreshNanos.get();
        if ((last != 0 && now - last < MIN_INTERVAL_NANOS) || !lastRefreshNanos.compareAndSet(last, now)) {
            log.debug("Skipping Vault re-read (rate limited)");
            return false;
        }
        try {
            VaultResponse response = vault.read(backend + "/static-creds/" + role);
            if (response == null || response.getData() == null) {
                log.warn("Vault returned no data for {}/static-creds/{}", backend, role);
                return false;
            }
            apply(response.getData());
            return true;
        } catch (Exception e) {
            log.error("Re-read from Vault failed", e);
            return false;
        }
    }
}
