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
    private final StaticCredentialStore store = new StaticCredentialStore(() -> {
        reads.incrementAndGet();
        return new StaticCredentials("app_user", vaultPassword.get(), Duration.ofSeconds(60), clock.instant());
    }, Duration.ofSeconds(10), clock);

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
    void toStringNeverShowsPassword() {
        assertThat(store.current().toString()).doesNotContain("p1").contains("app_user");
    }
}
