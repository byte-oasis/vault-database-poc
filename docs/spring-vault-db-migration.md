# Migrating Spring Boot 4+ Database Config from YAML to HashiCorp Vault

This guide covers how to move database credentials out of `application.yml` and into Vault using Spring Cloud Vault. It also explains the supporting concepts and the GitHub/Terraform config flow.

> Status: a design draft. Items marked **Confirm** need agreement from central PG, the Vault team, and the control owner (the access-control requirement, 180-day limit). Versions and Terraform variable names must be checked against your internal setup.

---

## 1. Settle the credential model first

| | Existing account with rotation (static role) | Dynamic, leased accounts |
|---|---|---|
| Vault path | `database/static-creds/<role>` | `database/creds/<role>` |
| Account | Same username, Vault rotates the password | New account per lease, revoked on expiry |
| Fits the ticket when | The account is already registered and owned (PAM tool, named account owner) | The app can use its own generated accounts |
| Main app concern | Pick up new passwords on new connections | Renew or replace leases before expiry |

The guides lean toward rotating existing accounts. **Confirm** the model for each account with central PG, the Vault team, and the control owner.

## 2. What leaves the YAML

| Stays in `application.yml` / profiles | Moves to Vault |
|---|---|
| JDBC URL, host, DB name, driver | Username |
| Hikari pool sizing, timeouts, `max-lifetime` | Password |
| TLS settings (`sslmode=verify-full`, CA path) | |
| Vault URI, namespace, role name, mount path | |

Vault auth material (AppRole `secret_id`) is also not stored in YAML. The platform delivers it at runtime.

---

## 3. Basic concepts

### AppRole

AppRole is how software logs in to Vault.

- **Role ID**: like a username. It identifies the role, is the same every time, and is not very secret.
- **Secret ID**: like a password. It is generated separately, can expire or be limited in use, and must stay secret.

The app sends both and Vault returns a short-lived **token**. The token carries the role's **policy**, which says what the app may read. A token is not a database password.

### Terraform

Terraform is a tool where you describe the setup you want in files, and a pipeline makes the real system match.

- `.tf` files define resource types, usually owned by the platform team.
- `.tfvars` files supply your values (names, hosts, rotation period).
- `plan` shows what would change; `apply` makes the change.

### KV versus the database engine

| | KV engine | Database engine |
|---|---|---|
| What it does | Stores values you put in | Manages DB credentials actively |
| Password changes | Never, unless you change it | Static role: rotates an existing account. Dynamic role: creates and deletes accounts |
| Use here | Not used for the DB password (the tactical guide says KV is not compliant for this finding) | Used |

### How the pieces fit

```mermaid
flowchart TD
    TF["Terraform<br/>.tf + .tfvars from GitHub"] -->|Creates all of this| NS

    subgraph NS["Vault project namespace"]
        AR["AppRole<br/>Role ID + secret ID"] -->|bound to| POL["Policy<br/>Read one creds path"]
        POL -->|allows read| DBE["Database engine<br/>Connection + static role"]
        KV["KV engine<br/>Not used for DB password"]
    end

    APP["Spring Boot app<br/>Vault client + Hikari"] -->|1 Log in| AR
    APP -->|2 Read creds with token| DBE
    DBE -->|3 Rotates password| PG[("PostgreSQL")]
    APP -->|4 Connects directly| PG
```

---

## 4. Config time: the GitHub workflow

The Vault side is configured through files committed to GitHub. This is assumed to be Terraform; **confirm** the actual tool and repo layout with the Vault team.

```mermaid
flowchart LR
    PR["Team PR<br/>Role and policy files"] --> RV["Review<br/>Vault team approves"]
    RV --> PL["Pipeline apply<br/>Merge, then apply"]
    PL -->|Applies config| NS["Vault project namespace<br/>DB connection, static role,<br/>policy, AppRole"]
```

### Setting up the database engine through `.tfvars`

1. Find the real variable names in `variables.tf`, the module README, or another team's `.tfvars` in the same repo.
2. Branch and edit the file for your environment (DEV first): DB connection, static role, policy, AppRole.
3. Open a PR. After merge, the pipeline runs `plan` and `apply`. Check that the plan creates only your resources.
4. Verify in the Vault UI under your namespace: Secrets, database, Connections and Roles.

Hypothetical shape only (names will differ in your repo):

```hcl
db_connections = {
  app_pg = {
    host          = "pg-dev.example.internal"
    port          = 5432
    database      = "appdb"
    ssl_mode      = "verify-full"
    allowed_roles = ["app-static"]
  }
}

db_static_roles = {
  app-static = {
    connection      = "app_pg"
    db_username     = "app_user"
    rotation_period = 86400   # seconds; agree the value, max 180 days
  }
}
```

Never put these in the repo:

- the DB admin credentials Vault uses to rotate (inject them from the pipeline, or have the Vault team own them)
- the AppRole `secret_id`
- the existing account's password (Vault takes over rotation)

