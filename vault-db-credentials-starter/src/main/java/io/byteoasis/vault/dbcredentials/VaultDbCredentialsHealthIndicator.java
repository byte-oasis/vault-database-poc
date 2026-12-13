package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * {@code vaultDbCredentials} health: UP while the application holds credentials whose lease has not ended;
 * DOWN when it holds none or the lease has run out (Vault has dropped that database user). It never calls
 * Vault itself; it reports what the starter has already seen. Keep it out of the liveness group: a restart
 * does not help while Vault is unreachable.
 */
public class VaultDbCredentialsHealthIndicator implements HealthIndicator {

    private final VaultDbCredentialsStatus status;
    private final Clock clock;

    public VaultDbCredentialsHealthIndicator(VaultDbCredentialsStatus status, Clock clock) {
        this.status = status;
        this.clock = clock;
    }

    @Override
    public Health health() {
        Instant now = clock.instant();
        Instant expires = status.leaseExpiresAt();
        Health.Builder builder;
        if (expires == null) {
            builder = (status.issueFailures() > 0) ? Health.down() : Health.unknown();
        }
        else if (!now.isBefore(expires)) {
            builder = Health.down().withDetail("reason", "the database lease ended at " + expires
                    + " and no new credentials could be obtained");
        }
        else {
            builder = Health.up();
        }
        Map<String, Object> credentials = new LinkedHashMap<>();
        putIfNotNull(credentials, "username", status.username());
        putIfNotNull(credentials, "issuedAt", status.issuedAt());
        putIfNotNull(credentials, "leaseExpiresAt", expires);
        if (expires != null && now.isBefore(expires)) {
            credentials.put("leaseRemaining", Duration.between(now, expires).withNanos(0).toString());
        }
        credentials.put("issued", status.issued());
        credentials.put("rotations", status.rotations());
        credentials.put("renewals", status.renewals());
        credentials.put("renewalFailures", status.renewalFailures());
        credentials.put("issueFailures", status.issueFailures());
        credentials.put("authFailureRetries", status.authFailureRetries());
        putIfNotNull(credentials, "lastError", status.lastError());
        putIfNotNull(credentials, "lastErrorAt", status.lastFailureAt());
        Map<String, Object> token = new LinkedHashMap<>();
        token.put("state", status.tokenState());
        putIfNotNull(token, "since", status.tokenStateChangedAt());
        token.put("renewals", status.tokenRenewals());
        token.put("renewalFailures", status.tokenRenewalFailures());
        token.put("logins", status.tokenLogins());
        token.put("drops", status.tokenDrops());
        if (status.selfCheckDone()) {
            token.put("selfCheckWarnings", status.selfCheckWarnings());
        }
        return builder.withDetail("credentials", credentials).withDetail("token", token).build();
    }

    private static void putIfNotNull(Map<String, Object> map, String key, Object value) {
        if (value != null) {
            map.put(key, (value instanceof Instant) ? value.toString() : value);
        }
    }
}
