#!/usr/bin/env bash
# Local demo only (dev-mode Vault, root token "root"): a group role that holds the app's privileges, a Vault
# dynamic role that creates a short-lived member of it per lease (2 min, at most 5 min), and an AppRole login
# with a periodic token. Run from demo-app/ after: docker compose up -d
set -euo pipefail
PSQL="docker compose exec -T postgres psql -U postgres -d demo -v ON_ERROR_STOP=1"
VAULT="docker compose exec -T -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN=root vault vault"

# The privileges live on a NOLOGIN group role; every dynamic user is created as a member of it.
$PSQL -c "CREATE ROLE app_rw NOLOGIN" -c "GRANT CONNECT ON DATABASE demo TO app_rw" \
      -c "GRANT USAGE ON SCHEMA public TO app_rw"

$VAULT secrets enable database
# Local demo connects Vault as the postgres superuser. In real environments use a dedicated Vault user
# with CREATEROLE, ADMIN OPTION on app_rw, and membership of pg_signal_backend (see the README).
$VAULT write database/config/demo-pg \
  plugin_name=postgresql-database-plugin \
  allowed_roles=app-dynamic \
  connection_url='postgresql://{{username}}:{{password}}@postgres:5432/demo?sslmode=disable' \
  username=postgres password=postgres
$VAULT write database/roles/app-dynamic db_name=demo-pg default_ttl=2m max_ttl=5m \
  creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE app_rw;" \
  revocation_statements="SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}'; DROP ROLE IF EXISTS \"{{name}}\";"

# AppRole for VAULT_AUTH=APPROLE: a periodic token (renewed for ever, never capped) and a secret ID that can be
# used more than once, so a re-login after a restart or a dropped token still works.
printf '%s\n' \
  'path "database/creds/app-dynamic" { capabilities = ["read"] }' \
  'path "sys/leases/renew"           { capabilities = ["update"] }' \
  'path "sys/leases/revoke"          { capabilities = ["update"] }' \
  'path "auth/token/lookup-self"     { capabilities = ["read"] }' \
  'path "auth/token/renew-self"      { capabilities = ["update"] }' \
  | $VAULT policy write demo-app -
$VAULT auth enable approle
$VAULT write auth/approle/role/demo-app token_policies=demo-app token_period=1h token_type=service \
  secret_id_num_uses=0 secret_id_ttl=0

echo "Ready. Start the app (from the repository root):"
echo "  TOKEN auth:   mvn -pl demo-app spring-boot:run"
echo "  AppRole auth: export VAULT_AUTH=APPROLE VAULT_REFRESH_BEFORE_EXPIRY=50m VAULT_EXPIRY_THRESHOLD=55m"
echo "                export VAULT_ROLE_ID=\$($VAULT read -field=role_id auth/approle/role/demo-app/role-id)"
echo "                export VAULT_SECRET_ID=\$($VAULT write -f -field=secret_id auth/approle/role/demo-app/secret-id)"
echo "                mvn -pl demo-app spring-boot:run"
echo "Watch it: curl localhost:8080/whoami  (a new database user about every 4.5 minutes)"
