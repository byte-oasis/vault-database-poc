# Spring Cloud Vault DB demo

## Run
```bash
docker compose up -d
./scripts/vault-setup.sh          # prints VAULT_ROLE_ID / VAULT_SECRET_ID; export them
mvn spring-boot:run               # static role (existing account, rotated every 60s)
curl localhost:8080/whoami

# dynamic accounts instead
VAULT_DB_STATIC=false VAULT_DB_ROLE=demo-dynamic mvn spring-boot:run
```

## What to observe
- Logs show "Applied new Vault DB credentials to pool" after each rotation or lease renewal.
- `/whoami` keeps working across rotations (static: same user; dynamic: user name changes).
- Stop Vault and the app keeps serving until the current credentials stop working.
- Rollback: `mvn spring-boot:run -Dspring-boot.run.profiles=legacy` (local only).

## Notes
- The dev Vault is HTTP and in-memory. Production needs TLS, the project namespace, and the approved auth method.
- Verify the Spring Cloud / Boot 4 versions in pom.xml against the compatibility table.
- `max-lifetime` must stay below the rotation period / lease TTL.

## How rotated passwords reach the pool

Spring Cloud Vault reads the credentials once at startup and never updates Hikari. What happens afterwards depends on
the role type:

| Role | Who re-reads | Class |
|---|---|---|
| Static (`static-creds`) | **A scheduler in the app.** A static-creds response has no renewable lease, so Spring's lease lifecycle never re-reads it and no lease event fires. The refresher reads `ttl` (seconds to the next rotation), re-reads 5 s after it, at least hourly, and applies changed credentials to Hikari. | `StaticDbCredentialRefresher` |
| Static, between rotation and re-read | The auth-failure retry: a `28xxx` error re-reads Vault and retries once (rate limited to one re-read per 10 s). | `AuthRetryDataSource`, `VaultPoolUpdater` |
| Dynamic (`creds`) | Spring's lease container renews the lease and publishes lease events; the listener applies new credentials. | `VaultCredentialRefresher` |

## Testing rotation (DEV)
1. Start the app with the static role and watch the log for `Rotated DB credentials picked up from ...`.
2. The demo's static role rotates every 60 s, so within about 65 s the refresher should log a pickup.
3. Force an early rotation: `docker compose exec -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN=root vault vault write -f database/rotate-role/demo-static`.
   The refresher only notices at its next check, so call `/whoami` straight away: a failed connect logs
   `DB authentication failed; retrying once ...` and then succeeds through the retry.
4. Without these classes, the symptom is `28P01 password authentication failed` once Hikari retires the
   connections it opened before the rotation (`max-lifetime`).

Notes: the retry applies only to static roles (re-reading dynamic creds would create another account), and the
failing call first waits for Hikari's `connection-timeout` (5 s here). None of the classes has been compiled yet:
build and test them before relying on them.
