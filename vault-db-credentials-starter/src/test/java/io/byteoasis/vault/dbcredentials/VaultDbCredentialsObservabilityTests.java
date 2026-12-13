package io.byteoasis.vault.dbcredentials;

import java.time.Duration;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;

import static org.assertj.core.api.Assertions.assertThat;

class VaultDbCredentialsObservabilityTests {

    private final MutableClock clock = new MutableClock();
    private final VaultDbCredentialsStatus status = new VaultDbCredentialsStatus();
    private final VaultDbCredentialsHealthIndicator health = new VaultDbCredentialsHealthIndicator(status, clock);

    private DbCredentials credentials() {
        return new DbCredentials("v-app-1", "secret-password", "database/creds/app/1", Duration.ofHours(1), true,
                clock.instant(), clock.instant(), clock.instant().plus(Duration.ofHours(1)));
    }

    @Test
    void unknownBeforeTheFirstCredentials() {
        assertThat(health.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void upWhileTheLeaseRunsAndDownOnceItHasEnded() {
        status.recordIssue(credentials(), false);
        Health up = health.health();
        assertThat(up.getStatus()).isEqualTo(Status.UP);
        assertThat(up.getDetails().toString()).contains("v-app-1").contains("leaseRemaining")
                .doesNotContain("secret-password");

        clock.advance(Duration.ofMinutes(61));
        status.recordIssueFailure(clock.instant(), new IllegalStateException("connection refused"));
        Health down = health.health();
        assertThat(down.getStatus()).isEqualTo(Status.DOWN);
        assertThat(down.getDetails().toString()).contains("connection refused");
    }

    @Test
    void downWhenNoCredentialsCouldBeIssued() {
        status.recordIssueFailure(clock.instant(), new IllegalStateException("permission denied"));
        assertThat(health.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void metersFollowTheStatus() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new VaultDbCredentialsMetrics(status, clock).bindTo(registry);
        status.recordIssue(credentials(), false);
        status.recordIssue(credentials(), true);
        status.recordRenewal(credentials());
        status.recordAuthFailureRetry();
        status.recordTokenRenewalFailure(clock.instant(), false);
        clock.advance(Duration.ofMinutes(15));

        assertThat(registry.get("vault.db.credentials.issued").functionCounter().count()).isEqualTo(2.0);
        assertThat(registry.get("vault.db.credentials.rotations").functionCounter().count()).isEqualTo(1.0);
        assertThat(registry.get("vault.db.credentials.lease.renewals").functionCounter().count()).isEqualTo(1.0);
        assertThat(registry.get("vault.db.credentials.auth.retries").functionCounter().count()).isEqualTo(1.0);
        assertThat(registry.get("vault.token.renewal.failures").functionCounter().count()).isEqualTo(1.0);
        assertThat(registry.get("vault.db.credentials.lease.remaining").gauge().value()).isEqualTo(45 * 60.0);
    }
}
