# Vault dynamic database credentials for Spring Boot 4.2+

A Spring Boot starter that gives a HikariCP pool **dynamic database credentials** from HashiCorp Vault.
Vault creates a short-lived PostgreSQL user for each lease, and the starter issues, renews and replaces
those users while the application runs. It also keeps the application's own Vault token alive. An
application adds one dependency and a few properties; no code changes.

Versions: Spring Boot 4.2.0 · Spring Cloud 2026.0.0 (Spring Cloud Vault 5.1.0, Spring Vault 4.1.2) ·
HikariCP 7.1.0 · Java 21. Tested against Vault 1.20 and PostgreSQL 17.

```
vault-db-credentials-starter/   the starter (auto-configuration, no application code needed)
demo-app/                       a small app using it, docker compose, and the end-to-end tests
```

Contents: [How dynamic credentials work](#1-how-dynamic-credentials-work) ·
[Why a starter is needed](#2-why-a-starter-is-needed-source-inspection) · [Design](#3-design) ·
[Using it](#4-using-it) · [Vault and PostgreSQL setup](#5-vault-and-postgresql-setup) ·
[Compared with static roles](#6-compared-with-static-roles) ·
[Running the demo and the tests](#7-running-the-demo-and-the-tests) · [Out of scope](#8-out-of-scope)

---

## 1. How dynamic credentials work

| Step | What happens |
|---|---|
| Issue | The app reads `<mount>/creds/<role>`. Vault runs the role's `creation_statements`, here `CREATE ROLE "v-…" LOGIN PASSWORD '…' VALID UNTIL '…' IN ROLE app_rw`, and answers with `username`, `password` and a **lease**: `lease_id`, `lease_duration` (the role's `default_ttl`), `renewable: true`. |
| Renew | `PUT sys/leases/renew` extends the lease by `default_ttl` again, but **never past `max_ttl`** counted from issue. Near the end, renewals come back shorter. The PostgreSQL plugin's default renew statement moves the user's `VALID UNTIL` along ([`postgresql.go` L31–33](https://github.com/hashicorp/vault/blob/v1.20.0/plugins/database/postgresql/postgresql.go#L31-L33)). |
| End | When the lease ends (not renewed, `max_ttl` reached, or revoked with `sys/leases/revoke`), Vault runs the `revocation_statements` and the user is gone. The plugin's default revocation revokes privileges and drops the role; it does **not** end open sessions ([`defaultDeleteUser` L488](https://github.com/hashicorp/vault/blob/v1.20.0/plugins/database/postgresql/postgresql.go#L488)). This repo's role terminates them first, so a revoked user really is out. |
| Token | A lease belongs to the Vault token that created it. When that token is revoked or expires, Vault revokes its leases too: **losing the token means losing the database user.** |

So the application has to do three things: renew the lease while it can, get a **new user before
`max_ttl`**, and move its connections to the new user before the old one is dropped.

---

## 2. Why a starter is needed (source inspection)

Links point at the exact tags: Spring Cloud Vault
[`v5.1.0`](https://github.com/spring-cloud/spring-cloud-vault/tree/v5.1.0), Spring Vault
[`4.1.2`](https://github.com/spring-projects/spring-vault/tree/4.1.2), HikariCP
[`HikariCP-7.1.0`](https://github.com/brettwooldridge/HikariCP/tree/HikariCP-7.1.0), Vault
[`v1.20.0`](https://github.com/hashicorp/vault/tree/v1.20.0).

### 2.1 Spring Cloud Vault renews the lease, then lets it end

With `spring.cloud.vault.database.enabled=true` (and `static-role=false`), the `vault://` config import
reads `creds/<role>` once at startup and puts `username`/`password` into the environment. The lease is
handed to Spring Vault's `SecretLeaseContainer`:

| Behaviour | Source |
|---|---|
| A database secret is requested as **renewable**, not rotating (only KV secrets and backends that declare a lease mode get anything else) | [`VaultConfigDataLoader` L341–353](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultConfigDataLoader.java#L341-L353) |
| Renewal is scheduled at `lease_duration − expiry-threshold` (default 60 s), at least `min-renewal` (default 10 s) apart | [`getRenewalSeconds` L1004](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L1004), [defaults L186–192](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L186-L192) |
| A renewal that comes back with `≤ min-renewal` (10 s) left counts as expired | [`doRenewLease` L763–766](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L763-L766), [`createIsExpiredPredicate` L865](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L865) |
| On expiry, only a **rotating** secret is requested again; a renewable one just publishes `SecretLeaseExpiredEvent` | [`onLeaseExpired` L822–845](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L822-L845) |
| A failed renewal (any error, with the default `dropOnError`) drops the lease from the schedule: no more renewals, no retry | [`doRenewLease` L789](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L789), [default L194](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L194) |
| Any failed **token** renewal, or an expired token, makes the container request **every** secret again (new database users), even when the token was kept | [`onAuthenticationError` L1057–1073](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L1057-L1073), [`restartSecrets` L599](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/lease/SecretLeaseContainer.java#L599) |
| New secrets only update the property source's map; nothing reaches a running pool | [`LeaseAwareVaultPropertySource.handleLeaseEvent` L226](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/core/env/LeaseAwareVaultPropertySource.java#L226) |

Consequences:

* With the default setup, the application renews until `max_ttl`, then **keeps using a user that Vault
  drops**. Every new connection fails from then on, until a restart.
* Switching the backend to rotating mode (custom `SecretBackendConfigurer` code) gets new credentials,
  but only when **10 seconds or less** are left, and the pool still holds the old username and password.
  Connections in use when Vault drops the old user are cut.
* One network error during a lease renewal leaves the lease unmanaged until it ends.

### 2.2 Hikari asks its DataSource for every new connection

[`PoolBase` L373](https://github.com/brettwooldridge/HikariCP/blob/HikariCP-7.1.0/src/main/java/com/zaxxer/hikari/pool/PoolBase.java#L373):

```java
connection = (username == null) ? dataSource.getConnection() : dataSource.getConnection(username, password);
```

Given a `DataSource` and no username, Hikari calls `getConnection()` for each new physical connection, so
a new user can take effect without restarting the pool.
[`HikariPoolMXBean.softEvictConnections()` L72](https://github.com/brettwooldridge/HikariCP/blob/HikariCP-7.1.0/src/main/java/com/zaxxer/hikari/HikariPoolMXBean.java#L72)
closes idle connections now and busy ones when they are returned, which moves a pool to the new user
without interrupting work.

### 2.3 The Vault token: one renewal attempt, then a fresh login

Every Vault call uses the session token held by Spring Vault's `LifecycleAwareSessionManager`:

| Behaviour | Source |
|---|---|
| One renewal is scheduled at `lease_duration − refresh-before-expiry` (Spring Cloud Vault default 5 s) | [`scheduleRenewal` L374](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManager.java#L374), [`VaultProperties` L1325–1333](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultProperties.java#L1325-L1333) |
| A renewed token with `≤ expiry-threshold` (default 7 s) left is dropped | [`isExpired` L170](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManagerSupport.java#L170) |
| A failed renewal drops the token with the default `dropOnError`; the next call logs in again with the same configured credentials | [`tryRenewToken` L256–283](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManager.java#L256-L283), [L81](https://github.com/spring-projects/spring-vault/blob/4.1.2/spring-vault-core/src/main/java/org/springframework/vault/authentication/LifecycleAwareSessionManagerSupport.java#L81) |
| `LeaseStrategy.retainOnIoError()` exists and `setLeaseStrategy` is public, but Spring Cloud Vault exposes no property for the **session** manager: it only passes the timing trigger | [`createSessionManager` L186–197](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultConfiguration.java#L186-L197) |
| `spring.cloud.vault.config.lifecycle.lease-strategy` looks like the right property, but it is applied to the `SecretLeaseContainer` (secret leases), not to the token | [`VaultConfiguration` L241–247](https://github.com/spring-cloud/spring-cloud-vault/blob/v5.1.0/spring-cloud-vault-config/src/main/java/org/springframework/cloud/vault/config/VaultConfiguration.java#L241-L247) |

With dynamic credentials the token matters more than with static roles: a lost token takes the database
leases with it (section 1), so the database user can disappear within one lease, not at the next rotation.

---

## 3. Design

The starter does not use the `vault://` config import or the `SecretLeaseContainer` for database
credentials. It owns the lease itself, with three Vault calls, and hands the credentials to Hikari per
connection.

```mermaid
flowchart LR
  subgraph app[Application JVM]
    hikari[HikariDataSource<br/>unchanged bean] -->|each new connection| vcds[VaultCredentialDataSource]
    vcds -->|current user| mgr[DbCredentialManager<br/>renew at 2/3 · rotate before end]
    vcds -.->|28P01: new user, retry once| mgr
    mgr -->|after rotation| evict[HikariPoolEvictor<br/>softEvictConnections]
    evict -.-> hikari
    mgr -->|creds · renew · revoke| vt[VaultTemplate]
    vt --> sm[vaultSessionManager]
    guard[VaultSessionGuard<br/>retainOnIoError · events] -.-> sm
    guard -.->|new login| mgr
    check[TokenSelfCheck<br/>lookup-self at startup] --> vt
    status[(VaultDbCredentialsStatus)]
    status --> health[health: vaultDbCredentials]
    status --> meters[Micrometer meters]
  end
  vt -->|HTTPS| vault[(Vault)]
  vcds -->|JDBC as v-…| pg[(PostgreSQL)]
  vault -->|CREATE / DROP ROLE| pg
```

### 3.1 The lease timeline

For a lease issued with duration `D` (the role's `default_ttl`) and `margin = min(rotate-before, D/4)`:

| When | What the starter does |
|---|---|
| Startup, before the web server | `GET creds/<role>`: first user. Fails startup if Vault can't issue (the same fail-fast the config import gave). |
| Two thirds into the current lease | `PUT sys/leases/renew`. Vault gives `D` again, or less near `max_ttl`. |
| `margin` before the lease ends | **Rotate**: `GET creds/<role>` for a new user; new connections use it; `softEvictConnections()` retires the old user's connections. The old user stays valid for `margin`, enough for in-flight work. Vault drops it when its lease ends. |
| Shutdown | `PUT sys/leases/revoke` (when `revoke-on-shutdown`), so the user is dropped at once. |

With `D = 1h`, `max_ttl = 24h`, `rotate-before = 10m`: renewals every 40 minutes, a new user about every
23 h 50 min, and 10 minutes for old connections to drain. The margin is capped at a quarter of the lease
so the first renewal, two thirds in, always comes before the rotation point.

### 3.2 Components

| Component | Behaviour |
|---|---|
| `DbCredentialManager` | Holds `{username, password, lease}`. Runs the timeline on one daemon thread. Rotates at once when Vault says the lease is gone (HTTP 400 on renew), after a new Vault login, or when the database refuses the user (at most every `min-rotate-interval`). On other Vault errors it retries every `retry-interval` and keeps the current user until its lease really ends. Never logs the password. |
| `VaultDbLeaseClient` | The three calls: `GET <backend>/creds/<role>`, `PUT sys/leases/renew`, `PUT sys/leases/revoke`, through `VaultTemplate` (so they use the session token). |
| `VaultCredentialHikariPostProcessor` | Before the pool starts, gives every `HikariDataSource` a `VaultCredentialDataSource` and clears its username/password. Requires `spring.datasource.url`. The bean stays a `HikariDataSource`. |
| `VaultCredentialDataSource` | Opens each connection as the current user. On SQLState class `28` (e.g. `28P01`: user revoked early) it asks for a new user and retries **once**. |
| `HikariPoolEvictor` | After a rotation, `softEvictConnections()` on every Hikari pool. |
| `VaultSessionGuard` | Sets `LeaseStrategy.retainOnIoError()` on the `vaultSessionManager`, so a renewal that fails for network reasons keeps the token (and its database leases). Records login/renewal events. A new login triggers a rotation, because leases of the old token die with it. |
| `TokenSelfCheck` | Before the web server starts, reads `auth/token/lookup-self` and warns about a batch / non-renewable / non-periodic token, an `explicit_max_ttl`, a root token, lifecycle settings that don't fit the token's period, and `spring.cloud.vault.database.enabled=true` (a second, unmanaged set of credentials). Fails startup when `self-check.fail-on-warning=true`. |

### 3.3 Behaviour by situation

| Situation | What happens |
|---|---|
| Normal running | Renew every 2/3 of the lease; one new user per `max_ttl`; the pool moves over without errors. |
| Vault unreachable for minutes | Renewals fail and are retried every 30 s; the current user keeps working until its lease ends. If Vault is back before then, nothing visible happens. |
| Vault unreachable past the end of the lease | PostgreSQL rejects new logins after `VALID UNTIL`, even though Vault could not drop the user. Health turns `DOWN`; new credentials are fetched as soon as Vault answers. |
| Lease revoked early (operator, incident) | Sessions are ended by the revocation statement; the next connection is refused (`28P01`), a new user is issued, the connection is retried once. |
| Token renewal fails on a network error | Token kept (guard), leases kept, retried at the next token renewal. |
| Token lost, new login works | New token, then a new database user at once; the old user is dropped when the old token's leases end. |
| Token lost, login fails | No new users can be issued; the current one works until its lease ends. Use CERT auth or a reusable secret ID. |

### 3.4 Observability

* **Health** `vaultDbCredentials`: `UP` while the current lease has time left; `DOWN` when there are no
  credentials or the lease has ended. Details: username, issue and expiry times, time left, issue /
  rotation / renewal counts and failures, retries, last error, token state and self-check warnings. It
  never calls Vault.
* **Metrics**: `vault.db.credentials.issued`, `.rotations`, `.issue.failures`, `.lease.renewals`,
  `.lease.renewal.failures`, `.auth.retries`, `.lease.remaining` (seconds); `vault.token.logins`,
  `.login.failures`, `.renewals`, `.renewal.failures`, `.drops`. Alert on
  `vault.db.credentials.lease.remaining < 300` and on any rise of `vault.token.drops`.

---

## 4. Using it

### 4.1 Dependency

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

The starter brings `spring-cloud-starter-vault-config`; import the Spring Cloud BOM `2026.0.0`. It does
**not** need `spring-cloud-vault-config-databases` or a `spring.config.import`.

### 4.2 Configuration — CERT authentication (recommended for VMs)

```yaml
spring:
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
  datasource:
    url: jdbc:postgresql://db.example.internal:5432/<db>   # no username / password
    hikari:
      max-lifetime: 1800000                   # milliseconds

vault:
  db-credentials:
    backend: <database-mount>
    role: <dynamic-role>                      # setting this switches the starter on
    rotate-before: 10m
    self-check:
      fail-on-warning: true                   # recommended outside production
```

Because there is no config import any more, Vault settings can live in profile-specific files
(`application-prod.yml`) like any other property.

### 4.3 Configuration — AppRole

Same as above, with:

```yaml
spring:
  cloud:
    vault:
      authentication: APPROLE
      app-role:
        role-id: ${VAULT_ROLE_ID}
        secret-id: ${VAULT_SECRET_ID}
```

The secret ID is used for every login, including after a lost token. Use one with
`secret_id_num_uses=0` and a `secret_id_ttl` longer than the application runs; a single-use secret ID
works for the first login only.

### 4.4 Properties

| Property | Default | Meaning |
|---|---|---|
| `vault.db-credentials.role` | — | Dynamic role to use. Required; setting it switches the starter on. |
| `vault.db-credentials.backend` | `database` | Mount path of the database secrets engine. |
| `vault.db-credentials.rotate-before` | `10m` | Get a new user once less than this is left (at most a quarter of the lease). This is how long old connections have to finish. |
| `vault.db-credentials.retry-interval` | `30s` | Wait before trying Vault again after an error. |
| `vault.db-credentials.min-rotate-interval` | `10s` | After a refused login, get a new user at most this often. |
| `vault.db-credentials.revoke-on-shutdown` | `true` | Revoke the lease when the application stops. |
| `vault.db-credentials.session.retain-token-on-io-error` | `true` | Keep the token when a renewal fails with an I/O error. |
| `vault.db-credentials.self-check.enabled` | `true` | Look the token up at startup. |
| `vault.db-credentials.self-check.fail-on-warning` | `false` | Stop the application when the self-check finds a problem. |
| `vault.db-credentials.health.enabled` | `true` | Register the `vaultDbCredentials` health contributor. |

---

## 5. Vault and PostgreSQL setup

**PostgreSQL.** Privileges go on a `NOLOGIN` group role, and every dynamic user is created as a member.
Grants are then managed in one place, and dynamic users never own objects (a role that owns objects
cannot be dropped, so revocation would fail). Run schema migrations as a separate owner role.

```sql
CREATE ROLE app_rw NOLOGIN;
GRANT CONNECT ON DATABASE <db> TO app_rw;
GRANT USAGE ON SCHEMA <schema> TO app_rw;
GRANT SELECT, INSERT, UPDATE, DELETE ON ALL TABLES IN SCHEMA <schema> TO app_rw;
ALTER DEFAULT PRIVILEGES FOR ROLE <owner> IN SCHEMA <schema> GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO app_rw;

-- the account Vault connects with
CREATE ROLE vault_admin LOGIN CREATEROLE PASSWORD '…';
GRANT app_rw TO vault_admin WITH ADMIN OPTION;   -- to create members of app_rw (PostgreSQL 16+)
GRANT pg_signal_backend TO vault_admin;           -- to end sessions of a revoked user
```

**Vault.**

```bash
vault write <database-mount>/config/<db> plugin_name=postgresql-database-plugin \
  allowed_roles=<dynamic-role> \
  connection_url='postgresql://{{username}}:{{password}}@db.example.internal:5432/<db>' \
  username=vault_admin password=…
vault write -f <database-mount>/rotate-root/<db>      # afterwards only Vault knows vault_admin's password

vault write <database-mount>/roles/<dynamic-role> db_name=<db> default_ttl=1h max_ttl=24h \
  creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE app_rw;" \
  revocation_statements="SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}'; DROP ROLE IF EXISTS \"{{name}}\";"
```

```hcl
# Application policy
path "<database-mount>/creds/<dynamic-role>" { capabilities = ["read"] }
path "sys/leases/renew"                      { capabilities = ["update"] }
path "sys/leases/revoke"                     { capabilities = ["update"] }   # revoke-on-shutdown
path "auth/token/lookup-self"                { capabilities = ["read"] }     # self-check
path "auth/token/renew-self"                 { capabilities = ["update"] }
```

**Auth role** (cert or AppRole): `token_period=24h`, `token_type=service`, no `token_explicit_max_ttl`,
and `token_bound_cidrs` for the host. Leases cannot outlive their token, so a periodic token is what lets
a lease run to `max_ttl`.

---

## 6. Compared with static roles

| | Static role (previous design) | Dynamic role (this design) |
|---|---|---|
| Database account | One existing account; Vault changes its password | A new account per lease, member of a group role |
| Password age | Up to `rotation_period` (must be within the 180-day limit) | At most `max_ttl` (e.g. 24 h); the account itself is gone after that |
| Existing or PAM-onboarded accounts | Fits: the account stays the same | Does not fit: Vault creates and drops the accounts |
| Audit trail in the database | One user name | Many short-lived names (`v-<display>-<role>-…`); map them to the app through Vault's audit log or the group role |
| What the app must do | Re-read after each rotation | Renew, replace before `max_ttl`, move the pool, revoke on shutdown |
| Vault outage tolerated | Until the next rotation (days) | Until the current lease ends (`default_ttl` to `max_ttl`) |
| Lost token | Harmless until the next rotation | The database user is revoked with the token's leases |
| Revocation in an incident | Rotate the password | Revoke the lease: the user is dropped and its sessions end |

---

## 7. Running the demo and the tests

```bash
cd demo-app
docker compose up -d
./scripts/setup-local.sh          # app_rw, dynamic role (2 min leases, 5 min max), AppRole "demo-app"
cd .. && mvn -q install -DskipTests && mvn -pl demo-app spring-boot:run
curl localhost:8080/whoami        # current database user and when its lease ends
curl localhost:8080/actuator/health
```

`mvn verify` runs the unit tests and, when Docker is available, the end-to-end tests in
`demo-app/src/test`, which start PostgreSQL and Vault with Testcontainers (leases of 30 s, 75 s at most):

| Test | Proves |
|---|---|
| `VaultDynamicCredentialsIntegrationTests.connectsAsADynamicUserAndFlagsTheRootToken` | The app logs in as a `v-…` member of `app_rw`; the self-check flags the dev root token; health is `UP`. |
| `VaultDynamicCredentialsIntegrationTests.renewsThenRotatesBeforeMaxTtlAndTheOldUserDisappears` | The lease is renewed; a new user is issued before `max_ttl` while the old one still exists; the pool drops the old user's sessions; Vault drops the old user when its lease ends. |
| `VaultDynamicCredentialsIntegrationTests.recoversWhenTheLeaseIsRevokedEarly` | After `sys/leases/revoke`, the refused connection gets a new user and is retried once. |
| `VaultSessionIntegrationTests.selfCheckPassesForAPeriodicToken` | AppRole with a 1 h periodic token and fitting lifecycle settings passes the self-check with `fail-on-warning=true`. |
| `VaultSessionIntegrationTests.renewalDuringAnOutageKeepsTheToken` | With Vault paused, the token renewal times out; the token is kept, with no new login and no new database user, and the next renewal succeeds. |

GitHub Actions runs `mvn -B -ntp verify` on every pull request.

---

## 8. Out of scope

* Static roles: the static-role version of this starter is in the git history (merged PR #4).
* Non-Hikari pools. The same idea (a `DataSource` that fetches credentials per connection) applies.
* Several roles or data sources in one application: the starter manages one role.
* How the Vault credential (certificate or secret ID) reaches the host: that belongs to deployment.
* Rotating the CERT key store without a restart (Spring Cloud Vault loads it once at startup).
