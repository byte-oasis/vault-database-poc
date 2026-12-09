package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;

/**
 * Re-reads the static role just after each scheduled rotation, using the ttl Vault reports, so new
 * connections never try an old password. Also checks at least every {@code maxCheckInterval}.
 */
public class CredentialRefreshScheduler implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(CredentialRefreshScheduler.class);

    private final StaticCredentialStore store;
    private final VaultDbCredentialsProperties properties;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread thread = new Thread(r, "vault-db-credentials-refresh");
        thread.setDaemon(true);
        return thread;
    });

    public CredentialRefreshScheduler(StaticCredentialStore store, VaultDbCredentialsProperties properties) {
        this.store = store;
        this.properties = properties;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        schedule(Duration.ZERO);
    }

    private void schedule(Duration delay) {
        if (!executor.isShutdown()) {
            executor.schedule(this::run, delay.toMillis(), TimeUnit.MILLISECONDS);
        }
    }

    private void run() {
        Duration next = properties.retryInterval();
        try {
            store.refresh();
            next = nextDelay(store.current().ttl(), properties);
            log.debug("Next Vault static-role check in {}", next);
        }
        catch (RuntimeException ex) {
            log.warn("Could not re-read database credentials from Vault; retrying in {}", next, ex);
        }
        finally {
            schedule(next);
        }
    }

    /** ttl + readAfterRotation, capped at maxCheckInterval. */
    static Duration nextDelay(Duration ttl, VaultDbCredentialsProperties properties) {
        Duration delay = (ttl.isNegative() ? Duration.ZERO : ttl).plus(properties.readAfterRotation());
        return (delay.compareTo(properties.maxCheckInterval()) > 0) ? properties.maxCheckInterval() : delay;
    }

    @Override
    public void destroy() {
        executor.shutdownNow();
    }
}
