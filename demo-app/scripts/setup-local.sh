#!/usr/bin/env bash
# Local demo only: creates the app's database user and a Vault static role that rotates every 60 s.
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

echo "Ready. Start the app with: mvn -pl demo-app spring-boot:run   (from the repository root)"
