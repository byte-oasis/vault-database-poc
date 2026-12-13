package io.byteoasis.vault.dbcredentials;

import java.io.IOException;
import java.net.SocketTimeoutException;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.vault.VaultException;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.authentication.event.AfterLoginEvent;
import org.springframework.vault.authentication.event.AfterLoginTokenRenewedEvent;
import org.springframework.vault.authentication.event.LoginFailedEvent;
import org.springframework.vault.authentication.event.LoginTokenExpiredEvent;
import org.springframework.vault.authentication.event.LoginTokenRenewalFailedEvent;
import org.springframework.vault.support.VaultToken;

import static org.assertj.core.api.Assertions.assertThat;

class VaultSessionGuardTests {

    private final VaultDbCredentialsStatus status = new VaultDbCredentialsStatus();
    private final MutableClock clock = new MutableClock();
    private final VaultToken token = VaultToken.of("test-token");
    private final AtomicInteger newLogins = new AtomicInteger();

    private VaultSessionGuard guard(boolean retainOnIoError) {
        return new VaultSessionGuard(new StaticListableBeanFactory().getBeanProvider(SessionManager.class), status,
                retainOnIoError, clock, List.of(newLogins::incrementAndGet));
    }

    @Test
    void ioErrorKeepsTheToken() {
        VaultSessionGuard guard = guard(true);
        guard.onError(new LoginTokenRenewalFailedEvent(token,
                new VaultException("Cannot renew token", new IOException("wrapped", new SocketTimeoutException("Read timed out")))));
        assertThat(status.tokenState()).isEqualTo(VaultDbCredentialsStatus.TokenState.RENEWAL_FAILED);
        assertThat(status.tokenRenewalFailures()).isEqualTo(1);
        assertThat(status.tokenDrops()).isZero();
    }

    @Test
    void permissionErrorDropsTheToken() {
        VaultSessionGuard guard = guard(true);
        guard.onError(new LoginTokenRenewalFailedEvent(token, new VaultException("Status 403 Forbidden")));
        assertThat(status.tokenState()).isEqualTo(VaultDbCredentialsStatus.TokenState.DROPPED);
        assertThat(status.tokenDrops()).isEqualTo(1);
    }

    @Test
    void withoutTheGuardEveryErrorDrops() {
        VaultSessionGuard guard = guard(false);
        guard.onError(new LoginTokenRenewalFailedEvent(token, new VaultException("x", new IOException("down"))));
        assertThat(status.tokenState()).isEqualTo(VaultDbCredentialsStatus.TokenState.DROPPED);
    }

    @Test
    void loginRenewalAndExpiryAreRecorded() {
        VaultSessionGuard guard = guard(true);
        guard.onEvent(new AfterLoginEvent(token));
        guard.onEvent(new AfterLoginTokenRenewedEvent(token));
        assertThat(status.tokenLogins()).isEqualTo(1);
        assertThat(newLogins).hasValue(1);
        assertThat(status.tokenRenewals()).isEqualTo(1);
        assertThat(status.tokenState()).isEqualTo(VaultDbCredentialsStatus.TokenState.ACTIVE);

        guard.onEvent(new LoginTokenExpiredEvent(token));
        assertThat(status.tokenState()).isEqualTo(VaultDbCredentialsStatus.TokenState.DROPPED);

        guard.onError(new LoginFailedEvent("cert", new VaultException("Status 400 invalid certificate")));
        assertThat(status.tokenState()).isEqualTo(VaultDbCredentialsStatus.TokenState.LOGIN_FAILED);
        assertThat(status.tokenLoginFailures()).isEqualTo(1);
    }

    @Test
    void noSessionManagerIsFine() {
        guard(true).afterSingletonsInstantiated();
        assertThat(status.tokenState()).isEqualTo(VaultDbCredentialsStatus.TokenState.UNKNOWN);
    }
}
