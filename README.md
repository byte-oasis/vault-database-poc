# Vault static-role database credentials for Spring Boot 4.2

A Spring Boot starter that keeps a Hikari connection pool working when HashiCorp Vault rotates the
password of a **database static role**, plus a demo app and an end-to-end test that proves it.

[![build](https://github.com/byte-oasis/vault-database-poc/actions/workflows/build.yml/badge.svg)](https://github.com/byte-oasis/vault-database-poc/actions/workflows/build.yml)

| | Version |
|---|---|
| Spring Boot | 4.2.0 |
| Spring Cloud | 2026.0.0 (Spring Cloud Vault 5.1) |
| Java | 21 |
| Tested against | Vault 1.20, PostgreSQL 17 |

## Why this exists

`spring-cloud-starter-vault-config` and `spring-cloud-vault-config-databases` read the credentials
**once, at startup**. Vault returns static-role credentials without a renewable lease, so Spring's lease
lifecycle never reads them again, and Hikari keeps the old password. After Vault rotates it, every new
connection fails with `28P01 password authentication failed` until the app restarts. Spring Vault has
declined to add this ([spring-vault#645](https://github.com/spring-projects/spring-vault/issues/645));
see also [spring-cloud-vault#938](https://github.com/spring-cloud/spring-cloud-vault/issues/938).

## How it works

```mermaid
sequenceDiagram
    participant H as Hikari pool
    participant D as VaultCredentialDataSource
    participant S as StaticCredentialStore
    participant V as Vault
    participant P as PostgreSQL

    H->>D: new physical connection needed
    D->>S: current credentials
    S-->>D: username, password (cached)
    D->>P: connect
    Note over S,V: Scheduler: re-read at ttl + 2 s (at least every 5 min)
    S->>V: read static-creds/<role>
    V-->>S: new password after rotation
    Note over D,P: Forced rotation before the scheduler noticed
    D->>P: connect with old password
    P-->>D: 28P01 refused
    D->>S: re-read (at most every 10 s)
    S->>V: read static-creds/<role>
    D->>P: connect once more, succeeds
```

1. **Credentials per connection.** The starter points Spring Boot's `HikariDataSource` at a small
   `VaultCredentialDataSource` before the pool starts. Hikari still manages the pool; every **new** physical
   connection is opened with whatever credentials are current. Open connections are unaffected by a rotation
   (PostgreSQL doesn't drop sessions when a password changes).
2. **Scheduled re-read.** Vault's `static-creds` response includes `ttl`, the seconds until the next rotation.
   The scheduler re-reads 2 s after it, so new connections never try an old password.
3. **Re-read on refusal.** If the database refuses the credentials (SQLState class `28`), Vault is re-read and
   the connection is tried once more. This covers forced rotations (`rotate-role`) and clock skew. Re-reads after
   a refusal are limited to one per 10 s.

The bean is still a `HikariDataSource`; application code doesn't change.

## Use it in an application

```xml
<dependency>
  <groupId>io.byteoasis.vault</groupId>
  <artifactId>vault-db-credentials-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
```

It brings `spring-cloud-starter-vault-config` and `spring-cloud-vault-config-databases`. The latter reads the
credentials once during startup through `spring.config.import: vault://`, so the app fails fast if Vault is
unreachable; from then on the starter takes over. Existing Spring Cloud Vault database settings keep working.

```yaml
spring:
  config:
    import: vault://
  cloud:
    vault:
      uri: https://vault.example.internal:8200
      namespace: <your-namespace>          # if you use namespaces
      authentication: APPROLE
      app-role:
        role-id: ${VAULT_ROLE_ID}
        secret-id: ${VAULT_SECRET_ID}      # supplied at runtime, never committed
      kv:
        enabled: false
      database:
        enabled: true                      # these four switch the starter on
        backend: database                  # your database secrets engine mount
        role: <static-role-name>
        static-role: true
  datasource:
    url: jdbc:postgresql://db.example.internal:5432/app?sslmode=verify-full
    # no username / password: they come from Vault
```

Optional tuning (defaults shown):

| Property | Default | Meaning |
|---|---|---|
| `vault.db-credentials.read-after-rotation` | `2s` | Re-read this long after the rotation Vault announced |
| `vault.db-credentials.max-check-interval` | `5m` | Re-read at least this often |
| `vault.db-credentials.min-reread-interval` | `10s` | After a refused login, re-read Vault at most this often |
| `vault.db-credentials.retry-interval` | `30s` | Wait before retrying when Vault can't be read |

The Vault policy for the application needs only `read` on `<backend>/static-creds/<role>`.

## Run the demo

Requires Docker and Java 21.

```bash
cd demo-app
docker compose up -d
./scripts/setup-local.sh                         # static role rotating every 60 s
cd .. && mvn -pl demo-app -am spring-boot:run
curl localhost:8080/whoami                       # keeps answering across rotations
```

Watch the log for `Picked up rotated database credentials from Vault`. Force a rotation at any time:

```bash
docker compose -f demo-app/docker-compose.yml exec -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN=root \
  vault vault write -f database/rotate-role/app-static
curl localhost:8080/whoami
```

## Tests

```bash
mvn verify
```

- **Starter unit tests:** credential store, retry on refusal (with a fake JDBC driver), scheduling.
- **`VaultRotationIntegrationTests`** (demo-app): starts Vault and PostgreSQL in Docker, then checks that new
  connections work after a scheduled rotation and after a forced one. Skipped when Docker isn't available.
  GitHub Actions runs both on every push.

## Limits

- **Static roles only.** Dynamic roles (`creds/`) are not handled by this starter.
- **Hikari only**, which is Spring Boot's default pool.
- One static role per application (the one in `spring.cloud.vault.database.role`).
- Vault login, token renewal and namespaces are Spring Cloud Vault's job; this starter only reads `static-creds`.

## History

Earlier design work (AAP deployment, Secret ID handling, systemd units, migration guide) was removed in this
clean version. It is still in the git history at commit `505bdc4`.
