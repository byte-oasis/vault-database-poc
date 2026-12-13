package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.time.Instant;

/**
 * One set of dynamic database credentials and the Vault lease behind it.
 *
 * @param username       the database user Vault created for this lease
 * @param password       its password; never logged ({@link #toString()} masks it)
 * @param leaseId        the Vault lease id, used to renew and revoke
 * @param issuedDuration lease duration when the credentials were issued (the role's {@code default_ttl})
 * @param renewable      whether Vault allows renewing the lease
 * @param issuedAt       when Vault issued them
 * @param renewedAt      when the lease was last issued or renewed
 * @param expiresAt      when the lease ends and Vault revokes the user, unless renewed
 */
public record DbCredentials(String username, String password, String leaseId, Duration issuedDuration,
                            boolean renewable, Instant issuedAt, Instant renewedAt, Instant expiresAt) {

    /** The same credentials after a successful renewal. */
    DbCredentials renewed(Instant now, Duration newDuration) {
        return new DbCredentials(username, password, leaseId, issuedDuration, renewable, issuedAt, now,
                now.plus(newDuration));
    }

    Duration remaining(Instant now) {
        Duration left = Duration.between(now, expiresAt);
        return left.isNegative() ? Duration.ZERO : left;
    }

    @Override
    public String toString() {
        return "DbCredentials[username=" + username + ", password=******, lease expires " + expiresAt + "]";
    }
}
