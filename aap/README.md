# AAP + Vault deployment: detailed design

This builds on the current flow (Jenkins/DevX → AAP job → gateway → core playbook → `start.sh` → Spring Cloud Vault)
and folds in the review fixes. Files in this folder are drop-in replacements or additions for the core role. Names are generic placeholders
(`app_vault`, `APP_VAULT_SECRET_ID`, role `app-vault`); rename them to your project's conventions.

> Not yet run against AAP, Vault or a real host. YAML parses, templates render, and `start.sh`'s three failure
> paths were tested locally. Items marked **Verify** need a DEV run.

## 0. Decide first: Secret ID lifetime

Everything else works with either profile; only the Vault role settings and the restart rule change.

| | Profile A: short-lived (current 5 min, single use) | Profile B: long-lived, host-bound |
|---|---|---|
| `secret_id_ttl` / `secret_id_num_uses` | 5 min / 1 | e.g. 30 days / 0 (unlimited), needs approval |
| Binding | not needed (expires anyway) | `cidr_list` + `token_bound_cidrs` = host IP (done by `vault.yml`) |
| Token | **periodic** (`token_period`, e.g. 1 h) so the app never has to log in again | periodic as well |
| App crash or `systemctl restart` | Login fails, unit stops after 3 tries; **restart = re-run the AAP job for that host** | Works, until the Secret ID expires |
| VM reboot | Same: re-run the AAP job | Works |
| Old Secret IDs | Expire by themselves | Revoked by the next deploy (`vault.yml`) |

Recommendation: ask the Vault team and control owner for Profile B. If they keep Profile A, document "restart only
through AAP" in the runbook, or move to a Vault Proxy design, where app restarts never need a Secret ID (an earlier version of this repo had
one under `deploy/`; see commit `f4c6e21`).

## 1. AAP credential type (`aap/credential-type.yml`)

| Decision | Why |
|---|---|
| One custom type, "Vault Secret ID issuer", with a single secret field `vault_token` | AAP stores and masks it; it never appears in extra vars, surveys or job output |
| Injected only as `APP_SECRET_ID_ISSUER_TOKEN` (environment) | Ansible reads it with `lookup('env')` on the gateway; nothing writes it to a file or command line |
| Non-secret field `token_owner` | Operators know who renews it |
| One credential per environment, attached to that environment's job template | A DEV token can't mint UAT Secret IDs |
| Policy on the token: `update` on `auth/approle/role/<role>/secret-id` and `secret-id-accessor/destroy` only, `token_bound_cidrs` = gateway address | A leaked token can mint and revoke logins for one role, from one place, and read nothing |

**Add to the issuer policy:** `update` on `auth/approle/role/<role>/secret-id-accessor/destroy` (needed for revoking
old Secret IDs). Ask the Vault team whether AAP can authenticate with JWT/workload identity instead of a stored token.

## 2. Per-host Secret ID (`roles/.../tasks/vault.yml`)

Order on each host:

1. Check settings and that the issuer token is present (gateway only).
2. Read the accessor of the Secret ID currently installed.
3. Mint a new Secret ID from the gateway (`delegate_to: localhost`), with a request body that:
   - binds it to the host's IP (`cidr_list`, `token_bound_cidrs`), skipped with `app_vault_bind_cidr: false`;
   - adds `metadata` (host, release) so Vault's audit log shows which host and release each login came from.
4. Write `/etc/<app>/vault.env` (root:root 0600) and the accessor file.
5. Install properties, `start.sh` and the systemd unit; stop any legacy `nohup` copy once.
6. `systemctl restart`, then wait for `/actuator/health` = `UP` (includes the database check).
7. Only then revoke the previous Secret ID by accessor (400 = already expired, not fatal).

**Verify:** the IP Vault sees for each host. Behind NAT or a proxy it differs from `ansible_default_ipv4`; set
`app_vault_source_ip` per host, or the login will be refused. Also confirm that your Vault version accepts
`token_bound_cidrs` and a JSON-string `metadata` on Secret ID creation.

