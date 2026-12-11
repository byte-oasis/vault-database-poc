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
    private final VaultDbCredentialsHealthIndicator health = new VaultDbCredentialsHealthIndicator(status,
            Duration.ofMinutes(15), clock);

    private StaticCredentials credentials() {
        return new StaticCredentials("app_user", "secret-password", Duration.ofSeconds(60), clock.instant());
    }

    @Test
    void unknownBeforeTheFirstRead() {
        assertThat(health.health().getStatus()).isEqualTo(Status.UNKNOWN);
    }

    @Test
    void upAfterARecentReadAndDownWhenStale() {
        status.recordRead(credentials(), false);
        Health up = health.health();
        assertThat(up.getStatus()).isEqualTo(Status.UP);
        assertThat(up.getDetails().toString()).contains("app_user").doesNotContain("secret-password");

        clock.advance(Duration.ofMinutes(16));
        status.recordReadFailure(clock.instant(), new IllegalStateException("connection refused"));
        Health down = health.health();
        assertThat(down.getStatus()).isEqualTo(Status.DOWN);
        assertThat(down.getDetails().toString()).contains("connection refused");
    }

    @Test
    void downWhenNothingCouldBeRead() {
        status.recordReadFailure(clock.instant(), new IllegalStateException("permission denied"));
        assertThat(health.health().getStatus()).isEqualTo(Status.DOWN);
    }

    @Test
    void metersFollowTheStatus() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new VaultDbCredentialsMetrics(status, clock).bindTo(registry);
        status.recordRead(credentials(), true);
        status.recordAuthFailureRetry();
        status.recordRenewalFailure(clock.instant(), false);
        clock.advance(Duration.ofSeconds(30));

        assertThat(registry.get("vault.db.credentials.rotations").functionCounter().count()).isEqualTo(1.0);
        assertThat(registry.get("vault.db.credentials.auth.retries").functionCounter().count()).isEqualTo(1.0);
        assertThat(registry.get("vault.token.renewal.failures").functionCounter().count()).isEqualTo(1.0);
        assertThat(registry.get("vault.db.credentials.last.read.age").gauge().value()).isEqualTo(30.0);
    }
}
