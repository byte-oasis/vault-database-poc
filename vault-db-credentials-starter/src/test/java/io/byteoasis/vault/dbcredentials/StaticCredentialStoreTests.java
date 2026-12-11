package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class StaticCredentialStoreTests {

    private final MutableClock clock = new MutableClock();
    private final AtomicReference<String> vaultPassword = new AtomicReference<>("p1");
    private final AtomicInteger reads = new AtomicInteger();
    private final VaultDbCredentialsStatus status = new VaultDbCredentialsStatus();
    private final StaticCredentialStore store = new StaticCredentialStore(() -> {
        reads.incrementAndGet();
        return new StaticCredentials("app_user", vaultPassword.get(), Duration.ofSeconds(60), clock.instant());
    }, Duration.ofSeconds(10), clock, status);

    @Test
    void readsVaultOnceUntilRefreshed() {
        assertThat(store.current().password()).isEqualTo("p1");
        assertThat(store.current().password()).isEqualTo("p1");
        assertThat(reads).hasValue(1);
    }

    @Test
    void refreshReportsRotation() {
        store.current();
        assertThat(store.refresh()).isFalse();
        vaultPassword.set("p2");
        assertThat(store.refresh()).isTrue();
        assertThat(store.current().password()).isEqualTo("p2");
    }

    @Test
    void authFailureRereadsVaultWhenRotated() {
        StaticCredentials used = store.current();
        vaultPassword.set("p2");
        clock.advance(Duration.ofSeconds(11));
        assertThat(store.refreshAfterAuthFailure(used)).isTrue();
        assertThat(store.current().password()).isEqualTo("p2");
    }

    @Test
    void authFailureIsRateLimited() {
        StaticCredentials used = store.current();
        vaultPassword.set("p2");
        clock.advance(Duration.ofSeconds(5));
        assertThat(store.refreshAfterAuthFailure(used)).isFalse();
        assertThat(reads).hasValue(1);
    }

    @Test
    void authFailureUsesNewerCredentialsAlreadyFetched() {
        StaticCredentials used = store.current();
        vaultPassword.set("p2");
        store.refresh();
        int readsBefore = reads.get();
        assertThat(store.refreshAfterAuthFailure(used)).isTrue();
        assertThat(reads).hasValue(readsBefore);
    }

    @Test
    void statusCountsReadsRotationsAndFailures() {
        store.current();
        vaultPassword.set("p2");
        store.refresh();
        assertThat(status.vaultReads()).isEqualTo(2);
        assertThat(status.rotationsPickedUp()).isEqualTo(1);
        assertThat(status.username()).isEqualTo("app_user");

        StaticCredentialStore broken = new StaticCredentialStore(() -> {
            throw new IllegalStateException("Vault sealed");
        }, Duration.ofSeconds(10), clock, status);
        org.assertj.core.api.Assertions.assertThatIllegalStateException().isThrownBy(broken::refresh);
        assertThat(status.vaultReadFailures()).isEqualTo(1);
        assertThat(status.lastReadError()).contains("Vault sealed");
    }

    @Test
    void toStringNeverShowsPassword() {
        assertThat(store.current().toString()).doesNotContain("p1").contains("app_user");
    }
}
