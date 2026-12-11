package io.byteoasis.vault.dbcredentials;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Tuning for {@code vault.db-credentials.*}. Which role to read comes from
 * {@code spring.cloud.vault.database.backend} and {@code spring.cloud.vault.database.role}; how the
 * application logs in to Vault comes from {@code spring.cloud.vault.*}.
 *
 * @param readAfterRotation  how long after the expected rotation to re-read Vault
 * @param maxCheckInterval   re-read at least this often (covers forced rotations and clock skew)
 * @param minRereadInterval  after an authentication failure, re-read Vault at most this often
 * @param retryInterval      wait before trying again when Vault can't be read
 * @param session            how the Vault token is looked after
 * @param selfCheck          the token check made once at startup
 * @param health             the {@code vaultDbCredentials} health contributor
 */
@ConfigurationProperties("vault.db-credentials")
public record VaultDbCredentialsProperties(
        @DefaultValue("2s") Duration readAfterRotation,
        @DefaultValue("5m") Duration maxCheckInterval,
        @DefaultValue("10s") Duration minRereadInterval,
        @DefaultValue("30s") Duration retryInterval,
        @DefaultValue Session session,
        @DefaultValue SelfCheck selfCheck,
        @DefaultValue Health health) {

    /**
     * @param retainTokenOnIoError keep the Vault token when a renewal fails with an I/O error (Vault briefly
     *                             unreachable) and try again at the next renewal, instead of Spring Vault's
     *                             default of dropping it and logging in again
     */
    public record Session(@DefaultValue("true") boolean retainTokenOnIoError) {
    }

    /**
     * @param enabled        look the token up once at startup and log what will happen to it
     * @param failOnWarning  stop the application when the check finds a problem (recommended in pre-production)
     */
    public record SelfCheck(@DefaultValue("true") boolean enabled, @DefaultValue("false") boolean failOnWarning) {
    }

    /**
     * @param enabled       register the {@code vaultDbCredentials} health contributor (needs spring-boot-health)
     * @param maxStaleness  report DOWN when Vault has not been read successfully for this long
     */
    public record Health(@DefaultValue("true") boolean enabled, @DefaultValue("15m") Duration maxStaleness) {
    }

    /** Defaults, for tests and for code that builds the starter by hand. */
    public static VaultDbCredentialsProperties defaults() {
        return new VaultDbCredentialsProperties(Duration.ofSeconds(2), Duration.ofMinutes(5), Duration.ofSeconds(10),
                Duration.ofSeconds(30), new Session(true), new SelfCheck(true, false),
                new Health(true, Duration.ofMinutes(15)));
    }
}
