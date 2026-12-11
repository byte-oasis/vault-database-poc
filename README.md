# Vault static-role database credentials for Spring Boot 4.2+

A Spring Boot starter that keeps a HikariCP pool working while HashiCorp Vault rotates the password of a
**database static role**, and keeps the application's own Vault token alive while it runs. An
application adds one dependency and a few properties; no code changes.

Versions: Spring Boot 4.2.0 · Spring Cloud 2026.0.0 (Spring Cloud Vault 5.1.0, Spring Vault 4.1.2) ·
HikariCP 7.1.0 · Java 21. Tested against Vault 1.20 and PostgreSQL 17.

```
vault-db-credentials-starter/   the starter (auto-configuration, no application code needed)
demo-app/                       a small app using it, docker compose, and the end-to-end tests
```

Contents: [Why a starter is needed](#1-why-a-starter-is-needed-source-inspection) ·
[Design](#2-design) · [Using it](#3-using-it) · [Vault-side settings](#4-vault-side-settings) ·
[Running the demo and the tests](#5-running-the-demo-and-the-tests) · [Out of scope](#6-out-of-scope)

---

## 1. Why a starter is needed (source inspection)

The starting point was a DEV finding: with only `spring-cloud-starter-vault-config` and
`spring-cloud-vault-config-databases` on the classpath and `static-role: true`, the application read the
password once at startup and never noticed when Vault rotated it. Reading the sources of the versions
above explains why, and also shows a second, quieter problem with the Vault token.

Links point at the exact tags: Spring Cloud Vault
[`v5.1.0`](https://github.com/spring-cloud/spring-cloud-vault/tree/v5.1.0), Spring Vault
[`4.1.2`](https://github.com/spring-projects/spring-vault/tree/4.1.2), HikariCP
[`HikariCP-7.1.0`](https://github.com/brettwooldridge/HikariCP/tree/HikariCP-7.1.0).

### 1.1 Static-role credentials have no lease, so nothing re-reads them

| Step | What the code does | Source |
|---|---|---|
| Path | With `static-role: true` the databases module reads `<backend>/static-creds/<role>` instead of `creds/` | [`VaultConfigDatabaseBootstrapConfiguration` L84–93](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config-databases/src/main/java/org/springframework/cloud/vault/config/databases/VaultConfigDatabaseBootstrapConfiguration.java#L84-L93) |
| Request type | A database backend is requested as `RequestedSecret.renewable(path)` (only KV-style "generic" secrets get `rotating`) | [`VaultConfigDataLoader` L341–353](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultConfigDataLoader.java#L341-L353) |
| Vault's answer | `static-creds` returns `lease_id: ""`, `lease_duration: 0`, `renewable: false`; the time to the next rotation is in `data.ttl` | Vault API |
| Lease decision | No lease id, and not a rotating generic secret ⇒ `Lease.none()` | [`SecretLeaseContainer` L484–492](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L484-L492) |
| Scheduling | Only renewable or rotate-only leases are scheduled; `Lease.none()` is neither, so **no timer is ever set** | [`SecretLeaseContainer` L494–500](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L494-L500) |
| Settings that look relevant | `min-renewal` / `expiry-threshold` of the lease container are only used when a renewal or rotation is scheduled | [`SecretLeaseContainer` L680+](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L680) |
| Property values | Even when a lease event does fire, the property source only updates its own map | [`LeaseAwareVaultPropertySource.handleLeaseEvent` L226](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/env/LeaseAwareVaultPropertySource.java#L226) |

Consequences:

* `spring.datasource.username/password` are filled once, at startup, and stay frozen.
* A `SecretLeaseContainer` listener (`SecretLeaseCreatedEvent`, `SecretLeaseExpiredEvent`, …) **never
  fires again** for a static role, so the usual "listen for the lease event and reset the pool" recipe
  does nothing.
* `data.ttl` reaches the environment as a frozen property too (`PropertyNameTransformer` only renames
  `username` and `password`), so it can't drive a timer either.
* The Spring Vault team declined to add static-role rotation
  ([spring-vault#645](https://github.com/spring-projects/spring-vault/issues/645), closed as not
  planned); the open request is
  [spring-cloud-vault#938](https://github.com/spring-cloud/spring-cloud-vault/issues/938).

### 1.2 Hikari asks its DataSource for every new connection

[`PoolBase` L373](https://github.com/brettwooldridge/HikariCP/blob/HikariCP-7.1.0/src/main/java/com/zaxxer/hikari/pool/PoolBase.java#L373):

```java
connection = (username == null) ? dataSource.getConnection() : dataSource.getConnection(username, password);
```

When Hikari is given a `DataSource` and **no username**, it calls `getConnection()` for each new physical
connection. That is the hook the starter uses: no proxying of the pool, no pool restarts. Changing the
`username/password` *properties* after startup, by contrast, has no effect on a running pool.

### 1.3 The database side

* PostgreSQL checks the password only when a connection is opened. Rotating it does **not** break open
  connections; only *new* connections need the new password.
* Vault's default PostgreSQL rotation statement sets no `VALID UNTIL`, so `rolvaliduntil` stays null and
  there is no second expiry to track.
* A rotation can happen outside the schedule (`database/rotate-role/<role>`, an operator, a PAM tool), so
  `data.ttl` alone is not enough; a connection refused with SQLState `28P01` must also lead to a re-read.
* `spring.datasource.hikari.max-lifetime` is a number of **milliseconds** (`1800000`); `20m` fails to bind.

### 1.4 The Vault token: one renewal attempt, then a fresh login

Every Vault call (including the static-role reads above) uses the session token held by
`LifecycleAwareSessionManager`. What happens to it over a long uptime:

| Behaviour | Source |
|---|---|
| The token is held in memory (`Optional<TokenWrapper>`); `getSessionToken()` logs in only when it is empty | [`LifecycleAwareSessionManager` L316–358](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManager.java#L316-L358) |
| After login, if the token is renewable, one renewal is scheduled at `lease_duration − refresh-before-expiry` (at least 1 s) | [`scheduleRenewal` L374](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManager.java#L374), [`FixedTimeoutRefreshTrigger.nextExecution` L299](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManagerSupport.java#L299) |
| Spring Cloud Vault defaults: `refresh-before-expiry = 5s`, `expiry-threshold = 7s` | [`VaultProperties` L1325, L1333](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultProperties.java#L1325-L1333) |
| Renewal is `POST auth/token/renew-self`; if the renewed TTL is ≤ `expiry-threshold` the token is dropped | [`doRenew` L285–313](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManager.java#L285-L313), [`isExpired` L170](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManagerSupport.java#L170) |
| If the renewal call fails, the `LeaseStrategy` decides whether to drop the token; the default is `dropOnError()` — **any** error drops it, and no retry is scheduled | [`tryRenewToken` L256–283](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManager.java#L256-L283), [`LifecycleAwareSessionManagerSupport` L81](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManagerSupport.java#L81) |
| A dropped token means the next Vault call logs in again **with the same configured credentials** (secret ID, certificate, …) | [`doGetSessionToken` L332](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManager.java#L332) |
| `retainOnIoError()` exists and keeps the token when the failure is an `IOException` anywhere in the cause chain; the setter is public | [`LeaseStrategy` L61](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/support/LeaseStrategy.java#L61), [`setLeaseStrategy` L139](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManagerSupport.java#L139) |
| Login and renewal publish events (`AfterLoginEvent`, `AfterLoginTokenRenewedEvent`, `LoginTokenRenewalFailedEvent`, `LoginTokenExpiredEvent`, `LoginFailedEvent`) to listeners registered on the session manager | `org.springframework.vault.authentication.event` |
| Spring Cloud Vault creates that session manager (`lifecycle.enabled=true`) and registers it as the `vaultSessionManager` bean | [`VaultConfiguration.createSessionManager` L186–197](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultConfiguration.java#L186-L197) |
| For CERT auth the key store is loaded once, when the Vault client is built | [`VaultConfiguration` L77–85](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultConfiguration.java#L77-L85) |

Consequences:

* A single network blip at renewal time costs the token. That is harmless **only if** a new login works
  at that moment.
* With AppRole and a secret ID that is single-use or short-lived (for example 5 minutes, delivered at
  deployment), the re-login fails and the application loses Vault for good, typically hours or days
  after startup.
* A token that is not periodic, or that has an `explicit_max_ttl`, will reach its cap whatever the
  application does, and then needs a login too.
* `expiry-threshold` larger than the token's period means every renewal drops the token: a login loop.
* The token is the identity Vault audits; logging in again also creates a new token per incident.

### 1.5 One configuration trap found while testing

`spring.cloud.vault.*` settings placed in a profile-specific file (`application-approle.yml`) were not
applied to the `spring.config.import: vault://` of `application.yml` in this repo's tests: the app logged
in with the TOKEN default instead. The Vault properties are bound when the import is resolved
([`VaultConfigDataLocationResolver` L100–143](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultConfigDataLocationResolver.java#L100-L143)).
Keep them in `application.yml`, environment variables or system properties.

---

## 2. Design

```mermaid
flowchart LR
  subgraph app[Application JVM]
    hikari[HikariDataSource<br/>unchanged bean] -->|each new connection| vcds[VaultCredentialDataSource]
    vcds -->|current creds| store[StaticCredentialStore]
    sched[CredentialRefreshScheduler<br/>ttl + 2 s, at least every 5 m] -->|refresh| store
    vcds -.->|28P01: re-read once| store
    store -->|static-creds read| vt[VaultTemplate]
    vt --> sm[vaultSessionManager<br/>Spring Cloud Vault]
    guard[VaultSessionGuard<br/>retainOnIoError + events] -.-> sm
    check[TokenSelfCheck<br/>lookup-self at startup] --> vt
    status[(VaultDbCredentialsStatus)]
    store -.-> status
    guard -.-> status
    check -.-> status
    status --> health[health: vaultDbCredentials]
    status --> meters[Micrometer meters]
  end
  vt -->|HTTPS| vault[(Vault)]
  vcds -->|JDBC| pg[(PostgreSQL)]
  vault -->|rotates password| pg
```

### 2.1 Credentials (what fixes 1.1–1.3)

| Component | Behaviour |
|---|---|
| `StaticCredentialStore` | Holds `{username, password, ttl, fetchedAt}` for one role. Thread-safe; never logs the password. `refresh()` re-reads; `refreshAfterAuthFailure()` re-reads at most once per `min-reread-interval`. |
| `VaultCredentialHikariPostProcessor` | Before the pool starts, gives every `HikariDataSource` a `VaultCredentialDataSource` and clears its username/password (1.2). Requires `spring.datasource.url`. The bean stays a `HikariDataSource`. |
| `VaultCredentialDataSource` | Opens each connection with the store's current credentials. On SQLState class `28` (e.g. `28P01`) it re-reads Vault and retries **once**; other errors are not retried. |
| `CredentialRefreshScheduler` | After startup, re-reads at `ttl + read-after-rotation` (just after the scheduled rotation), never waiting longer than `max-check-interval`; on a Vault error retries every `retry-interval`. One daemon thread. |

The startup read still goes through `spring.config.import: vault://`, so an application fails fast if
Vault or the role is not reachable. Existing connections are left alone; `max-lifetime` replaces them
over time, and they log in with the current password.

### 2.2 Token care (what fixes 1.4)

| Component | Behaviour |
|---|---|
| `VaultSessionGuard` | Sets `LeaseStrategy.retainOnIoError()` on the `vaultSessionManager`: an I/O error during renewal keeps the token, and since the outcome is "renewable error", Spring Vault schedules the next renewal as usual. A 4xx (token revoked, permission denied) still drops it. It also listens to the login/renewal events and records them for health, metrics and logs. |
| `TokenSelfCheck` | Before the web server starts, reads `auth/token/lookup-self` and checks: batch / non-renewable token, not periodic, `explicit_max_ttl` set, root/non-expiring token, `expiry-threshold` or `refresh-before-expiry` not below the period, `expiry-threshold ≤ refresh-before-expiry`, lifecycle disabled. Logs one summary line (never the token), records warnings, and fails startup when `self-check.fail-on-warning=true`. For AppRole with a configured secret ID it also logs what a re-login will need. |

Early renewal is configuration, not code: with a 24 h period, `refresh-before-expiry: 23h` and
`expiry-threshold: 23h5m` renew about every hour. Combined with `retainOnIoError`, a Vault outage of up
to ~23 hours costs no login at all.

### 2.3 Observability

* **Health** `vaultDbCredentials` (when `spring-boot-health` / actuator is present): `UP` while the last
  successful Vault read is younger than `health.max-staleness`; `DOWN` when older, or when nothing could
  be read; `UNKNOWN` before the first read. Details: username, last read, ttl, rotations picked up,
  retries, last error, token state (`ACTIVE`, `RENEWAL_FAILED`, `DROPPED`, `LOGIN_FAILED`), counts and
  self-check warnings. It never calls Vault. Keep it out of the liveness group: open connections keep
  working while Vault is unreachable.
* **Metrics** (when Micrometer is present): `vault.db.credentials.reads`, `.read.failures`,
  `.rotations`, `.auth.retries`, `.last.read.age` (seconds); `vault.token.logins`, `.login.failures`,
  `.renewals`, `.renewal.failures`, `.drops`. Useful alerts: `vault.db.credentials.last.read.age >
  900`, any increase of `vault.token.drops` or `vault.token.login.failures`.

### 2.4 Behaviour by situation

| Situation | What happens |
|---|---|
| Startup | Config import logs in and reads the role (fails fast). Self-check runs. The pool is switched to the Vault-backed DataSource. The scheduler starts. |
| Scheduled rotation | About 2 s after the rotation the scheduler reads the new password; new connections use it; old ones keep working until `max-lifetime`. |
| Forced rotation | The first new connection gets `28P01`, the store re-reads Vault, the retry succeeds (`auth.retries` +1). |
| Vault down for minutes | Reads fail and are retried every 30 s; pooled and new connections keep using the last password; health turns `DOWN` after 15 min. A renewal falling in the outage keeps the token. |
| Token revoked / policy changed | Renewal or read gets 403; the token is dropped and the next call logs in again. With CERT auth this just works; with AppRole it needs a reusable secret ID. |
| Token near `explicit_max_ttl` / non-periodic cap | Renewed TTL falls under `expiry-threshold` ⇒ dropped ⇒ new login. The self-check warns about this at startup. |

---

## 3. Using it

### 3.1 Dependency

```xml
<dependency>
  <groupId>io.byteoasis.vault</groupId>
  <artifactId>vault-db-credentials-starter</artifactId>
  <version>0.1.0-SNAPSHOT</version>
</dependency>
<!-- optional: health contributor and metrics -->
<dependency>
  <groupId>org.springframework.boot</groupId>
  <artifactId>spring-boot-starter-actuator</artifactId>
</dependency>
```

The starter brings `spring-cloud-starter-vault-config` and `spring-cloud-vault-config-databases`; import
the Spring Cloud BOM `2026.0.0`.

### 3.2 Configuration — CERT authentication (recommended for VMs)

No secret has to be delivered to the host: the host's certificate is the credential, and a re-login
always works while the certificate is valid.

```yaml
spring:
  config:
    import: vault://
  cloud:
    vault:
      uri: https://vault.example.internal:8200
      namespace: <your-namespace>             # Vault Enterprise only
      authentication: CERT
      ssl:
        key-store: file:/etc/<app>/vault-client.p12
        key-store-password: ${VAULT_KEYSTORE_PASSWORD}
        trust-store: file:/etc/<app>/vault-ca.p12
        trust-store-password: ${VAULT_TRUSTSTORE_PASSWORD}
        cert-auth-path: cert
        role: <cert-role>
      session:
        lifecycle:
          refresh-before-expiry: 23h          # token period 24h -> renew about every hour
          expiry-threshold: 23h5m
      kv:
        enabled: false
      database:
        enabled: true                         # these two switch the starter on
        static-role: true
        backend: <database-mount>
        role: <static-role>
  datasource:
    url: jdbc:postgresql://db.example.internal:5432/<db>   # no username / password
    hikari:
      max-lifetime: 1800000                   # milliseconds

vault:
  db-credentials:
    self-check:
      fail-on-warning: true                   # recommended outside production
```

The key store is read at startup (1.4): renewing the certificate file needs an application restart.

### 3.3 Configuration — AppRole

Same as above, with:

```yaml
spring:
  cloud:
    vault:
      authentication: APPROLE
      app-role:
        role-id: ${VAULT_ROLE_ID}
        secret-id: ${VAULT_SECRET_ID}
        app-role-path: approle
```

The configured secret ID is used for **every** login, including the re-login after a dropped token. Use
a secret ID with `secret_id_num_uses=0` and a `secret_id_ttl` longer than the application runs (bound to
the host with `secret_id_bound_cidrs` / `token_bound_cidrs`). A single-use, 5-minute secret ID works for
the first login only; the self-check logs this.

### 3.4 Properties

| Property | Default | Meaning |
|---|---|---|
| `vault.db-credentials.read-after-rotation` | `2s` | Re-read this long after the expected rotation. |
| `vault.db-credentials.max-check-interval` | `5m` | Re-read at least this often (forced rotations, clock skew). |
| `vault.db-credentials.min-reread-interval` | `10s` | After a refused password, re-read Vault at most this often. |
| `vault.db-credentials.retry-interval` | `30s` | Wait before retrying when Vault can't be read. |
| `vault.db-credentials.session.retain-token-on-io-error` | `true` | Keep the token when a renewal fails with an I/O error. |
| `vault.db-credentials.self-check.enabled` | `true` | Look the token up at startup. |
| `vault.db-credentials.self-check.fail-on-warning` | `false` | Stop the application when the self-check finds a problem. |
| `vault.db-credentials.health.enabled` | `true` | Register the `vaultDbCredentials` health contributor. |
| `vault.db-credentials.health.max-staleness` | `15m` | `DOWN` when Vault has not been read for this long. |

The starter is active only when `spring.cloud.vault.database.enabled=true` and
`spring.cloud.vault.database.static-role=true`, with HikariCP on the classpath.

---

## 4. Vault-side settings

```hcl
# Policy for the application
path "<database-mount>/static-creds/<static-role>" { capabilities = ["read"] }
path "auth/token/lookup-self"                      { capabilities = ["read"] }    # self-check
path "auth/token/renew-self"                       { capabilities = ["update"] }  # renewal
```

* **Static role:** `rotation_period` within the compliance limit (for a 180-day maximum password age,
  e.g. `90d` or `30d`). Shorter periods are fine; the starter follows any period.
* **Auth role (cert or AppRole):** `token_period=24h` (periodic tokens renew indefinitely),
  `token_type=service`, no `token_explicit_max_ttl`, and `token_bound_cidrs` for the host.
* **AppRole only:** `secret_id_num_uses=0`, `secret_id_ttl` longer than the expected uptime between
  deployments.

---

## 5. Running the demo and the tests

```bash
cd demo-app
docker compose up -d
./scripts/setup-local.sh          # app_user, static role rotating every 60 s, AppRole "demo-app"
cd .. && mvn -q install -DskipTests && mvn -pl demo-app spring-boot:run
curl localhost:8080/whoami        # database user and when the credentials were read
curl localhost:8080/actuator/health
```

`mvn verify` runs the unit tests and, when Docker is available, the end-to-end tests
(`demo-app/src/test`), which start PostgreSQL and Vault with Testcontainers:

| Test | Proves |
|---|---|
| `VaultRotationIntegrationTests.followsScheduledRotation` | A scheduled rotation (every 20 s) is picked up and new connections work. |
| `VaultRotationIntegrationTests.recoversFromForcedRotation` | After `rotate-role`, the refused connection is retried once with the re-read password. |
| `VaultRotationIntegrationTests.rootTokenIsFlaggedAndHealthIsUp` | The self-check flags the dev root token; health is `UP`. |
| `VaultSessionIntegrationTests.selfCheckPassesForAPeriodicToken` | AppRole with a 1 h periodic token and fitting lifecycle settings passes the self-check with `fail-on-warning=true`. |
| `VaultSessionIntegrationTests.renewalDuringAnOutageKeepsTheToken` | With Vault paused, `renewToken()` fails with a timeout; the token is kept (same token, no new login) and the next renewal succeeds. |

GitHub Actions runs `mvn -B -ntp verify` on every pull request.

---

## 6. Out of scope

* Dynamic database roles (`creds/`): they have real leases, and Spring Cloud Vault already renews them.
* Non-Hikari pools. The same idea (a `DataSource` that fetches credentials per connection) applies.
* Several static roles / several data sources in one application: the starter reads one role.
* How the Vault credential (certificate or secret ID) reaches the host: that belongs to deployment.
* Rotating the CERT key store without a restart.
