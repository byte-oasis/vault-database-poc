#!/usr/bin/env bash
# Local demo only (dev-mode Vault, root token "root"): creates the app's database user, a Vault static role
# that rotates every 60 s, and an AppRole login with a periodic token for the "approle" profile.
# Run from demo-app/ after: docker compose up -d
set -euo pipefail
PSQL="docker compose exec -T postgres psql -U postgres -d demo -v ON_ERROR_STOP=1"
VAULT="docker compose exec -T -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN=root vault vault"

$PSQL -c "CREATE ROLE app_user LOGIN PASSWORD 'initial'" -c "GRANT CONNECT ON DATABASE demo TO app_user"

$VAULT secrets enable database
# Local demo connects Vault as the postgres superuser. In real environments use a dedicated
# connection user with ADMIN on the application role only (PostgreSQL 16+), never the app's account.
$VAULT write database/config/demo-pg \
  plugin_name=postgresql-database-plugin \
  allowed_roles=app-static \
  connection_url='postgresql://{{username}}:{{password}}@postgres:5432/demo?sslmode=disable' \
  username=postgres password=postgres
$VAULT write database/static-roles/app-static db_name=demo-pg username=app_user rotation_period=60s

# AppRole for the "approle" profile: a periodic token (renewed for ever, never capped) and a secret ID
# that can be used more than once, so a re-login after a restart or a dropped token still works.
printf '%s\n' \
  'path "database/static-creds/app-static" { capabilities = ["read"] }' \
  'path "auth/token/lookup-self"           { capabilities = ["read"] }' \
  'path "auth/token/renew-self"            { capabilities = ["update"] }' \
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
