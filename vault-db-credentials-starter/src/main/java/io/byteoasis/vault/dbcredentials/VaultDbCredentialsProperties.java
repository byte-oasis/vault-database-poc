package io.byteoasis.vault.dbcredentials;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code vault.db-credentials.*}. Setting {@code role} switches the starter on. How the application logs in
 * to Vault comes from {@code spring.cloud.vault.*}.
 *
 * @param backend            mount path of the database secrets engine
 * @param role               dynamic role to read credentials from ({@code <backend>/creds/<role>})
 * @param rotateBefore       get new credentials once less than this is left on the lease (capped at a quarter of
 *                           the lease duration); this is how long old connections have to finish
 * @param retryInterval      wait before trying again when Vault can't be reached
 * @param minRotateInterval  after the database refuses a login, get new credentials at most this often
 * @param revokeOnShutdown   revoke the lease when the application stops, so Vault drops the user at once
 * @param session            how the Vault token is looked after
 * @param selfCheck          the token check made once at startup
 * @param health             the {@code vaultDbCredentials} health contributor
 */
@ConfigurationProperties("vault.db-credentials")
public record VaultDbCredentialsProperties(
        @DefaultValue("database") String backend,
        String role,
        @DefaultValue("10m") Duration rotateBefore,
        @DefaultValue("30s") Duration retryInterval,
        @DefaultValue("10s") Duration minRotateInterval,
        @DefaultValue("true") boolean revokeOnShutdown,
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

    /** @param enabled register the {@code vaultDbCredentials} health contributor (needs spring-boot-health) */
    public record Health(@DefaultValue("true") boolean enabled) {
    }
}
