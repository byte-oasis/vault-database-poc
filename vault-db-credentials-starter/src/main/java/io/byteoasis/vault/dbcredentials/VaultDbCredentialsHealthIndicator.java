package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * {@code vaultDbCredentials} health: UP while Vault has been read successfully within
 * {@code vault.db-credentials.health.max-staleness}. It never calls Vault itself; it reports what the
 * starter has already seen. Existing pooled connections keep working while this is DOWN, so it is a
 * signal for operators, not a reason to restart the application; keep it out of the liveness group.
 */
public class VaultDbCredentialsHealthIndicator implements HealthIndicator {

    private final VaultDbCredentialsStatus status;
    private final Duration maxStaleness;
    private final Clock clock;

    public VaultDbCredentialsHealthIndicator(VaultDbCredentialsStatus status, Duration maxStaleness, Clock clock) {
        this.status = status;
        this.maxStaleness = maxStaleness;
        this.clock = clock;
    }

    @Override
    public Health health() {
        Instant last = status.lastSuccessfulRead();
        Health.Builder builder;
        if (last == null) {
            builder = (status.vaultReadFailures() > 0) ? Health.down() : Health.unknown();
        }
        else if (Duration.between(last, clock.instant()).compareTo(maxStaleness) > 0) {
            builder = Health.down().withDetail("reason",
                    "Vault not read successfully for more than " + TokenSelfCheck.human(maxStaleness));
        }
        else {
            builder = Health.up();
        }
        Map<String, Object> credentials = new LinkedHashMap<>();
        putIfNotNull(credentials, "username", status.username());
        putIfNotNull(credentials, "lastSuccessfulRead", last);
        putIfNotNull(credentials, "ttlAtLastRead", status.ttlAtLastRead());
        credentials.put("rotationsPickedUp", status.rotationsPickedUp());
        credentials.put("authFailureRetries", status.authFailureRetries());
        credentials.put("vaultReadFailures", status.vaultReadFailures());
        if (status.lastFailedRead() != null && (last == null || status.lastFailedRead().isAfter(last))) {
            credentials.put("lastReadError", status.lastReadError());
        }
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
            map.put(key, (value instanceof Instant || value instanceof Duration) ? value.toString() : value);
        }
    }
}
