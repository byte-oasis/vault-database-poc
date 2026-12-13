package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.vault.authentication.LifecycleAwareSessionManagerSupport;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.authentication.event.AfterLoginEvent;
import org.springframework.vault.authentication.event.AfterLoginTokenRenewedEvent;
import org.springframework.vault.authentication.event.AuthenticationErrorEvent;
import org.springframework.vault.authentication.event.AuthenticationEvent;
import org.springframework.vault.authentication.event.AuthenticationEventMulticaster;
import org.springframework.vault.authentication.event.LoginFailedEvent;
import org.springframework.vault.authentication.event.LoginTokenExpiredEvent;
import org.springframework.vault.authentication.event.LoginTokenRenewalFailedEvent;
import org.springframework.vault.support.LeaseStrategy;

/**
 * Looks after the Vault token that Spring Cloud Vault's session manager holds.
 *
 * <ul>
 * <li>Replaces Spring Vault's default {@code LeaseStrategy.dropOnError()} with
 * {@code LeaseStrategy.retainOnIoError()}: a renewal that fails because Vault was briefly unreachable keeps
 * the token and is tried again at the next scheduled renewal, instead of dropping the token and forcing a
 * new login (which needs a secret ID or certificate that may no longer be valid).</li>
 * <li>Listens to login and renewal events so they show up in the health details, the metrics and the logs,
 * and tells the {@link DbCredentialManager} about a new login: database leases belong to the token that
 * created them and are revoked with it, so new credentials are fetched under the new token.</li>
 * </ul>
 *
 * It only changes behaviour when the session manager is a {@link LifecycleAwareSessionManagerSupport}
 * ({@code spring.cloud.vault.session.lifecycle.enabled=true}, the default).
 */
public class VaultSessionGuard implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(VaultSessionGuard.class);

    private final ObjectProvider<SessionManager> sessionManager;
    private final VaultDbCredentialsStatus status;
    private final boolean retainTokenOnIoError;
    private final Clock clock;
    private final LeaseStrategy leaseStrategy;
    private final List<Runnable> onNewLogin;

    public VaultSessionGuard(ObjectProvider<SessionManager> sessionManager, VaultDbCredentialsStatus status,
                             boolean retainTokenOnIoError, Clock clock, List<Runnable> onNewLogin) {
        this.sessionManager = sessionManager;
        this.status = status;
        this.retainTokenOnIoError = retainTokenOnIoError;
        this.clock = clock;
        this.leaseStrategy = retainTokenOnIoError ? LeaseStrategy.retainOnIoError() : LeaseStrategy.dropOnError();
        this.onNewLogin = List.copyOf(onNewLogin);
    }

    @Override
    public void afterSingletonsInstantiated() {
        SessionManager manager = sessionManager.getIfAvailable();
        if (manager == null) {
            log.debug("No Vault SessionManager bean; nothing to guard");
            return;
        }
        if (manager instanceof LifecycleAwareSessionManagerSupport lifecycleAware) {
            if (retainTokenOnIoError) {
                lifecycleAware.setLeaseStrategy(leaseStrategy);
                log.info("Vault token renewal: keeping the token when a renewal fails with an I/O error");
            }
        }
        else {
            log.warn("Vault session manager {} does not renew its token "
                    + "(spring.cloud.vault.session.lifecycle.enabled=false?); the token will expire",
                    manager.getClass().getSimpleName());
        }
        if (manager instanceof AuthenticationEventMulticaster multicaster) {
            multicaster.addAuthenticationListener(this::onEvent);
            multicaster.addErrorListener(this::onError);
        }
    }

    void onEvent(AuthenticationEvent event) {
        if (event instanceof AfterLoginTokenRenewedEvent) {
            status.recordTokenRenewal(clock.instant());
            log.debug("Vault token renewed");
        }
        else if (event instanceof AfterLoginEvent) {
            status.recordLogin(clock.instant());
            log.info("Logged in to Vault");
            onNewLogin.forEach(Runnable::run);
        }
        else if (event instanceof LoginTokenExpiredEvent) {
            status.recordTokenDrop(clock.instant());
            log.warn("Vault token dropped: its TTL fell below spring.cloud.vault.session.lifecycle.expiry-threshold; "
                    + "the next Vault call logs in again");
        }
    }

    void onError(AuthenticationErrorEvent event) {
        if (event instanceof LoginTokenRenewalFailedEvent) {
            boolean dropped = leaseStrategy.shouldDrop(event.getException());
            status.recordTokenRenewalFailure(clock.instant(), dropped);
            if (dropped) {
                log.warn("Vault token renewal failed and the token was dropped; the next Vault call logs in again: {}",
                        rootMessage(event.getException()));
            }
            else {
                log.warn("Vault token renewal failed with an I/O error; keeping the token and trying again at the "
                        + "next scheduled renewal: {}", rootMessage(event.getException()));
            }
        }
        else if (event instanceof LoginFailedEvent) {
            status.recordLoginFailure(clock.instant());
            log.error("Vault login failed: {}", rootMessage(event.getException()));
        }
    }

    private static String rootMessage(Throwable ex) {
        Throwable root = ex;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName() + ": " + root.getMessage();
    }
}
