package com.example.demo;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;
import org.springframework.vault.core.lease.SecretLeaseContainer;
import org.springframework.vault.core.lease.event.SecretLeaseCreatedEvent;
import org.springframework.vault.core.lease.event.SecretLeaseEvent;

/**
 * DYNAMIC roles only. Listens to Spring Vault lease events and applies new credentials to Hikari.
 * Static roles have no lease, so no event fires after a rotation: StaticDbCredentialRefresher
 * handles those. Spring Cloud Vault does not update Hikari itself.
 * Every event is logged (class and path only, never secret values) so you can see which events
 * your version publishes and when.
 */
@Component
@Profile("vault")
@ConditionalOnProperty(name = "spring.cloud.vault.database.static-role", havingValue = "false", matchIfMissing = true)
class VaultCredentialRefresher {

    private static final Logger log = LoggerFactory.getLogger(VaultCredentialRefresher.class);

    private final SecretLeaseContainer leaseContainer;
    private final VaultPoolUpdater poolUpdater;
    private final String backend;

    VaultCredentialRefresher(SecretLeaseContainer leaseContainer,
                             VaultPoolUpdater poolUpdater,
                             @Value("${spring.cloud.vault.database.backend:database}") String backend) {
        this.leaseContainer = leaseContainer;
        this.poolUpdater = poolUpdater;
        this.backend = backend;
    }

    @PostConstruct
    void register() {
        leaseContainer.addLeaseListener(this::onLeaseEvent);
        leaseContainer.addErrorListener((event, ex) ->
            log.error("Vault lease error: event={} path={} cause={}",
                event.getClass().getSimpleName(), event.getSource().getPath(), ex.toString()));
    }

    private void onLeaseEvent(SecretLeaseEvent event) {
        String path = event.getSource().getPath();
        // Observation point for the DEV test: which event, for which path, at what time
        log.info("Vault lease event: {} path={} mode={}",
            event.getClass().getSimpleName(), path, event.getSource().getMode());

        if (!path.startsWith(backend + "/")) {
            return; // not a DB secret
        }
        // A new secret (first read, rotation, or replacement lease). If your version also
        // publishes a dedicated "rotated" event, handle it here too.
        if (event instanceof SecretLeaseCreatedEvent created) {
            poolUpdater.apply(created.getSecrets());
        }
    }
}
