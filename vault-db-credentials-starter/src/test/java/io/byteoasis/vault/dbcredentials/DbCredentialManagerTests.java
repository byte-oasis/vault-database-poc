package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;

class DbCredentialManagerTests {

    private static final Duration TTL = Duration.ofHours(1);
    private static final Duration MAX_TTL = Duration.ofHours(4);

    private final MutableClock clock = new MutableClock();
    private final VaultDbCredentialsStatus status = new VaultDbCredentialsStatus();
    private final FakeVault vault = new FakeVault();
    private final List<DbCredentials> rotatedTo = new ArrayList<>();

    private DbCredentialManager manager(Duration ttl) {
        vault.ttl = ttl;
        return new DbCredentialManager(vault, clock, status, Duration.ofMinutes(10), Duration.ofSeconds(30),
                Duration.ofSeconds(10), List.of(rotatedTo::add));
    }

    /** Moves the clock to the next due action and runs it. */
    private void step(DbCredentialManager m) {
        Instant due = m.nextActionAt();
        if (due.isAfter(clock.instant())) {
            clock.advance(Duration.between(clock.instant(), due));
        }
        m.runDue();
    }

    @Test
    void issuesOnFirstUseAndRenewsTwoThirdsIn() {
        DbCredentialManager m = manager(TTL);
        Instant start = clock.instant();
        DbCredentials first = m.current();
        assertThat(first.username()).isEqualTo("v-app-1");
        assertThat(m.nextActionAt()).isEqualTo(start.plus(Duration.ofMinutes(40)));

        step(m);
        assertThat(status.renewals()).isEqualTo(1);
        assertThat(m.current().username()).isEqualTo("v-app-1");
        assertThat(m.current().expiresAt()).isEqualTo(start.plus(Duration.ofMinutes(100)));
    }

    @Test
    void rotatesBeforeMaxTtlLeavingTheOldUserTimeToDrain() {
        DbCredentialManager m = manager(TTL);
        DbCredentials first = m.current();
        DbCredentials beforeRotation = first;
        while (rotatedTo.isEmpty()) {
            beforeRotation = m.current(); // the record is immutable: each renewal makes a new one
            step(m);
        }
        Instant now = clock.instant();
        Duration oldUserLeft = beforeRotation.remaining(now);
        assertThat(beforeRotation.username()).isEqualTo("v-app-1");
        assertThat(m.current().username()).isEqualTo("v-app-2");
        assertThat(oldUserLeft).isPositive().isLessThanOrEqualTo(Duration.ofMinutes(10));
        assertThat(now).isBefore(first.issuedAt().plus(MAX_TTL));
        assertThat(status.rotations()).isEqualTo(1);
        assertThat(status.renewals()).isGreaterThan(3);
    }

    @Test
    void shortLeasesUseAQuarterOfTheLeaseAsMarginAndStillRenew() {
        DbCredentialManager m = manager(Duration.ofSeconds(30));
        vault.maxTtl = Duration.ofSeconds(30);
        DbCredentials first = m.current();
        assertThat(m.nextActionAt()).isEqualTo(first.issuedAt().plusSeconds(20));
        step(m); // 20 s in: renewal, which comes back with only 10 s (max TTL)
        assertThat(status.renewals()).isEqualTo(1);
        assertThat(rotatedTo).isEmpty();
        step(m); // 7.5 s before the end: rotation
        assertThat(rotatedTo).hasSize(1);
        assertThat(m.current().username()).isEqualTo("v-app-2");
        assertThat(Duration.between(clock.instant(), first.issuedAt().plusSeconds(30))).isEqualTo(Duration.ofMillis(7500));
    }

    @Test
    void leaseGoneMeansNewCredentialsAtOnce() {
        DbCredentialManager m = manager(TTL);
        m.current();
        vault.renewGone = true;
        step(m);
        assertThat(m.current().username()).isEqualTo("v-app-2");
        assertThat(status.renewalFailures()).isEqualTo(1);
        assertThat(rotatedTo).hasSize(1);
    }

    @Test
    void vaultDownKeepsCurrentCredentialsAndRetries() {
        DbCredentialManager m = manager(TTL);
        DbCredentials first = m.current();
        vault.down = true;
        step(m);
        assertThat(status.renewalFailures()).isEqualTo(1);
        assertThat(m.current()).isSameAs(first);
        assertThat(m.nextActionAt()).isEqualTo(clock.instant().plusSeconds(30));

        vault.down = false;
        step(m);
        assertThat(status.renewals()).isEqualTo(1);
        assertThat(m.current().username()).isEqualTo("v-app-1");
    }

