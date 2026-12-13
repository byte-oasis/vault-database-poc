package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.time.Instant;

/** The three Vault calls the starter makes for a dynamic database role. */
public interface DbLeaseClient {

    /** Reads {@code <backend>/creds/<role>}: Vault creates a new database user with a new lease. */
    DbCredentials issue(Instant now);

    /**
     * Renews the lease ({@code sys/leases/renew}).
     *
     * @return the new lease duration; shorter than before when the lease is close to the role's {@code max_ttl}
     * @throws LeaseGoneException when Vault no longer knows the lease (revoked, expired, or its token was revoked)
     */
    Duration renew(String leaseId);

    /** Revokes the lease ({@code sys/leases/revoke}): Vault runs the role's revocation statements. */
    void revoke(String leaseId);

    /** Vault answered that the lease cannot be renewed any more (HTTP 400). */
    class LeaseGoneException extends RuntimeException {
        public LeaseGoneException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
