# Vault database credentials for Spring Boot 4: proof of concept

Moving PostgreSQL credentials out of `application.yml` and into HashiCorp Vault, using the database secrets engine
(static roles), Spring Cloud Vault, Jenkins, and Vault Proxy on VMs.

> **Status:** design draft and proof of concept. Nothing here has been compiled, run, or reviewed against a real
> environment. Values in `<angle brackets>` are placeholders. Versions, Terraform variable names, and Vault option
> names must be checked against your own setup.

## Layout

| Path | What it is |
|---|---|
| [`docs/spring-vault-db-migration.md`](docs/spring-vault-db-migration.md) | Migration guide: credential model, concepts, GitHub/Terraform config flow, runtime flow, rotation period, steps, checklist |
| [`docs/postgres-static-role-diagnosis.md`](docs/postgres-static-role-diagnosis.md) | Diagnosing `ALTER ROLE ... PASSWORD` failures for a static role |
| [`docs/check-service-manager.md`](docs/check-service-manager.md) | How to tell whether the app runs under systemd, and what changes if it doesn't |
| [`scripts/check-service-manager.sh`](scripts/check-service-manager.sh) | Read-only check script for the above |
| [`deploy/`](deploy) | Jenkins + Ansible + Vault Proxy + systemd setup, with its runbook in [`deploy/README.md`](deploy/README.md) |
| [`demo/`](demo) | Local demo: Spring Boot app, Vault and PostgreSQL in Docker, credential refresh listener, auth-failure retry |

## Design in brief

1. Vault's database secrets engine owns the application account's password and rotates it (static role).
2. Jenkins mints a wrapped, single-use AppRole secret ID per VM at release time; Ansible places it on the VM.
3. Vault Proxy unwraps it, logs in, and keeps a periodic token renewed.
4. The Spring app reads credentials through the Proxy on `127.0.0.1:8100` and holds no secret ID and no Vault token.
5. After each rotation the app re-reads the password, updates the Hikari pool, and retries once on an
   authentication failure.
6. App restarts and rotations need no new secret ID; a VM reboot does (`REINIT_ONLY` Jenkins run).

## Never commit

- AppRole secret IDs, Vault tokens, or bootstrap (orphan) tokens
- The Vault connection user's (DB admin) credentials
- Any database password