### Finding the AppRole role ID

The role ID is created when the AppRole is applied, and is different per environment.

- **Vault UI:** sign in with your team's operator group for the environment (for example `<team>-{ENV}-Operator`), select the namespace, then Access, Authentication Methods, the AppRole mount, and open the role. If Role ID is not shown, your operator policy may not allow reading it.
- **CLI:** `vault read -namespace=<namespace> auth/<mount>/role/<role-name>/role-id`
- **Terraform:** if the repo defines `vault_approle_auth_backend_role`, its `role_id` attribute may be exposed as a pipeline output.

If you cannot read it, ask the Vault team. The secret ID is delivered by the platform and must not be requested in a ticket or committed.

### Questions for the Vault team

- Which tool and repo layout is used, and is there an example PR for a DB onboarding?
- Who owns the DB connection and admin credentials?
- Is the AppRole created in the same PR, and how is the secret ID delivered per environment?
- What is the promotion path from DEV to UAT and Prod?

---

## 5. Runtime: how Spring Cloud Vault works

```mermaid
sequenceDiagram
    participant App as Spring Boot app<br/>(Vault client + Hikari)
    participant Vault as Vault<br/>(Secrets engine)
    participant PG as PostgreSQL

    rect rgb(235, 245, 245)
    Note over App,PG: Startup
    App->>Vault: AppRole login
    Vault-->>App: Vault token
    App->>Vault: Read static-creds/role
    Vault-->>App: Username, password, TTL
    Note over App: Build Hikari pool
    App->>PG: Connect as DB user
    end

    rect rgb(245, 245, 245)
    Note over App,PG: Steady state
    Note over App: Refresher schedules a re-read for just after the next rotation (ttl)
    end

    rect rgb(240, 235, 245)
    Note over App,PG: Rotation
    Vault->>PG: Change password
    PG-->>Vault: Done
    App->>Vault: Re-read static-creds (refresher timer)
    Vault-->>App: New password
    Note over App: Refresher updates the Hikari pool
    App->>PG: New connections use new password
    end
```

### Startup

`spring.config.import: vault://` makes Spring Cloud Vault run before beans are created. It logs in with AppRole, reads `database/static-creds/<role>`, and writes the result into `spring.datasource.username` and `spring.datasource.password`. Spring Boot then builds Hikari from those properties. If Vault is unreachable, the app fails to start, which is the intended fail-fast behaviour.

### Steady state

Spring Cloud Vault keeps the Vault token renewed. It does **not** re-read static-role credentials: a `static-creds` response has no renewable lease, so the lease lifecycle settings (`min-renewal`, `expiry-threshold`) never act on it. The app therefore needs its own refresher, which reads the `ttl` Vault returns (seconds until the next rotation) and schedules a re-read just after it. The app talks to PostgreSQL directly, and Vault is not in the query path. Hikari also retires connections at `max-lifetime`.

### Rotation

Vault changes the PostgreSQL password on its own schedule. Existing sessions keep working, but new connections with the old password fail with `28P01`. With only the Spring Cloud Vault dependencies, nothing updates the pool, so the app slowly loses its connections until it restarts. Two pieces of app code fix this (both in [`demo/`](../demo)): `StaticDbCredentialRefresher` re-reads `static-creds` just after each rotation and sets the new credentials on Hikari, soft-evicting old connections; `AuthRetryDataSource` re-reads and retries once on an authentication failure, covering the seconds before the refresher runs and any forced rotation.

### Error cases

| Case | Behaviour |
|---|---|
| Vault down during steady state | App keeps running until current credentials stop working. Alert on lease renewal failures. |
| Token expired | Spring Cloud Vault logs in again. The `secret_id` must still be valid (check TTL and use limits). |
| Password changed but pool not updated | Auth errors until the pool refreshes. Keep `max-lifetime` shorter than the rotation period. |

### Dynamic roles

Step 1 reads `database/creds/<role>` and Vault issues a new username each time. These do come with a renewable lease: Spring Cloud Vault renews it and publishes lease events, so here a lease-event listener (`VaultCredentialRefresher` in the demo) is the right way to update the pool.

---

## 6. Both sides in one view

```mermaid
flowchart TD
    subgraph CFG["Config time: GitHub"]
        PR["Team PR<br/>Role, policy files"] --> RV["Review<br/>Vault team approves"] --> PL["Pipeline apply<br/>Merge, then apply"]
    end

    PL -->|Applies config| NS

    subgraph NS["Vault project namespace"]
        CONN["DB connection<br/>Admin account, TLS"]
        ROLE["Static role<br/>Rotates app password"]
        PA["Policy + AppRole<br/>Read one creds path"]
        CONN --- ROLE
    end

    subgraph RUN["Runtime"]
        APP["Spring Boot app<br/>Vault client + Hikari"]
        PG[("PostgreSQL<br/>Existing app account")]
    end

    APP -->|Login, read creds| PA
    PA --> ROLE
    ROLE -->|Rotates password| PG
    APP -->|Connects directly| PG
```

