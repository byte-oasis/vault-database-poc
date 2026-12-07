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

## Seeing the refresh events (DEV test)
1. Run the app and watch the log for `Vault lease event: <EventClass> path=... mode=...`.
2. Force a rotation: `docker compose exec -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN=root vault vault write -f database/rotate-role/demo-static`
3. Note which event arrives and how many seconds after the rotation. If your version publishes a dedicated
   rotated event, add it to `VaultCredentialRefresher`.
4. Auth-failure retry: rotate, then call `/whoami` before the next lease event. A failed connect logs
   `DB authentication failed; retrying once ...` and then succeeds. Re-reads are rate limited to one per 10s.

Notes: the retry only applies to static roles (re-reading dynamic creds would create another account), and the
failing call first waits for Hikari's `connection-timeout` (5s here). Neither class has been compiled or run.
