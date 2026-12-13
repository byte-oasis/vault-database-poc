package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.function.ToDoubleFunction;

import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;

/**
 * Micrometer meters for the starter. Counters only ever go up; alert on their rate.
 *
 * <ul>
 * <li>{@code vault.db.credentials.issued}, {@code .rotations}, {@code .issue.failures}</li>
 * <li>{@code vault.db.credentials.lease.renewals}, {@code .lease.renewal.failures}</li>
 * <li>{@code vault.db.credentials.auth.retries} — connections retried after the database refused the user</li>
 * <li>{@code vault.db.credentials.lease.remaining} — seconds left on the current lease</li>
 * <li>{@code vault.token.logins}, {@code vault.token.login.failures}, {@code vault.token.renewals},
 * {@code vault.token.renewal.failures}, {@code vault.token.drops}</li>
 * </ul>
 */
public class VaultDbCredentialsMetrics implements MeterBinder {

    private final VaultDbCredentialsStatus status;
    private final Clock clock;

    public VaultDbCredentialsMetrics(VaultDbCredentialsStatus status, Clock clock) {
        this.status = status;
        this.clock = clock;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        counter(registry, "vault.db.credentials.issued", "Database credentials issued by Vault (each is a new user)", VaultDbCredentialsStatus::issued);
        counter(registry, "vault.db.credentials.rotations", "Credentials replaced while running", VaultDbCredentialsStatus::rotations);
        counter(registry, "vault.db.credentials.issue.failures", "Failed requests for new credentials", VaultDbCredentialsStatus::issueFailures);
        counter(registry, "vault.db.credentials.lease.renewals", "Lease renewals", VaultDbCredentialsStatus::renewals);
        counter(registry, "vault.db.credentials.lease.renewal.failures", "Failed lease renewals", VaultDbCredentialsStatus::renewalFailures);
        counter(registry, "vault.db.credentials.auth.retries", "Connections retried after the database refused the user", VaultDbCredentialsStatus::authFailureRetries);
        counter(registry, "vault.token.logins", "Logins to Vault", VaultDbCredentialsStatus::tokenLogins);
        counter(registry, "vault.token.login.failures", "Failed logins to Vault", VaultDbCredentialsStatus::tokenLoginFailures);
        counter(registry, "vault.token.renewals", "Vault token renewals", VaultDbCredentialsStatus::tokenRenewals);
        counter(registry, "vault.token.renewal.failures", "Failed Vault token renewals", VaultDbCredentialsStatus::tokenRenewalFailures);
        counter(registry, "vault.token.drops", "Vault tokens dropped by the session manager", VaultDbCredentialsStatus::tokenDrops);
        Gauge.builder("vault.db.credentials.lease.remaining", status, s -> {
                    Instant expires = s.leaseExpiresAt();
                    if (expires == null) {
                        return Double.NaN;
                    }
                    return Math.max(0, Duration.between(clock.instant(), expires).toMillis() / 1000.0);
                })
                .description("Seconds left on the current database lease")
                .baseUnit("seconds")
                .register(registry);
    }

    private void counter(MeterRegistry registry, String name, String description,
                         ToDoubleFunction<VaultDbCredentialsStatus> value) {
        FunctionCounter.builder(name, status, value).description(description).register(registry);
    }
}
