package io.byteoasis.vault.dbcredentials;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

/** Reads {@code <backend>/static-creds/<role>} from Vault. */
public class VaultStaticCredentialFetcher implements CredentialFetcher {

    private final Supplier<VaultOperations> vault;
    private final String path;
    private final Clock clock;

    public VaultStaticCredentialFetcher(Supplier<VaultOperations> vault, String path, Clock clock) {
        this.vault = vault;
        this.path = path;
        this.clock = clock;
    }

    public String path() {
        return path;
    }

    @Override
    public StaticCredentials fetch() {
        VaultResponse response = vault.get().read(path);
        Map<String, Object> data = (response != null) ? response.getData() : null;
        if (data == null || !(data.get("username") instanceof String username)
                || !(data.get("password") instanceof String password)) {
            throw new IllegalStateException("Vault returned no static-role credentials at " + path);
        }
        long ttlSeconds = (data.get("ttl") instanceof Number n) ? n.longValue() : 0L;
        return new StaticCredentials(username, password, Duration.ofSeconds(Math.max(ttlSeconds, 0L)), clock.instant());
    }
}
