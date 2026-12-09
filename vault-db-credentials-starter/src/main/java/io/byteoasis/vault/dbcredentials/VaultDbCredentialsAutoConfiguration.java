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
import org.springframework.core.env.Environment;
import org.springframework.vault.core.VaultOperations;

/**
 * Active when {@code spring.cloud.vault.database.enabled=true} and {@code spring.cloud.vault.database.static-role=true}.
 */
@AutoConfiguration
@ConditionalOnClass({ HikariDataSource.class, VaultOperations.class })
@ConditionalOnProperty(prefix = "spring.cloud.vault.database", name = { "enabled", "static-role" }, havingValue = "true")
@EnableConfigurationProperties(VaultDbCredentialsProperties.class)
public class VaultDbCredentialsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    StaticCredentialStore vaultStaticCredentialStore(ObjectProvider<VaultOperations> vault, Environment env,
                                                     VaultDbCredentialsProperties properties) {
        String backend = env.getProperty("spring.cloud.vault.database.backend", "database");
        String role = env.getRequiredProperty("spring.cloud.vault.database.role");
        Clock clock = Clock.systemUTC();
        return new StaticCredentialStore(
                new VaultStaticCredentialFetcher(vault::getObject, backend + "/static-creds/" + role, clock),
                properties.minRereadInterval(), clock);
    }

    @Bean
    @ConditionalOnMissingBean
    CredentialRefreshScheduler vaultCredentialRefreshScheduler(StaticCredentialStore store,
                                                               VaultDbCredentialsProperties properties) {
        return new CredentialRefreshScheduler(store, properties);
    }

    @Bean
    static BeanPostProcessor vaultCredentialHikariPostProcessor(ObjectProvider<StaticCredentialStore> store) {
        return new VaultCredentialHikariPostProcessor(store);
    }
}
