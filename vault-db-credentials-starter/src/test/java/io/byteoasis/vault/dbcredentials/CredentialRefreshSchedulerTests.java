package io.byteoasis.vault.dbcredentials;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class CredentialRefreshSchedulerTests {

    private final VaultDbCredentialsProperties properties = new VaultDbCredentialsProperties(
            Duration.ofSeconds(2), Duration.ofMinutes(5), Duration.ofSeconds(10), Duration.ofSeconds(30));

    @Test
    void readsJustAfterTheNextRotation() {
        assertThat(CredentialRefreshScheduler.nextDelay(Duration.ofSeconds(40), properties))
                .isEqualTo(Duration.ofSeconds(42));
    }

    @Test
    void checksAtLeastEveryMaxInterval() {
        assertThat(CredentialRefreshScheduler.nextDelay(Duration.ofDays(1), properties))
                .isEqualTo(Duration.ofMinutes(5));
    }

    @Test
    void rotationDueNowIsReadAfterTheGracePeriod() {
        assertThat(CredentialRefreshScheduler.nextDelay(Duration.ZERO, properties)).isEqualTo(Duration.ofSeconds(2));
    }
}
