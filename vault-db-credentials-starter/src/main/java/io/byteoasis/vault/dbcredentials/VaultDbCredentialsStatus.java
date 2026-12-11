package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the starter has seen so far: Vault reads, rotations picked up, database retries and the Vault
 * token's life. The health indicator and the metrics read from here; nothing here holds a secret.
 */
public class VaultDbCredentialsStatus {

    /** State of the Vault token the application logs in with. */
    public enum TokenState {
        /** No login seen since this starter came up (the first login happens during config import). */
        UNKNOWN,
        /** Logged in or renewed successfully. */
        ACTIVE,
        /** The last renewal failed but the token was kept (I/O error, retried at the next renewal). */
        RENEWAL_FAILED,
        /** The token was dropped (expired, below the expiry threshold, or refused); the next call logs in again. */
        DROPPED,
        /** The last login failed. */
        LOGIN_FAILED
    }

    private final AtomicLong vaultReads = new AtomicLong();
    private final AtomicLong vaultReadFailures = new AtomicLong();
    private final AtomicLong rotationsPickedUp = new AtomicLong();
    private final AtomicLong authFailureRetries = new AtomicLong();
    private final AtomicLong tokenLogins = new AtomicLong();
    private final AtomicLong tokenLoginFailures = new AtomicLong();
    private final AtomicLong tokenRenewals = new AtomicLong();
    private final AtomicLong tokenRenewalFailures = new AtomicLong();
    private final AtomicLong tokenDrops = new AtomicLong();

    private volatile Instant lastSuccessfulRead;
    private volatile Instant lastFailedRead;
    private volatile String lastReadError;
    private volatile String username;
    private volatile Duration ttlAtLastRead;
    private volatile TokenState tokenState = TokenState.UNKNOWN;
    private volatile Instant tokenStateChangedAt;
    private volatile List<String> selfCheckWarnings = List.of();
    private volatile boolean selfCheckDone;

    // --- credential side -------------------------------------------------------------------

    void recordRead(StaticCredentials credentials, boolean rotated) {
        vaultReads.incrementAndGet();
        lastSuccessfulRead = credentials.fetchedAt();
        username = credentials.username();
        ttlAtLastRead = credentials.ttl();
        if (rotated) {
            rotationsPickedUp.incrementAndGet();
        }
    }

    void recordReadFailure(Instant at, RuntimeException ex) {
        vaultReadFailures.incrementAndGet();
        lastFailedRead = at;
        lastReadError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
    }

    void recordAuthFailureRetry() {
        authFailureRetries.incrementAndGet();
    }

    // --- token side ------------------------------------------------------------------------

    void recordLogin(Instant at) {
        tokenLogins.incrementAndGet();
        setTokenState(TokenState.ACTIVE, at);
    }

    void recordLoginFailure(Instant at) {
        tokenLoginFailures.incrementAndGet();
        setTokenState(TokenState.LOGIN_FAILED, at);
    }

    void recordRenewal(Instant at) {
        tokenRenewals.incrementAndGet();
        setTokenState(TokenState.ACTIVE, at);
    }

    void recordRenewalFailure(Instant at, boolean dropped) {
        tokenRenewalFailures.incrementAndGet();
        if (dropped) {
            recordDrop(at);
        }
        else {
            setTokenState(TokenState.RENEWAL_FAILED, at);
        }
    }

    void recordDrop(Instant at) {
        tokenDrops.incrementAndGet();
        setTokenState(TokenState.DROPPED, at);
    }

    private void setTokenState(TokenState state, Instant at) {
        tokenState = state;
        tokenStateChangedAt = at;
    }

    void recordSelfCheck(List<String> warnings) {
        selfCheckWarnings = List.copyOf(warnings);
        selfCheckDone = true;
    }

    // --- read side -------------------------------------------------------------------------

    public long vaultReads() {
        return vaultReads.get();
    }

    public long vaultReadFailures() {
        return vaultReadFailures.get();
    }

    public long rotationsPickedUp() {
        return rotationsPickedUp.get();
    }

    public long authFailureRetries() {
        return authFailureRetries.get();
    }

    public long tokenLogins() {
        return tokenLogins.get();
    }

    public long tokenLoginFailures() {
        return tokenLoginFailures.get();
    }

    public long tokenRenewals() {
        return tokenRenewals.get();
    }

    public long tokenRenewalFailures() {
        return tokenRenewalFailures.get();
    }

    public long tokenDrops() {
        return tokenDrops.get();
    }

    public Instant lastSuccessfulRead() {
        return lastSuccessfulRead;
    }

    public Instant lastFailedRead() {
        return lastFailedRead;
    }

    public String lastReadError() {
        return lastReadError;
    }

    public String username() {
        return username;
    }

    public Duration ttlAtLastRead() {
        return ttlAtLastRead;
    }

    public TokenState tokenState() {
        return tokenState;
    }

    public Instant tokenStateChangedAt() {
        return tokenStateChangedAt;
    }

    public List<String> selfCheckWarnings() {
        return selfCheckWarnings;
    }

    public boolean selfCheckDone() {
        return selfCheckDone;
    }
}
