package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/**
 * Credentials of a Vault database static role, as read at {@code fetchedAt}.
 *
 * @param username   database user (never changes for a static role)
 * @param password   current password
 * @param ttl        time left until Vault's next rotation, as reported by Vault at {@code fetchedAt}
 * @param fetchedAt  when these values were read
 */
public record StaticCredentials(String username, String password, Duration ttl, Instant fetchedAt) {

    public StaticCredentials {
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(password, "password");
        Objects.requireNonNull(ttl, "ttl");
        Objects.requireNonNull(fetchedAt, "fetchedAt");
    }

    /** True when username and password are the same as {@code other}'s. */
    public boolean sameSecretAs(StaticCredentials other) {
        return other != null && username.equals(other.username) && password.equals(other.password);
    }

    /** Never prints the password. */
    @Override
    public String toString() {
        return "StaticCredentials[username=" + username + ", ttl=" + ttl + ", fetchedAt=" + fetchedAt + "]";
    }
}
