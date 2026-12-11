package io.byteoasis.vault.dbcredentials;

import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;

/**
 * Points every {@link HikariDataSource} at a {@link VaultCredentialDataSource} before its pool starts,
 * so new physical connections always use the current Vault credentials. The bean stays a
 * HikariDataSource; nothing in the application has to change.
 */
class VaultCredentialHikariPostProcessor implements BeanPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(VaultCredentialHikariPostProcessor.class);

    private final ObjectProvider<StaticCredentialStore> store;
    private final ObjectProvider<VaultDbCredentialsStatus> status;

    VaultCredentialHikariPostProcessor(ObjectProvider<StaticCredentialStore> store,
                                       ObjectProvider<VaultDbCredentialsStatus> status) {
        this.store = store;
        this.status = status;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        if (bean instanceof HikariDataSource hikari && hikari.getDataSource() == null) {
            if (hikari.isRunning()) {
                log.warn("DataSource '{}' was started before Vault credentials could be attached; it keeps its "
                        + "startup credentials and will not follow rotations", beanName);
                return bean;
            }
            if (hikari.getJdbcUrl() == null) {
                throw new IllegalStateException("DataSource '" + beanName + "' needs spring.datasource.url so that "
                        + "connections can be opened with Vault credentials");
            }
            hikari.setDataSource(new VaultCredentialDataSource(hikari.getJdbcUrl(), hikari.getDriverClassName(),
                    hikari.getDataSourceProperties(), store::getObject, status.getObject()));
            hikari.setUsername(null);
            hikari.setPassword(null);
            log.info("DataSource '{}' opens connections with Vault static-role credentials", beanName);
        }
        return bean;
    }
}
