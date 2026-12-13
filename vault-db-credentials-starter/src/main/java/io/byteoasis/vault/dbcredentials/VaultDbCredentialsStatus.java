package io.byteoasis.vault.dbcredentials;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

/**
 * What the starter has seen so far: credentials issued and renewed, retries, and the Vault token's life.
 * The health indicator and the metrics read from here; nothing here holds a secret.
 */
public class VaultDbCredentialsStatus {

    /** State of the Vault token the application logs in with. */
    public enum TokenState {
        /** No login seen yet. */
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

    private final AtomicLong issued = new AtomicLong();
    private final AtomicLong rotations = new AtomicLong();
    private final AtomicLong issueFailures = new AtomicLong();
    private final AtomicLong renewals = new AtomicLong();
    private final AtomicLong renewalFailures = new AtomicLong();
    private final AtomicLong authFailureRetries = new AtomicLong();
    private final AtomicLong tokenLogins = new AtomicLong();
    private final AtomicLong tokenLoginFailures = new AtomicLong();
    private final AtomicLong tokenRenewals = new AtomicLong();
    private final AtomicLong tokenRenewalFailures = new AtomicLong();
    private final AtomicLong tokenDrops = new AtomicLong();

    private volatile String username;
    private volatile Instant issuedAt;
    private volatile Instant leaseExpiresAt;
    private volatile Instant lastFailureAt;
    private volatile String lastError;
    private volatile TokenState tokenState = TokenState.UNKNOWN;
    private volatile Instant tokenStateChangedAt;
    private volatile List<String> selfCheckWarnings = List.of();
    private volatile boolean selfCheckDone;

    // --- credentials --------------------------------------------------------------------------

    void recordIssue(DbCredentials credentials, boolean rotation) {
        issued.incrementAndGet();
        if (rotation) {
            rotations.incrementAndGet();
        }
        username = credentials.username();
        issuedAt = credentials.issuedAt();
        leaseExpiresAt = credentials.expiresAt();
    }

    void recordIssueFailure(Instant at, RuntimeException ex) {
        issueFailures.incrementAndGet();
        recordError(at, ex);
    }

    void recordRenewal(DbCredentials credentials) {
        renewals.incrementAndGet();
        leaseExpiresAt = credentials.expiresAt();
    }

    void recordRenewalFailure(Instant at, RuntimeException ex) {
        renewalFailures.incrementAndGet();
        recordError(at, ex);
    }

    void recordAuthFailureRetry() {
        authFailureRetries.incrementAndGet();
    }

    private void recordError(Instant at, RuntimeException ex) {
        lastFailureAt = at;
        lastError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
    }

    // --- token ---------------------------------------------------------------------------------

    void recordLogin(Instant at) {
        tokenLogins.incrementAndGet();
        setTokenState(TokenState.ACTIVE, at);
    }

    void recordLoginFailure(Instant at) {
        tokenLoginFailures.incrementAndGet();
        setTokenState(TokenState.LOGIN_FAILED, at);
    }

    void recordTokenRenewal(Instant at) {
        tokenRenewals.incrementAndGet();
        setTokenState(TokenState.ACTIVE, at);
    }

    void recordTokenRenewalFailure(Instant at, boolean dropped) {
        tokenRenewalFailures.incrementAndGet();
        if (dropped) {
            recordTokenDrop(at);
        }
        else {
            setTokenState(TokenState.RENEWAL_FAILED, at);
        }
    }

    void recordTokenDrop(Instant at) {
        tokenDrops.incrementAndGet();
        setTokenState(TokenState.DROPPED, at);
    }

    void markTokenActive(Instant at) {
        setTokenState(TokenState.ACTIVE, at);
    }

    private void setTokenState(TokenState state, Instant at) {
        tokenState = state;
        tokenStateChangedAt = at;
    }

    void recordSelfCheck(List<String> warnings) {
        selfCheckWarnings = List.copyOf(warnings);
        selfCheckDone = true;
    }

    // --- read side -----------------------------------------------------------------------------

    public long issued() {
        return issued.get();
    }

    public long rotations() {
        return rotations.get();
    }

    public long issueFailures() {
        return issueFailures.get();
    }

    public long renewals() {
        return renewals.get();
    }

    public long renewalFailures() {
        return renewalFailures.get();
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

    public String username() {
        return username;
    }

    public Instant issuedAt() {
        return issuedAt;
    }

    public Instant leaseExpiresAt() {
        return leaseExpiresAt;
    }

    public Instant lastFailureAt() {
        return lastFailureAt;
    }

    public String lastError() {
        return lastError;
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
