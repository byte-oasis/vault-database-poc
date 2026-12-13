package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

/**
 * Looks the application's own Vault token up once at startup ({@code auth/token/lookup-self}) and says what
 * will happen to it: whether it is renewable, periodic or capped, and whether the session-lifecycle
 * settings fit its period. Problems are logged as warnings, recorded for the health details, and can stop
 * the application ({@code vault.db-credentials.self-check.fail-on-warning=true}).
 *
 * <p>Runs before the web server starts. The token value itself ({@code data.id}) is never read into a
 * log line.
 */
public class TokenSelfCheck implements SmartInitializingSingleton {

    private static final Logger log = LoggerFactory.getLogger(TokenSelfCheck.class);

    private final ObjectProvider<VaultOperations> vault;
    private final Environment environment;
    private final VaultDbCredentialsStatus status;
    private final boolean failOnWarning;
    private final Clock clock;

    public TokenSelfCheck(ObjectProvider<VaultOperations> vault, Environment environment,
                          VaultDbCredentialsStatus status, boolean failOnWarning, Clock clock) {
        this.vault = vault;
        this.environment = environment;
        this.status = status;
        this.failOnWarning = failOnWarning;
        this.clock = clock;
    }

    @Override
    public void afterSingletonsInstantiated() {
        Settings settings = Settings.from(environment);
        TokenFacts facts;
        try {
            VaultResponse response = vault.getObject().read("auth/token/lookup-self");
            if (response == null || response.getData() == null) {
                throw new IllegalStateException("empty response");
            }
            facts = TokenFacts.from(response.getData());
        }
        catch (RuntimeException ex) {
            String warning = "Could not look up the Vault token (auth/token/lookup-self): " + ex.getMessage()
                    + ". Allow it in the application's policy: path \"auth/token/lookup-self\" { capabilities = [\"read\"] }";
            finish(List.of(warning));
            return;
        }
        status.markTokenActive(clock.instant());
        log.info("Vault token: {}", facts.describe(settings));
        settings.notes().forEach(note -> log.info("Vault login: {}", note));
        finish(evaluate(facts, settings));
    }

    private void finish(List<String> warnings) {
        status.recordSelfCheck(warnings);
        warnings.forEach(w -> log.warn("Vault token self-check: {}", w));
        if (!warnings.isEmpty() && failOnWarning) {
            throw new IllegalStateException("Vault token self-check failed (vault.db-credentials.self-check."
                    + "fail-on-warning=true): " + String.join(" | ", warnings));
        }
    }

    /** Pure rules, so they can be tested without Vault. */
    static List<String> evaluate(TokenFacts token, Settings settings) {
        List<String> warnings = new ArrayList<>();
        if (!settings.lifecycleEnabled()) {
            warnings.add("spring.cloud.vault.session.lifecycle.enabled=false: the token is never renewed and the "
                    + "application stops working when it expires");
        }
        if (settings.databaseConfigImport()) {
            warnings.add("spring.cloud.vault.database.enabled=true: Spring Cloud Vault requests its own database "
                    + "credentials at startup and cannot replace them at max TTL. Turn it off; this starter issues "
                    + "and rotates the credentials");
        }
        if (token.neverExpires()) {
            warnings.add("the token never expires (root token or ttl 0): fine for local development only");
            return warnings;
        }
        if ("batch".equals(token.type())) {
            warnings.add("batch token: it cannot be renewed, so the application logs in again every "
                    + human(token.creationTtl()));
        }
        else if (!token.renewable()) {
            warnings.add("the token is not renewable: the application logs in again every " + human(token.creationTtl()));
        }
        if (!token.explicitMaxTtl().isZero()) {
            warnings.add("the token has an explicit max TTL of " + human(token.explicitMaxTtl())
                    + ": renewals cannot take it past that, then the application must log in again");
        }
        if (token.period().isZero() && token.renewable()) {
            warnings.add("the token is not periodic: renewals are capped by the role's token_max_ttl (or the "
                    + "system max TTL), then the application must log in again. Set token_period on the role");
        }
        Duration base = token.period().isZero() ? token.creationTtl() : token.period();
        if (!base.isZero()) {
            if (settings.expiryThreshold().compareTo(base) >= 0) {
                warnings.add("spring.cloud.vault.session.lifecycle.expiry-threshold (" + human(settings.expiryThreshold())
                        + ") is not below the token's " + (token.period().isZero() ? "TTL" : "period") + " ("
                        + human(base) + "): every renewal drops the token and forces a new login");
            }
            if (settings.refreshBeforeExpiry().compareTo(base) >= 0) {
                warnings.add("spring.cloud.vault.session.lifecycle.refresh-before-expiry (" + human(settings.refreshBeforeExpiry())
                        + ") is not below the token's " + (token.period().isZero() ? "TTL" : "period") + " ("
                        + human(base) + "): the token is renewed every second");
            }
        }
        if (settings.expiryThreshold().compareTo(settings.refreshBeforeExpiry()) <= 0) {
            warnings.add("spring.cloud.vault.session.lifecycle.expiry-threshold should be greater than "
                    + "refresh-before-expiry, so a token about to run out is replaced before it expires");
        }
        return warnings;
    }

