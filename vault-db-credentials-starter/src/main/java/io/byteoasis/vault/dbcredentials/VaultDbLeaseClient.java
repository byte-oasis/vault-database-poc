package io.byteoasis.vault.dbcredentials;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.function.Supplier;

import org.springframework.util.StringUtils;
import org.springframework.vault.client.VaultClientResponseException;
import org.springframework.vault.core.VaultOperations;
import org.springframework.vault.support.VaultResponse;

/** {@link DbLeaseClient} over Spring Vault's {@link VaultOperations} (so it uses the session token). */
public class VaultDbLeaseClient implements DbLeaseClient {

    private final Supplier<VaultOperations> vault;
    private final String credsPath;

    public VaultDbLeaseClient(Supplier<VaultOperations> vault, String backend, String role) {
        this.vault = vault;
        this.credsPath = backend + "/creds/" + role;
    }

    @Override
    public DbCredentials issue(Instant now) {
        VaultResponse response = vault.get().read(credsPath);
        if (response == null || response.getData() == null) {
            throw new IllegalStateException("No credentials at " + credsPath);
        }
        Map<String, Object> data = response.getData();
        Object username = data.get("username");
        Object password = data.get("password");
        if (username == null || password == null || !StringUtils.hasText(response.getLeaseId())) {
            throw new IllegalStateException(credsPath + " did not return username, password and a lease: is it a "
                    + "dynamic role? (static roles are read from static-creds and have no lease)");
        }
        Duration duration = Duration.ofSeconds(response.getLeaseDuration());
        return new DbCredentials(username.toString(), password.toString(), response.getLeaseId(), duration,
                response.isRenewable(), now, now, now.plus(duration));
    }

    @Override
    public Duration renew(String leaseId) {
        try {
            VaultResponse response = vault.get().write("sys/leases/renew", Map.of("lease_id", leaseId));
            if (response == null) {
                throw new IllegalStateException("Empty answer to lease renewal");
            }
            return Duration.ofSeconds(response.getLeaseDuration());
        }
        catch (RuntimeException ex) {
            VaultClientResponseException http = findHttp(ex);
            if (http != null && http.getStatusCode().value() == 400) {
                throw new LeaseGoneException("Vault cannot renew the lease: " + http.getMessage(), ex);
            }
            throw ex;
        }
    }

    @Override
    public void revoke(String leaseId) {
        vault.get().write("sys/leases/revoke", Map.of("lease_id", leaseId));
    }

    private static VaultClientResponseException findHttp(Throwable ex) {
        for (Throwable t = ex; t != null; t = (t.getCause() == t) ? null : t.getCause()) {
            if (t instanceof VaultClientResponseException http) {
                return http;
            }
        }
        return null;
    }
}