    @Test
    void longOutageEndsWithNewCredentialsWhenVaultReturns() {
        DbCredentialManager m = manager(TTL);
        DbCredentials first = m.current();
        vault.down = true;
        while (clock.instant().isBefore(first.expiresAt().plus(Duration.ofMinutes(5)))) {
            step(m);
        }
        assertThat(m.current()).isSameAs(first);
        assertThat(status.issueFailures()).isPositive();
        vault.down = false;
        step(m);
        assertThat(m.current().username()).isEqualTo("v-app-2");
    }

    @Test
    void newVaultLoginRotates() {
        DbCredentialManager m = manager(TTL);
        m.current();
        m.onNewVaultLogin();
        assertThat(m.nextActionAt()).isEqualTo(clock.instant());
        m.runDue();
        assertThat(m.current().username()).isEqualTo("v-app-2");
    }

    @Test
    void loginBeforeAnyCredentialsIsIgnored() {
        DbCredentialManager m = manager(TTL);
        m.onNewVaultLogin();
        assertThat(m.current().username()).isEqualTo("v-app-1");
        assertThat(m.nextActionAt()).isAfter(clock.instant());
    }

    @Test
    void refusedLoginGetsNewCredentialsAtMostEveryTenSeconds() {
        DbCredentialManager m = manager(TTL);
        DbCredentials first = m.current();
        clock.advance(Duration.ofMinutes(1));
        assertThat(m.replaceAfterAuthFailure(first)).isTrue();
        DbCredentials second = m.current();
        assertThat(second.username()).isEqualTo("v-app-2");

        assertThat(m.replaceAfterAuthFailure(second)).isFalse();
        clock.advance(Duration.ofSeconds(10));
        assertThat(m.replaceAfterAuthFailure(second)).isTrue();
        assertThat(m.current().username()).isEqualTo("v-app-3");
        // a stale caller that still holds the first credentials just gets told there are newer ones
        assertThat(m.replaceAfterAuthFailure(first)).isTrue();
    }

    @Test
    void startupFailsWhenVaultCannotIssue() {
        DbCredentialManager m = manager(TTL);
        vault.down = true;
        assertThatIllegalStateException().isThrownBy(m::current);
        assertThat(status.issueFailures()).isEqualTo(1);
    }

    @Test
    void stopRevokesTheLease() {
        DbCredentialManager m = manager(TTL);
        DbCredentials c = m.current();
        m.stop(true);
        assertThat(vault.revoked).containsExactly(c.leaseId());
    }

    @Test
    void toStringNeverShowsThePassword() {
        DbCredentials c = manager(TTL).current();
        assertThat(c.toString()).contains("v-app-1").doesNotContain(c.password());
    }

    /** Vault's lease rules: renewals give the role's TTL but never go past the max TTL from issue. */
    private final class FakeVault implements DbLeaseClient {

        Duration ttl = TTL;
        Duration maxTtl = MAX_TTL;
        boolean down;
        boolean renewGone;
        final Map<String, Instant> hardEnd = new HashMap<>();
        final List<String> revoked = new ArrayList<>();
        int users;

        @Override
        public DbCredentials issue(Instant now) {
            if (down) {
                throw new IllegalStateException("I/O error: connection refused");
            }
            users++;
            String lease = "database/creds/app/" + users;
            hardEnd.put(lease, now.plus(maxTtl));
            return new DbCredentials("v-app-" + users, "secret-" + users, lease, ttl, true, now, now, now.plus(ttl));
        }

        @Override
        public Duration renew(String leaseId) {
            if (down) {
                throw new IllegalStateException("I/O error: connection refused");
            }
            if (renewGone) {
                renewGone = false;
                throw new LeaseGoneException("lease not found", null);
            }
            Duration toHardEnd = Duration.between(clock.instant(), hardEnd.get(leaseId));
            return toHardEnd.compareTo(ttl) < 0 ? toHardEnd : ttl;
        }

        @Override
        public void revoke(String leaseId) {
            revoked.add(leaseId);
        }
    }
}
