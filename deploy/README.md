# Jenkins + VMs (systemd): automated Vault secret ID handling

## Design in one paragraph
The secret ID never goes in `application.yml`. Jenkins mints a **wrapped, single-use** secret ID per VM at release
time (with the bootstrap token from Jenkins credentials) and Ansible places it on the VM. **Vault Proxy**, a separate
systemd service, unwraps it, logs in, and keeps its token renewed. The Spring app talks to the Proxy on `127.0.0.1:8100`
and holds no secret ID and no token. Because the Proxy outlives app restarts, the app can restart freely; only a Proxy
restart (VM reboot, Proxy crash) needs a new secret ID, which the same Jenkins job supplies with `REINIT_ONLY=true`.

```mermaid
sequenceDiagram
    participant J as Jenkins (+ Ansible)
    participant V as Vault
    participant P as Vault Proxy (VM)
    participant A as Spring app (VM)
    participant DB as PostgreSQL

    J->>V: Mint wrapped secret ID (bootstrap token)
    V-->>J: Wrapping token (60 s)
    J->>P: Place role_id + wrapper, start Proxy
    P->>V: Unwrap + AppRole login
    V-->>P: Periodic token (renewed by Proxy)
    J->>A: Start app (waits for Proxy login)
    A->>P: Read static-creds (placeholder token)
    P->>V: Forward with auto-auth token
    V-->>A: Username + password
    A->>DB: Connect directly
    Note over A,P: App restarts reuse the Proxy, no new secret ID
```

## Files
| File | Purpose |
|---|---|
| `jenkins/Jenkinsfile` | Build, prod approval, deploy, Vault init. `REINIT_ONLY=true` for reboots. |
| `jenkins/Jenkinsfile.renew-bootstrap` | Nightly renewal of the bootstrap tokens (only if they are renewable). |
| `ansible/vault-secret-id-init.yml` | Updated playbook: now targets `vault-proxy` and its own user. |
| `vault-proxy/proxy.hcl` | AppRole auto-auth with wrapped secret ID, API proxy, loopback listener. |
| `systemd/vault-proxy.service` | Proxy unit, `Restart=no` (a restart cannot log in again). |
| `systemd/my-spring-app.service` | App unit, waits for Proxy login, restarts independently. |
| `spring/application-vault.yml` | Spring Cloud Vault pointed at the Proxy, `TOKEN` auth with a placeholder. |

Paths in the Jenkinsfiles (`ansible/...`, `./mvnw`) assume the layout of your application repository's Jenkins
workspace; adjust them when you copy these files.

## One-time setup
1. Create a `vaultproxy` OS user on each VM; install `vault` (same binary provides `vault proxy`).
2. Put `proxy.hcl` in `/etc/vault-proxy/`, the units in `/etc/systemd/system/`, run `systemctl daemon-reload`,
   and `systemctl enable vault-proxy my-spring-app`.
3. In Jenkins, add Secret text credentials `vault-bootstrap-<env>` and `vault-role-id-<env>`, scoped to this
   job's folder. Bootstrap token policy: `update` on `auth/approle/role/<role>/secret-id` only, bound to the
   Jenkins agent's network range.
4. AppRole (Terraform): `secret_id_ttl = 300`, `secret_id_num_uses = 1`, `token_period` set, policy limited to
   `database/static-creds/<role>`.

## Runbook
| Event | What happens | Action |
|---|---|---|
| Release | Jenkins deploys, mints secret IDs, starts Proxy and app per host (`serial: 1`) | Run the job; prod needs approval |
| App crash / app restart | systemd restarts the app; Proxy still authenticated | Nothing |
| DB password rotation | App re-reads through Proxy; listener updates Hikari | Nothing |
| VM reboot or Proxy crash | Proxy cannot log in (no secret ID), app's `ExecStartPre` fails | Run the job with `REINIT_ONLY=true`, `LIMIT=<host>` |
| Vault outage longer than `token_period` | Proxy token expires | Same as above, after Vault is back |
| Unwrap failure during init | Wrapper may have been used by someone else | Treat as a security event: check Vault audit log, escalate, then re-run |
| Bootstrap renewal job fails | Next release or re-init will fail | Get a new bootstrap token from the Vault team |

Alert on: `vault-proxy` not active, app `ExecStartPre` failures, lease/auth errors in app logs.

## Tests to run in DEV (not yet verified)
1. **App stop must not revoke the Proxy token.** Stop the app, then check the Proxy still works
   (`curl -H "X-Vault-Namespace: <ns>" http://127.0.0.1:8100/v1/auth/token/lookup-self`). Spring Vault should only
   revoke tokens it obtained by login, but a revoke through a `force` proxy would kill the Proxy's own token.
2. App restart without re-init: `systemctl restart my-spring-app` succeeds repeatedly.
3. Forced rotation (`vault write -f database/rotate-role/<role>`): app keeps working.
4. Reboot: app stays down until `REINIT_ONLY` run, then recovers.
5. `vault proxy` option names (`api_proxy`, `use_auto_auth_token`, the AppRole wrapping options) against your version.

## Fallback if API proxy mode is not approved
Use Vault Agent with a template that renders `db.properties` instead (earlier design), and set `rendered_creds_file`
in the playbook. The app then needs a restart or file-watch reload after each rotation.

## Better long term
Ask the Vault team about **TLS certificate auth** using each VM's host certificate. The Proxy would then log in by
itself after any reboot, with no secret ID and no bootstrap token, and `REINIT_ONLY` would no longer be needed.
Jenkins itself could also authenticate with JWT/OIDC (OpenID Connect Provider plugin) instead of a stored orphan token,
if that plugin is approved internally.
