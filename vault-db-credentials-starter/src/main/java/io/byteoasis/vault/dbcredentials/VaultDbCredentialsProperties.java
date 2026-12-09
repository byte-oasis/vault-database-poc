package io.byteoasis.vault.dbcredentials;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Tuning for {@code vault.db-credentials.*}. Which role to read comes from
 * {@code spring.cloud.vault.database.backend} and {@code spring.cloud.vault.database.role}.
 *
 * @param readAfterRotation  how long after the expected rotation to re-read Vault
 * @param maxCheckInterval   re-read at least this often (covers forced rotations and clock skew)
 * @param minRereadInterval  after an authentication failure, re-read Vault at most this often
 * @param retryInterval      wait before trying again when Vault can't be read
 */
@ConfigurationProperties("vault.db-credentials")
public record VaultDbCredentialsProperties(
        @DefaultValue("2s") Duration readAfterRotation,
        @DefaultValue("5m") Duration maxCheckInterval,
        @DefaultValue("10s") Duration minRereadInterval,
        @DefaultValue("30s") Duration retryInterval) {
}
