package com.example.demo;

import javax.sql.DataSource;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Profile;

@Configuration(proxyBeanMethods = false)
@Profile("vault")
class AuthRetryDataSourceConfig {

    /** Wraps the auto-configured DataSource. unwrap(HikariDataSource.class) still works through it. */
    @Bean
    static BeanPostProcessor authRetryDataSourcePostProcessor(ObjectProvider<VaultPoolUpdater> updater) {
        return new BeanPostProcessor() {
            @Override
            public Object postProcessAfterInitialization(Object bean, String beanName) {
                if (bean instanceof DataSource ds && !(bean instanceof AuthRetryDataSource)) {
                    return new AuthRetryDataSource(ds, updater);
                }
                return bean;
            }
        };
    }
}