---

## 7. Spring configuration (Spring Cloud Vault)

`application.yml` holds non-secret config only:

```yaml
spring:
  datasource:
    url: jdbc:postgresql://<host>:5432/<db>?sslmode=verify-full
    hikari:
      maximum-pool-size: 10
      max-lifetime: 20m        # shorter than rotation period / lease TTL
```

`application-vault.yml` enables Vault:

```yaml
spring:
  config:
    import: vault://
  cloud:
    vault:
      uri: https://<vault-host>:8200
      namespace: <project-namespace>     # sent as X-Vault-Namespace
      authentication: APPROLE
      app-role:
        role-id: ${VAULT_ROLE_ID}        # injected by the platform
        secret-id: ${VAULT_SECRET_ID}    # never commit
      kv:
        enabled: false
      database:
        enabled: true
        backend: database
        role: <app-role>
        static-role: true                # false for dynamic creds
      config:
        lifecycle:
          enabled: true
```

Dependencies: `spring-cloud-starter-vault-config` and `spring-cloud-vault-config-databases`. **Confirm** the Spring Cloud release train that matches your Spring Boot 4.0 version (the demo uses `2025.1.0`) and that it is approved internally.

### Static-role refresher (outline)

```java
@Component
@ConditionalOnProperty(name = "spring.cloud.vault.database.static-role", havingValue = "true")
class StaticDbCredentialRefresher {
    // On ApplicationReadyEvent, and then on its own schedule:
    //   read <backend>/static-creds/<role> with VaultOperations;
    //   if username/password differ from Hikari's, set them on HikariConfigMXBean and call
    //   HikariPoolMXBean.softEvictConnections() (never log the password);
    //   schedule the next read at ttl + 5 s, capped at 1 hour; 30 s after an error.
}
```

The complete runnable version is in [`demo/`](../demo) (Docker Compose for Vault and Postgres, setup script, controller,
static-role refresher, auth-failure retry, and a lease listener for dynamic roles).
The deployed version of these properties, with the Secret ID supplied by systemd, is
[`aap/roles/app-vault/templates/application-vault.properties.j2`](../aap/roles/app-vault/templates/application-vault.properties.j2).

---

## 8. Rotation period

The documents give a ceiling, not a value: the ticket states a maximum password age of **180 days**, so the rotation period must be 180 days or less. The exact interval is for the control owner, the Vault team, and the PG owner to agree.

- The **240 minutes** in the PAM guide is the PAM tool's password release (checkout) duration, not a rotation interval.
- The demo's 60 seconds is only for observing rotations.
- Hikari recycles connections in minutes, so any period from hours to months works technically.
- A shorter period limits exposure of a leaked password but exercises the refresh path more often.
- Suggested approach: a short period in DEV (hours) to prove the refresh path, then the agreed Prod value, with a forced-rotation test in the runbook.
- Ask whether your Vault version supports a cron-style rotation schedule so rotations avoid deployment windows.

---

## 9. Migration steps

1. **Inventory:** each app, environment, DB account, owner, and whether humans use the account.
2. **Agree the model and exceptions** (section 1), including any risk exception if the control cannot be met.
3. **Config PR:** raise the Terraform/`.tfvars` change for DEV and get it merged first.
4. **DEV POC:** a `vault` Spring profile that omits YAML credentials. Prove startup, steady state, forced rotation or lease expiry, Vault outage, and restart.
5. **Keep a rollback profile** (old credentials) per environment until the new path is proven.
6. **Remove secrets** from YAML, repos, CI variables, and images. Rotate every previously exposed password, since git history still holds it. Add a secret scanner to CI.
7. **UAT, then Prod** through the approved process, in stages, with evidence recorded (the PR history helps).
8. **Remove the rollback path** after a stable period.

## 10. Production checklist

- TLS verified to both Vault and PostgreSQL.
- Restrictive permissions on token files and secret mounts, and no credentials in logs (check Spring `debug` logging and actuator `env`/`configprops` exposure).
- Metrics and alerts for Vault auth failures, lease renewal failures, and DB connection errors.
- Runbook for Vault down, DB password mismatch, and emergency rollback.
- No manual changes in the Vault UI that the next Terraform apply could overwrite.

## 11. Open points to confirm

- Static or dynamic, per account (central PG, Vault team, control owner).
- The approved workload authentication method per platform.
- The Spring Cloud Vault version for Boot 4, and whether it is approved internally.
- The Terraform tool, repo layout, and variable names.
- Who owns the DB connection and admin credentials.
- The rotation period (maximum 180 days) and any risk exception needed.
- Any further constraints in your organization's internal Vault onboarding guide.
