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
 * <li>{@code vault.db.credentials.reads} / {@code vault.db.credentials.read.failures}</li>
 * <li>{@code vault.db.credentials.rotations} — rotated passwords picked up</li>
 * <li>{@code vault.db.credentials.auth.retries} — connections retried after the database refused a password</li>
 * <li>{@code vault.db.credentials.last.read.age} — seconds since the last successful read</li>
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
        counter(registry, "vault.db.credentials.reads", "Successful reads of the static role", VaultDbCredentialsStatus::vaultReads);
        counter(registry, "vault.db.credentials.read.failures", "Failed reads of the static role", VaultDbCredentialsStatus::vaultReadFailures);
        counter(registry, "vault.db.credentials.rotations", "Rotated passwords picked up", VaultDbCredentialsStatus::rotationsPickedUp);
        counter(registry, "vault.db.credentials.auth.retries", "Connections retried after the database refused the password", VaultDbCredentialsStatus::authFailureRetries);
        counter(registry, "vault.token.logins", "Logins to Vault", VaultDbCredentialsStatus::tokenLogins);
        counter(registry, "vault.token.login.failures", "Failed logins to Vault", VaultDbCredentialsStatus::tokenLoginFailures);
        counter(registry, "vault.token.renewals", "Vault token renewals", VaultDbCredentialsStatus::tokenRenewals);
        counter(registry, "vault.token.renewal.failures", "Failed Vault token renewals", VaultDbCredentialsStatus::tokenRenewalFailures);
        counter(registry, "vault.token.drops", "Vault tokens dropped by the session manager", VaultDbCredentialsStatus::tokenDrops);
        Gauge.builder("vault.db.credentials.last.read.age", status, s -> {
                    Instant last = s.lastSuccessfulRead();
                    return (last == null) ? Double.NaN : Duration.between(last, clock.instant()).toMillis() / 1000.0;
                })
                .description("Seconds since the static role was last read successfully")
                .baseUnit("seconds")
                .register(registry);
    }

    private void counter(MeterRegistry registry, String name, String description,
                         ToDoubleFunction<VaultDbCredentialsStatus> value) {
        FunctionCounter.builder(name, status, value).description(description).register(registry);
    }
}
