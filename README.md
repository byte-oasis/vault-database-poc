# Vault database credentials for Spring Boot 4: proof of concept

Moving PostgreSQL credentials out of `application.yml` and into HashiCorp Vault, using the database secrets engine
(static roles), Spring Cloud Vault, and an AAP (Ansible Automation Platform) deployment on VMs with systemd.

> **Status:** design draft and proof of concept. Nothing here has run against a real AAP, Vault or host. Values in
> `<angle brackets>` and names such as `app_vault` are placeholders. Versions, Vault option names and the Secret ID
> lifetime must be confirmed for your environment.

## Layout

| Path | What it is |
|---|---|
| [`aap/`](aap) | **Deployment design**: AAP credential type, per-host Secret ID tasks, `start.sh`, systemd unit, Spring properties, issuer-token renewal, DEV test checklist ([`aap/README.md`](aap/README.md)) |
| [`docs/spring-vault-db-migration.md`](docs/spring-vault-db-migration.md) | Migration guide: credential model, concepts, Vault config through GitHub/Terraform, runtime flow, rotation period, steps, checklist |
| [`docs/postgres-static-role-diagnosis.md`](docs/postgres-static-role-diagnosis.md) | Diagnosing `ALTER ROLE ... PASSWORD` failures for a static role |
| [`docs/check-service-manager.md`](docs/check-service-manager.md) | Whether the app runs under systemd, and moving it off `nohup` |
| [`scripts/check-service-manager.sh`](scripts/check-service-manager.sh) | Read-only check script for the above |
| [`demo/`](demo) | Local demo: Spring Boot app, Vault and PostgreSQL in Docker, static-role credential refresher, auth-failure retry |

## Design in brief

1. Jenkins/DevX builds the JAR with no secrets and starts the AAP job with non-secret Vault settings.
2. AAP injects an **issuer token** (custom credential type) on the deployment gateway. It can only create and revoke
   Secret IDs for one AppRole.
3. For each host, the gateway mints a **Secret ID** bound to that host's IP and writes it to
   `/etc/<app>/vault.env` (root only).
4. systemd reads that file as root and starts `start.sh`, which checks its inputs and `exec`s Java.
5. Spring Cloud Vault logs in with the Role ID and Secret ID, gets a periodic token, and reads the static role's
   database credentials.
6. After the health check passes, the gateway revokes the host's previous Secret ID.
7. Vault rotates the database password on its own; app code (not Spring Cloud Vault, which reads static-role
   credentials only at startup) re-reads it just after each rotation and refreshes the Hikari pool
   (see [`demo/`](demo)).

**Decide first:** how long a Secret ID lives. A long-lived, host-bound Secret ID lets restarts and reboots work by
themselves; a 5-minute single-use one means every restart goes through AAP. See [`aap/README.md`](aap/README.md#0-decide-first-secret-id-lifetime).

## Never commit

- Secret IDs, Vault tokens, or the issuer token
- Vault's database connection (admin) credentials
- Any database password
