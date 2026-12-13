package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.byteoasis.vault.dbcredentials.TokenSelfCheck.Settings;
import io.byteoasis.vault.dbcredentials.TokenSelfCheck.TokenFacts;

import static org.assertj.core.api.Assertions.assertThat;

class TokenSelfCheckTests {

    /** The recommended settings for a token with a 24h period. */
    private static final Settings RECOMMENDED = new Settings(true, Duration.ofHours(23), Duration.parse("PT23H5M"),
            "CERT", false, false);

    /** Spring Cloud Vault's defaults. */
    private static final Settings DEFAULTS = new Settings(true, Duration.ofSeconds(5), Duration.ofSeconds(7),
            "APPROLE", true, false);

    private static Map<String, Object> lookup(Object... keyValues) {
        Map<String, Object> data = new HashMap<>();
        data.put("id", "hvs.must-never-be-logged");
        data.put("type", "service");
        data.put("path", "auth/cert/login");
        data.put("expire_time", "2026-12-12T10:00:00Z");
        for (int i = 0; i < keyValues.length; i += 2) {
            data.put((String) keyValues[i], keyValues[i + 1]);
        }
        return data;
    }

    private static TokenFacts periodic24h() {
        return TokenFacts.from(lookup("renewable", true, "ttl", 86_000, "creation_ttl", 86_400, "period", 86_400,
                "explicit_max_ttl", 0));
    }

    @Test
    void periodicTokenWithRecommendedSettingsIsClean() {
        assertThat(TokenSelfCheck.evaluate(periodic24h(), RECOMMENDED)).isEmpty();
    }

    @Test
    void periodicTokenWithSpringDefaultsIsClean() {
        assertThat(TokenSelfCheck.evaluate(periodic24h(), DEFAULTS)).isEmpty();
    }

    @Test
    void nonPeriodicTokenIsReported() {
        TokenFacts facts = TokenFacts.from(lookup("renewable", true, "ttl", 3_600, "creation_ttl", 3_600));
        assertThat(TokenSelfCheck.evaluate(facts, DEFAULTS)).singleElement().asString().contains("not periodic");
    }

    @Test
    void explicitMaxTtlIsReported() {
        TokenFacts facts = TokenFacts.from(lookup("renewable", true, "ttl", 3_600, "creation_ttl", 3_600,
                "period", 3_600, "explicit_max_ttl", 86_400));
        assertThat(TokenSelfCheck.evaluate(facts, DEFAULTS)).singleElement().asString().contains("explicit max TTL of 24h");
    }

    @Test
    void batchAndNonRenewableTokensAreReported() {
        TokenFacts batch = TokenFacts.from(lookup("type", "batch", "renewable", false, "ttl", 600, "creation_ttl", 600));
        assertThat(TokenSelfCheck.evaluate(batch, DEFAULTS)).anyMatch(w -> w.startsWith("batch token"));
        TokenFacts fixed = TokenFacts.from(lookup("renewable", false, "ttl", 600, "creation_ttl", 600));
        assertThat(TokenSelfCheck.evaluate(fixed, DEFAULTS)).anyMatch(w -> w.contains("not renewable"));
    }

    @Test
    void thresholdsThatDoNotFitThePeriodAreReported() {
        TokenFacts oneHour = TokenFacts.from(lookup("renewable", true, "ttl", 3_600, "creation_ttl", 3_600,
                "period", 3_600));
        List<String> warnings = TokenSelfCheck.evaluate(oneHour, RECOMMENDED);
        assertThat(warnings).anyMatch(w -> w.contains("expiry-threshold (23h5m) is not below the token's period (1h)"));
        assertThat(warnings).anyMatch(w -> w.contains("refresh-before-expiry (23h)"));
    }

    @Test
    void thresholdMustExceedRefreshBeforeExpiry() {
        Settings inverted = new Settings(true, Duration.ofHours(2), Duration.ofHours(1), "CERT", false, false);
        assertThat(TokenSelfCheck.evaluate(periodic24h(), inverted))
                .singleElement().asString().contains("should be greater than refresh-before-expiry");
    }

    @Test
    void rootTokenIsReportedAsDevelopmentOnly() {
        TokenFacts root = TokenFacts.from(lookup("path", "auth/token/root", "expire_time", null, "ttl", 0,
                "renewable", false));
        assertThat(TokenSelfCheck.evaluate(root, DEFAULTS)).singleElement().asString().contains("never expires");
    }

    @Test
    void disabledLifecycleIsReported() {
        Settings off = new Settings(false, Duration.ofSeconds(5), Duration.ofSeconds(7), "CERT", false, false);
        assertThat(TokenSelfCheck.evaluate(periodic24h(), off)).anyMatch(w -> w.contains("never renewed"));
    }

    @Test
    void springCloudVaultDatabaseImportIsReported() {
        Settings both = new Settings(true, Duration.ofHours(23), Duration.parse("PT23H5M"), "CERT", false, true);
        assertThat(TokenSelfCheck.evaluate(periodic24h(), both)).singleElement().asString()
                .contains("spring.cloud.vault.database.enabled=true");
    }

    @Test
    void descriptionNeverContainsTheToken() {
        String description = periodic24h().describe(RECOMMENDED);
        assertThat(description).doesNotContain("hvs.").contains("period=24h").contains("renewed about every 1h");
    }

    @Test
    void appRoleWithConfiguredSecretIdGetsANote() {
        assertThat(DEFAULTS.notes()).singleElement().asString().contains("secret_id_num_uses=0");
        assertThat(RECOMMENDED.notes()).isEmpty();
    }
}