## 3. Files on the host

| Path | Owner / mode | Secret? | Read by |
|---|---|---|---|
| `/etc/<app>/vault.env` | root:root 0600 | **Yes** (`APP_VAULT_SECRET_ID=...`) | systemd only, as root |
| `/etc/<app>/secret-id.accessor` | root:root 0600 | No (identifier) | Ansible, to revoke later |
| `<app_home>/vault/application-vault.properties` | app:app 0640 | No | The app |
| `<app_home>/start.sh` | root:app 0750 | No | systemd, as the app user |
| `/etc/systemd/system/<app>.service` | root:root 0644 | No | systemd |

Change from the current plan: the Secret ID file is no longer readable by the app account. systemd reads it as root
and passes the value only to the JVM's environment, which only the app's own user and root can see.

## 4. `start.sh` (`templates/spring-boot.start.sh.j2`)

Its job shrinks to checks and `exec`:

| Does | Exit code |
|---|---|
| Refuses to run outside systemd (no `INVOCATION_ID`), so nobody starts a second copy with `nohup` | 64 |
| Fails clearly if the Secret ID or the properties file is missing, without printing either | 78 |
| Appends the Vault properties to `spring.config.additional-location` | |
| `exec java ...` so the JVM replaces the shell and systemd supervises Java directly | |

Removed from the old script: `nohup`, `&`, the "already running" check (systemd does it), and reading the secret
file. The unit has `RestartPreventExitStatus=64 78`, so configuration errors don't loop.

## 5. systemd unit (`templates/app.service.j2`)

| Setting | Why |
|---|---|
| `EnvironmentFile=-/etc/<app>/vault.env` | Root reads the secret; the app account never needs file access |
| `Restart=on-failure`, `RestartSec=15` | Crash recovery (useful in Profile B) |
| `StartLimitBurst=3` per 300 s | An expired Secret ID stops after 3 tries instead of looping |
| `SuccessExitStatus=143` | Normal JVM stop isn't a failure |
| `NoNewPrivileges`, `PrivateTmp`, `UMask=0027` | Basic hardening |

## 6. Spring properties (`templates/application-vault.properties.j2`)

- `static-role=true` with your nested backend path. **Verify** in DEV that it reads `static-creds/<role>` under that mount.
- Session lifecycle on, so the (periodic) token is renewed.
- `fail-fast=true`, so a bad login stops startup instead of starting without credentials.
- `hikari.max-lifetime=20m`; keep it shorter than the rotation period.
- Optional trust store, if the Vault CA isn't in the JVM's default trust store.

**Still needed in the application code:** `StaticDbCredentialRefresher` and the single retry on authentication
failure (`AuthRetryDataSource`, `VaultPoolUpdater`), all in [`demo/`](../demo). Spring Cloud Vault reads static-role
credentials only once at startup, because they carry no renewable lease; the lifecycle settings above do not re-read
them. Without these classes, new connections fail with `28P01` once Hikari retires the connections opened before
the first rotation.

## 7. Issuer token renewal (`playbooks/renew-issuer-token.yml`)

Schedule it daily in AAP with the same credential. It renews the token and fails, which triggers AAP notifications,
when less than 7 days remain. This only helps if the token is renewable; agree the token type with the Vault team.

## 8. DEV test checklist

1. Fresh deploy: health `UP`, `vault.env` is root 0600, app user cannot `cat` it.
2. `systemctl restart <app>`: Profile B starts; Profile A fails and stops after 3 tries (expected).
3. Reboot: same as 2.
4. Force a rotation (`vault write -f <mount>/rotate-role/<role>`): the app keeps working.
5. Second deploy: the old accessor is revoked (`vault list auth/approle/role/<role>/secret-id` shows one per host).
6. Run `start.sh` by hand: refused with exit 64.
7. Issuer token with short TTL: renewal job fails and notifies.
8. Grep the AAP job output for the Secret ID and token: nothing found.
