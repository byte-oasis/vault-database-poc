#!/usr/bin/env bash
# Local demo setup. Run after: docker compose up -d
set -euo pipefail
export VAULT_ADDR=http://localhost:8200 VAULT_TOKEN=root
V="docker compose exec -T -e VAULT_ADDR=http://127.0.0.1:8200 -e VAULT_TOKEN=root vault vault"

# 1. Postgres: Vault's admin user + the existing account to be rotated
docker compose exec -T postgres psql -U postgres -d demo <<SQL
CREATE ROLE vaultadmin LOGIN CREATEROLE PASSWORD 'vaultadminpw';
CREATE ROLE app_static LOGIN PASSWORD 'initial';
GRANT CONNECT ON DATABASE demo TO app_static;
SQL

# 2. Database secrets engine + connection
$V secrets enable database
$V write database/config/demo-pg \
  plugin_name=postgresql-database-plugin \
  allowed_roles="demo-static,demo-dynamic" \
  connection_url="postgresql://{{username}}:{{password}}@postgres:5432/demo?sslmode=disable" \
  username=vaultadmin password=vaultadminpw

# 3a. Static role: existing account, Vault rotates its password
$V write database/static-roles/demo-static \
  db_name=demo-pg username=app_static rotation_period=60s

# 3b. Dynamic role: new account per lease
$V write database/roles/demo-dynamic \
  db_name=demo-pg default_ttl=2m max_ttl=10m \
  creation_statements="CREATE ROLE \"{{name}}\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}'; GRANT CONNECT ON DATABASE demo TO \"{{name}}\";"

# 4. Least-privilege policy: read the two creds paths only
echo 'path "database/static-creds/demo-static" { capabilities = ["read"] }
path "database/creds/demo-dynamic" { capabilities = ["read"] }' | $V policy write demo-app -

# 5. AppRole for the workload
$V auth enable approle
$V write auth/approle/role/demo-app token_policies=demo-app token_ttl=15m token_max_ttl=1h
ROLE_ID=$($V read -field=role_id auth/approle/role/demo-app/role-id)
SECRET_ID=$($V write -f -field=secret_id auth/approle/role/demo-app/secret-id)

echo
echo "export VAULT_ROLE_ID=$ROLE_ID"
echo "export VAULT_SECRET_ID=$SECRET_ID"
