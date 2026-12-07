# Diagnosing a static role rotation failure (`ALTER ROLE ... PASSWORD`)

A Vault PostgreSQL static role rotates the password of an **existing** database user. Vault does that with its
**connection user** (the user configured in the database secrets engine connection), so that user needs authority
over the target role. Ordinary object privileges (`SELECT`, `INSERT`, schema grants) do not fix an
`ALTER ROLE ... PASSWORD` failure.

## Two database accounts

| | Connection user (`<vault-connection-user>`) | Application account (`<static-role-db-user>`) |
|---|---|---|
| Used by | Only Vault | Only the app |
| Purpose | Runs `ALTER ROLE ... PASSWORD` to rotate the app account | Runs the app's queries |
| Needs | Authority over the app role (admin on that role, or `CREATEROLE` on older PostgreSQL) | Object privileges: `CONNECT`, `SELECT`, `INSERT`, schema access |
| Password lives | In the Vault database connection config | In Vault, rotated and read by the app |

The application account must exist before the static role is created. The app never uses the connection user.

## Steps (stop at the first one that fails)

### 1. Confirm which user Vault connects as

```bash
vault read -namespace=<ns> database/config/<connection-name>
vault read -namespace=<ns> database/static-roles/<role>
```

Check `connection_details.username` in the first, and `username` plus `rotation_statements` in the second. With no
statements set, Vault uses its default `ALTER USER "{{name}}" WITH PASSWORD '{{password}}';`.

### 2. Inspect the roles (DBA, connected as the connection user)

```sql
SELECT current_user, session_user;
SELECT version();
SELECT rolname, rolsuper, rolcreaterole, rolcanlogin
FROM pg_roles
WHERE rolname IN ('<vault-connection-user>', '<static-role-db-user>');
SELECT g.rolname AS granted_role, m.admin_option
FROM pg_auth_members m
JOIN pg_roles r ON r.oid = m.member
JOIN pg_roles g ON g.oid = m.roleid
WHERE r.rolname = '<vault-connection-user>';
```

On PostgreSQL 16 and later, `CREATEROLE` alone does not let a user alter arbitrary roles; it needs `ADMIN OPTION`
on the target. On older versions `CREATEROLE` is enough for non-superusers. Confirm for your version.

### 3. Reproduce outside Vault (DBA, still as the connection user)

```sql
BEGIN;
ALTER ROLE "<static-role-db-user>" WITH PASSWORD 'dummy-test-value';
ROLLBACK;
```

- `SQLSTATE 42501` (permission denied): a PostgreSQL permission problem, go to step 4.
- Success: Vault probably authenticates as a different user, recheck step 1.

### 4. Fix the permission (DBA, through your approval process)

PostgreSQL 16 and later, narrowest grant:

```sql
GRANT "<static-role-db-user>" TO "<vault-connection-user>"
  WITH ADMIN TRUE, INHERIT FALSE, SET FALSE;
```

Older versions need `ALTER ROLE "<vault-connection-user>" CREATEROLE;`, which is broader. Do not grant `SUPERUSER`
unless that is your approved design.

### 5. Re-run and verify

Do not change the Terraform or static role definition. Re-run the PR or pipeline operation. Direct test in DEV:

```bash
vault write -namespace=<ns> -f database/rotate-role/<role>
vault read  -namespace=<ns> database/static-creds/<role>   # prints the live password: DEV only, clear the terminal
```

A healthy result shows the username, a `last_vault_rotation` time, and a `ttl`.
