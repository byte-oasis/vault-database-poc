package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.time.Duration;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Holds the current credentials of one static role and re-reads them from Vault on demand.
 * Thread-safe. The password is never logged.
 */
public class StaticCredentialStore {

    private static final Logger log = LoggerFactory.getLogger(StaticCredentialStore.class);

    private final CredentialFetcher fetcher;
    private final Duration minRereadInterval;
    private final Clock clock;
    private final VaultDbCredentialsStatus status;
    private volatile StaticCredentials current;

    public StaticCredentialStore(CredentialFetcher fetcher, Duration minRereadInterval, Clock clock,
                                 VaultDbCredentialsStatus status) {
        this.fetcher = fetcher;
        this.minRereadInterval = minRereadInterval;
        this.clock = clock;
        this.status = status;
    }

    /** The credentials to use now; reads Vault on first use. */
    public StaticCredentials current() {
        StaticCredentials c = current;
        if (c == null) {
            synchronized (this) {
                if (current == null) {
                    current = fetch(false);
                    log.info("Read database credentials from Vault (user={})", current.username());
                }
                c = current;
            }
        }
        return c;
    }

    /**
     * Re-reads Vault unconditionally (the scheduled path).
     *
     * @return true if the username or password changed
     */
    public synchronized boolean refresh() {
        StaticCredentials previous = current;
        StaticCredentials fresh = fetchFromVault();
        boolean changed = previous != null && !fresh.sameSecretAs(previous);
        current = fresh;
        status.recordRead(fresh, changed);
        if (changed) {
            log.info("Picked up rotated database credentials from Vault (user={})", fresh.username());
        }
        return changed;
    }

    /**
     * Called after the database refused {@code used}. Re-reads Vault at most once per
     * {@code minRereadInterval}, so a wrong password can't flood Vault or the database.
     *
     * @return true if credentials different from {@code used} are now available
     */
    public synchronized boolean refreshAfterAuthFailure(StaticCredentials used) {
        StaticCredentials c = current;
        if (c != null && !c.sameSecretAs(used)) {
            return true; // another thread already picked up newer credentials
        }
        if (c != null && Duration.between(c.fetchedAt(), clock.instant()).compareTo(minRereadInterval) < 0) {
            log.debug("Not re-reading Vault: last read was less than {} ago", minRereadInterval);
            return false;
        }
        refresh();
        return !current.sameSecretAs(used);
    }

    private StaticCredentials fetch(boolean rotated) {
        StaticCredentials fresh = fetchFromVault();
        status.recordRead(fresh, rotated);
        return fresh;
    }

    private StaticCredentials fetchFromVault() {
        try {
            return fetcher.fetch();
        }
        catch (RuntimeException ex) {
            status.recordReadFailure(clock.instant(), ex);
            throw ex;
        }
    }
}
