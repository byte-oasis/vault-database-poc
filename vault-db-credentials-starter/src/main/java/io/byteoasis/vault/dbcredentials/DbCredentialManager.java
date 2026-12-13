package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns the lease of the application's dynamic database credentials.
 *
 * <p>Timing, for a lease issued with duration {@code D} (the role's {@code default_ttl}):
 * <ul>
 * <li><b>Renew</b> two thirds of the way through the current lease. Vault extends it, but never past the
 * role's {@code max_ttl}; close to that, renewals come back shorter.</li>
 * <li><b>Rotate</b> once less than {@code min(rotate-before, D/4)} is left: get new credentials (Vault creates
 * a new database user), switch new connections to them, and tell the pool to retire connections of the old
 * user. The old user keeps working until its lease ends, which gives in-flight work that long to finish.</li>
 * <li><b>Rotate at once</b> when Vault says the lease is gone (revoked, or its token was revoked), when the
 * application logged in to Vault with a new token (leases die with the token that created them), or when the
 * database refuses the current user.</li>
 * <li><b>Retry</b> every {@code retry-interval} when Vault can't be reached; the current credentials stay in
 * use until their lease actually ends.</li>
 * </ul>
 */
public class DbCredentialManager implements CredentialSource {

    private static final Logger log = LoggerFactory.getLogger(DbCredentialManager.class);

    private final DbLeaseClient client;
    private final Clock clock;
    private final VaultDbCredentialsStatus status;
    private final Duration rotateBefore;
    private final Duration retryInterval;
    private final Duration minRotateInterval;
    private final List<Consumer<DbCredentials>> onRotation;

    private volatile DbCredentials current;
    private Instant retryAt;
    private volatile boolean rotationRequested;
    private Instant lastRotation = Instant.MIN;

    private volatile ScheduledExecutorService executor;
    private ScheduledFuture<?> pending;

    public DbCredentialManager(DbLeaseClient client, Clock clock, VaultDbCredentialsStatus status,
                               Duration rotateBefore, Duration retryInterval, Duration minRotateInterval,
                               List<Consumer<DbCredentials>> onRotation) {
        this.client = client;
        this.clock = clock;
        this.status = status;
        this.rotateBefore = rotateBefore;
        this.retryInterval = retryInterval;
        this.minRotateInterval = minRotateInterval;
        this.onRotation = List.copyOf(onRotation);
    }

    // --- CredentialSource -------------------------------------------------------------------

    @Override
    public DbCredentials current() {
        DbCredentials c = current;
        if (c == null) {
            synchronized (this) {
                if (current == null) {
                    obtain(clock.instant(), false);
                }
                c = current;
            }
        }
        return c;
    }

    @Override
    public synchronized boolean replaceAfterAuthFailure(DbCredentials used) {
        DbCredentials c = current;
        if (c != null && !c.leaseId().equals(used.leaseId())) {
            return true; // already replaced by another thread or by the schedule
        }
        Instant now = clock.instant();
        if (Duration.between(lastRotation, now).compareTo(minRotateInterval) < 0) {
            log.debug("Not getting new credentials: the last ones are less than {} old", minRotateInterval);
            return false;
        }
        log.warn("The database refused user {}; getting new credentials from Vault", used.username());
        obtain(now, true);
        reschedule();
        return true;
    }

    // --- lifecycle ---------------------------------------------------------------------------

    /** Obtains the first credentials (so startup fails fast without Vault) and starts the schedule. */
    public synchronized void start() {
        current();
        if (executor == null) {
            executor = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "vault-db-credentials");
                t.setDaemon(true);
                return t;
            });
        }
        reschedule();
    }

    /** Stops the schedule and, if asked, revokes the current lease so Vault drops the user now. */
    public synchronized void stop(boolean revoke) {
        if (pending != null) {
            pending.cancel(false);
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        DbCredentials c = current;
        if (revoke && c != null) {
            try {
                client.revoke(c.leaseId());
                log.info("Revoked the database lease on shutdown (user {})", c.username());
            }
            catch (RuntimeException ex) {
                log.warn("Could not revoke the database lease on shutdown; Vault drops user {} at {}: {}",
                        c.username(), c.expiresAt(), ex.getMessage());
            }
        }
    }

    /**
     * The application logged in to Vault again: leases of the old token will be revoked with it. Called from
     * inside Spring Vault's login, so it only sets a flag and wakes the schedule (no lock, no Vault call).
     */
    public void onNewVaultLogin() {
        if (current != null) {
            log.info("New Vault login: replacing database credentials issued under the previous token");
            rotationRequested = true;
            ScheduledExecutorService e = executor;
            if (e != null) {
                try {
                    e.execute(this::reschedule);
                }
                catch (RuntimeException ignored) {
                    // shutting down
                }
            }
        }
    }

    // --- the schedule --------------------------------------------------------------------------

    /** When the next renewal, rotation or retry is due. Package-private for tests. */
    synchronized Instant nextActionAt() {
        DbCredentials c = current;
        if (c == null || rotationRequested) {
            return retryAt != null ? retryAt : clock.instant();
        }
        if (retryAt != null) {
            return retryAt;
        }
        Instant rotateAt = c.expiresAt().minus(rotationMargin(c));
        if (!c.renewable()) {
            return rotateAt;
        }
        Duration leaseLength = Duration.between(c.renewedAt(), c.expiresAt());
        Instant renewAt = c.renewedAt().plus(leaseLength.multipliedBy(2).dividedBy(3));
        return renewAt.isBefore(rotateAt) ? renewAt : rotateAt;
    }

    /** Does whatever is due now. Package-private for tests; the scheduler calls it. */
    synchronized void runDue() {
        Instant now = clock.instant();
        if (now.isBefore(nextActionAt())) {
            return;
        }
        retryAt = null;
        DbCredentials c = current;
        if (c == null || rotationRequested || !now.isBefore(c.expiresAt().minus(rotationMargin(c)))) {
            tryObtain(now, c != null);
            return;
        }
        try {
            Duration left = client.renew(c.leaseId());
            current = c.renewed(now, left);
            status.recordRenewal(current);
            log.debug("Renewed the database lease (user {}): {} left", c.username(), left);
        }
        catch (DbLeaseClient.LeaseGoneException ex) {
            status.recordRenewalFailure(now, ex);
            log.warn("Vault no longer knows the database lease of user {}; getting new credentials", c.username());
            tryObtain(now, true);
        }
        catch (RuntimeException ex) {
            status.recordRenewalFailure(now, ex);
            retryAt = now.plus(retryInterval);
            log.warn("Could not renew the database lease (user {}, {} left); trying again in {}: {}",
                    c.username(), c.remaining(now), retryInterval, ex.getMessage());
        }
    }

    private void tryObtain(Instant now, boolean rotation) {
        try {
            obtain(now, rotation);
        }
        catch (RuntimeException ex) {
            retryAt = now.plus(retryInterval);
            DbCredentials c = current;
            log.warn("Could not get new database credentials from Vault; trying again in {}{}: {}", retryInterval,
                    (c == null) ? "" : " (user " + c.username() + " still valid for " + c.remaining(now) + ")",
                    ex.getMessage());
        }
    }

    private void obtain(Instant now, boolean rotation) {
        DbCredentials fresh;
        try {
            fresh = client.issue(now);
        }
        catch (RuntimeException ex) {
            status.recordIssueFailure(now, ex);
            throw ex;
        }
        DbCredentials previous = current;
        current = fresh;
        rotationRequested = false;
        lastRotation = now;
        status.recordIssue(fresh, previous != null);
        if (previous == null) {
            log.info("Got database credentials from Vault (user {}, lease {})", fresh.username(), fresh.issuedDuration());
            return;
        }
        log.info("Rotated database credentials: user {} replaces {} (which Vault drops at {})", fresh.username(),
                previous.username(), previous.expiresAt());
        for (Consumer<DbCredentials> callback : onRotation) {
            try {
                callback.accept(fresh);
            }
            catch (RuntimeException ex) {
                log.warn("Rotation callback failed: {}", ex.getMessage());
            }
        }
    }

    private Duration rotationMargin(DbCredentials c) {
        // A quarter at most, so the first renewal (two thirds in) always comes before the rotation point.
        Duration quarter = c.issuedDuration().dividedBy(4);
        return rotateBefore.compareTo(quarter) < 0 ? rotateBefore : quarter;
    }

    private synchronized void reschedule() {
        if (executor == null) {
            return;
        }
        if (pending != null) {
            pending.cancel(false);
        }
        long delay = Math.max(0, Duration.between(clock.instant(), nextActionAt()).toMillis());
        pending = executor.schedule(this::tick, delay, TimeUnit.MILLISECONDS);
    }

    private void tick() {
        try {
            runDue();
        }
        catch (RuntimeException ex) {
            log.error("Unexpected error in the database credential schedule", ex);
            synchronized (this) {
                retryAt = clock.instant().plus(retryInterval);
            }
        }
        reschedule();
    }
}
