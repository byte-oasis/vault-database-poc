package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.util.List;

import com.zaxxer.hikari.HikariDataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.core.VaultOperations;

/**
 * Active when {@code vault.db-credentials.role} is set.
 *
 * <ul>
 * <li>Credentials: a {@link DbCredentialManager} that issues, renews and rotates the dynamic credentials;
 * a post-processor that makes every {@link HikariDataSource} log in with them; a {@link HikariPoolEvictor}
 * that retires the previous user's connections after a rotation.</li>
 * <li>Session: {@link VaultSessionGuard} (keeps the token on I/O errors, records login/renewal events, triggers
 * a rotation after a new login) and {@link TokenSelfCheck} (looks the token up once at startup).</li>
 * <li>Observability, when the classes are present: a {@code vaultDbCredentials} health contributor and
 * Micrometer meters.</li>
 * </ul>
 */
@AutoConfiguration
@ConditionalOnClass({ HikariDataSource.class, VaultOperations.class })
@ConditionalOnProperty(prefix = "vault.db-credentials", name = "role")
@EnableConfigurationProperties(VaultDbCredentialsProperties.class)
public class VaultDbCredentialsAutoConfiguration {

    private static final Clock CLOCK = Clock.systemUTC();

    @Bean
    @ConditionalOnMissingBean
    VaultDbCredentialsStatus vaultDbCredentialsStatus() {
        return new VaultDbCredentialsStatus();
    }

    @Bean
    @ConditionalOnMissingBean
    DbLeaseClient vaultDbLeaseClient(ObjectProvider<VaultOperations> vault, VaultDbCredentialsProperties properties) {
        return new VaultDbLeaseClient(vault::getObject, properties.backend(), properties.role());
    }

    @Bean
    @ConditionalOnMissingBean
    DbCredentialManager vaultDbCredentialManager(DbLeaseClient client, VaultDbCredentialsProperties properties,
                                                 VaultDbCredentialsStatus status,
                                                 ObjectProvider<HikariDataSource> dataSources) {
        return new DbCredentialManager(client, CLOCK, status, properties.rotateBefore(), properties.retryInterval(),
                properties.minRotateInterval(), List.of(new HikariPoolEvictor(dataSources)));
    }

    /** Gets the first credentials before the web server starts, and runs the schedule while the context runs. */
    @Bean
    SmartLifecycle vaultDbCredentialLifecycle(DbCredentialManager manager, VaultDbCredentialsProperties properties) {
        return new SmartLifecycle() {
            private volatile boolean running;

            @Override
            public void start() {
                manager.start();
                running = true;
            }

            @Override
            public void stop() {
                manager.stop(properties.revokeOnShutdown());
                running = false;
            }

            @Override
            public boolean isRunning() {
                return running;
            }

            @Override
            public int getPhase() {
                // early: before the web server starts, and stopped (revoked) after it has stopped
                return Integer.MIN_VALUE + 1000;
            }
        };
    }

    @Bean
    static BeanPostProcessor vaultCredentialHikariPostProcessor(ObjectProvider<CredentialSource> source,
                                                                ObjectProvider<VaultDbCredentialsStatus> status) {
        return new VaultCredentialHikariPostProcessor(source, status);
    }

    @Bean
    @ConditionalOnMissingBean
    VaultSessionGuard vaultSessionGuard(ObjectProvider<SessionManager> sessionManager, VaultDbCredentialsStatus status,
                                        VaultDbCredentialsProperties properties, DbCredentialManager manager) {
        return new VaultSessionGuard(sessionManager, status, properties.session().retainTokenOnIoError(), CLOCK,
                List.of(manager::onNewVaultLogin));
    }

    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "vault.db-credentials.self-check", name = "enabled", matchIfMissing = true)
    TokenSelfCheck vaultTokenSelfCheck(ObjectProvider<VaultOperations> vault, Environment env,
                                       VaultDbCredentialsStatus status, VaultDbCredentialsProperties properties) {
        return new TokenSelfCheck(vault, env, status, properties.selfCheck().failOnWarning(), CLOCK);
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "org.springframework.boot.health.contributor.HealthIndicator")
    @ConditionalOnProperty(prefix = "vault.db-credentials.health", name = "enabled", matchIfMissing = true)
    static class HealthConfiguration {

        @Bean
        @ConditionalOnMissingBean(name = "vaultDbCredentialsHealthIndicator")
        VaultDbCredentialsHealthIndicator vaultDbCredentialsHealthIndicator(VaultDbCredentialsStatus status) {
            return new VaultDbCredentialsHealthIndicator(status, CLOCK);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnClass(name = "io.micrometer.core.instrument.binder.MeterBinder")
    static class MetricsConfiguration {

        @Bean
        @ConditionalOnMissingBean
        VaultDbCredentialsMetrics vaultDbCredentialsMetrics(VaultDbCredentialsStatus status) {
            return new VaultDbCredentialsMetrics(status, CLOCK);
        }
    }
}
