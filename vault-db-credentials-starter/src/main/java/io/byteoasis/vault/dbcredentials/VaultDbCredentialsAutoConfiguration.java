package io.byteoasis.vault.dbcredentials;

import java.time.Clock;

import com.zaxxer.hikari.HikariDataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.vault.authentication.SessionManager;
import org.springframework.vault.core.VaultOperations;

/**
 * Active when {@code spring.cloud.vault.database.enabled=true} and {@code spring.cloud.vault.database.static-role=true}.
 *
 * <ul>
 * <li>Credentials: a {@link StaticCredentialStore}, a {@link CredentialRefreshScheduler} and a post-processor
 * that makes every {@link HikariDataSource} open connections with the store's current credentials.</li>
 * <li>Session: {@link VaultSessionGuard} (keeps the token on I/O errors, records login/renewal events) and
 * {@link TokenSelfCheck} (looks the token up once at startup).</li>
 * <li>Observability, when the classes are present: a {@code vaultDbCredentials} health contributor and
 * Micrometer meters.</li>
 * </ul>
 */
@AutoConfiguration
@ConditionalOnClass({ HikariDataSource.class, VaultOperations.class })
@ConditionalOnProperty(prefix = "spring.cloud.vault.database", name = { "enabled", "static-role" }, havingValue = "true")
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
    StaticCredentialStore vaultStaticCredentialStore(ObjectProvider<VaultOperations> vault, Environment env,
                                                     VaultDbCredentialsProperties properties,
                                                     VaultDbCredentialsStatus status) {
        String backend = env.getProperty("spring.cloud.vault.database.backend", "database");
        String role = env.getRequiredProperty("spring.cloud.vault.database.role");
        return new StaticCredentialStore(
                new VaultStaticCredentialFetcher(vault::getObject, backend + "/static-creds/" + role, CLOCK),
                properties.minRereadInterval(), CLOCK, status);
    }

    @Bean
    @ConditionalOnMissingBean
    CredentialRefreshScheduler vaultCredentialRefreshScheduler(StaticCredentialStore store,
                                                               VaultDbCredentialsProperties properties) {
        return new CredentialRefreshScheduler(store, properties);
    }

    @Bean
    static BeanPostProcessor vaultCredentialHikariPostProcessor(ObjectProvider<StaticCredentialStore> store,
                                                                ObjectProvider<VaultDbCredentialsStatus> status) {
        return new VaultCredentialHikariPostProcessor(store, status);
    }

    @Bean
    @ConditionalOnMissingBean
    VaultSessionGuard vaultSessionGuard(ObjectProvider<SessionManager> sessionManager, VaultDbCredentialsStatus status,
                                        VaultDbCredentialsProperties properties) {
        return new VaultSessionGuard(sessionManager, status, properties.session().retainTokenOnIoError(), CLOCK);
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
        VaultDbCredentialsHealthIndicator vaultDbCredentialsHealthIndicator(VaultDbCredentialsStatus status,
                                                                            VaultDbCredentialsProperties properties) {
            return new VaultDbCredentialsHealthIndicator(status, properties.health().maxStaleness(), CLOCK);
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