    static String human(Duration d) {
        if (d.isZero()) {
            return "0s";
        }
        return d.toString().substring(2).toLowerCase();
    }

    /** The parts of a lookup-self response the check needs. The token value is not kept. */
    record TokenFacts(String type, boolean renewable, Duration ttl, Duration creationTtl, Duration period,
                      Duration explicitMaxTtl, String path, boolean hasExpireTime) {

        static TokenFacts from(Map<String, Object> data) {
            return new TokenFacts(
                    (data.get("type") instanceof String s) ? s : "service",
                    Boolean.TRUE.equals(data.get("renewable")),
                    seconds(data.get("ttl")),
                    seconds(data.get("creation_ttl")),
                    seconds(data.get("period")),
                    seconds(data.get("explicit_max_ttl")),
                    (data.get("path") instanceof String s) ? s : "",
                    data.get("expire_time") != null);
        }

        boolean neverExpires() {
            return ttl.isZero() && !hasExpireTime;
        }

        String describe(Settings settings) {
            if (neverExpires()) {
                return "type=" + type + ", path=" + path + ", never expires";
            }
            Duration base = period.isZero() ? creationTtl : period;
            Duration every = base.minus(settings.refreshBeforeExpiry());
            return "type=" + type + ", path=" + path + ", renewable=" + renewable
                    + (period.isZero() ? ", not periodic" : ", period=" + human(period))
                    + ", ttl left=" + human(ttl)
                    + (explicitMaxTtl.isZero() ? "" : ", explicit max ttl=" + human(explicitMaxTtl))
                    + (renewable && settings.lifecycleEnabled() && !every.isNegative() && !every.isZero()
                            ? ", renewed about every " + human(every) : "");
        }

        private static Duration seconds(Object value) {
            if (value instanceof Number n) {
                return Duration.ofSeconds(n.longValue());
            }
            if (value instanceof String s && !s.isBlank()) {
                try {
                    return Duration.ofSeconds(Long.parseLong(s.trim()));
                }
                catch (NumberFormatException ignored) {
                    return Duration.ZERO;
                }
            }
            return Duration.ZERO;
        }
    }

    /** The Spring Cloud Vault settings the check compares the token with. */
    record Settings(boolean lifecycleEnabled, Duration refreshBeforeExpiry, Duration expiryThreshold,
                    String authentication, boolean appRoleSecretIdConfigured, boolean databaseConfigImport) {

        static Settings from(Environment env) {
            Binder binder = Binder.get(env);
            String lifecycle = "spring.cloud.vault.session.lifecycle.";
            // Defaults are Spring Cloud Vault's own (VaultProperties.SessionLifecycle).
            return new Settings(
                    binder.bind(lifecycle + "enabled", Boolean.class).orElse(true),
                    binder.bind(lifecycle + "refresh-before-expiry", Duration.class).orElse(Duration.ofSeconds(5)),
                    binder.bind(lifecycle + "expiry-threshold", Duration.class).orElse(Duration.ofSeconds(7)),
                    binder.bind("spring.cloud.vault.authentication", String.class).orElse("TOKEN").toUpperCase(),
                    binder.bind("spring.cloud.vault.app-role.secret-id", String.class)
                            .map(String::isBlank).map(blank -> !blank).orElse(false),
                    binder.bind("spring.cloud.vault.database.enabled", Boolean.class).orElse(false));
        }

        List<String> notes() {
            if ("APPROLE".equals(authentication) && appRoleSecretIdConfigured) {
                return List.of("AppRole with a configured secret ID: any new login (after a restart, or after "
                        + "the token is dropped) uses that same secret ID, so give it secret_id_num_uses=0 and a "
                        + "secret_id_ttl longer than the application runs, or use CERT authentication. Database "
                        + "leases belong to the token, so every new login also means new database credentials");
            }
            return List.of();
        }
    }
}
