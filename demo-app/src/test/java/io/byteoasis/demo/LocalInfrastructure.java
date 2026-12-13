package io.byteoasis.demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/**
 * PostgreSQL and a dev-mode Vault, started once per test JVM and shared by the integration tests:
 * a dynamic role whose leases last 30 seconds (75 at most), and an AppRole that issues periodic tokens.
 */
final class LocalInfrastructure {

    static final String ROLE = "app-dynamic";
    static final String DEFAULT_TTL = "30s";
    static final String MAX_TTL = "75s";
    /** Same statements, 10-minute leases: for tests that must not see a scheduled rotation. */
    static final String LONG_ROLE = "app-dynamic-long";
    static final String APPROLE = "demo-app";
    static final String TOKEN_PERIOD = "1h";

    private static GenericContainer<?> postgres;
    private static GenericContainer<?> vault;
    private static String vaultAddr;
    private static String jdbcUrl;

    private LocalInfrastructure() {
    }

    static boolean dockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        }
        catch (Throwable ex) {
            return false;
        }
    }

    static synchronized void start() throws Exception {
        if (vault != null) {
            return;
        }
        Network network = Network.newNetwork();
        postgres = new GenericContainer<>(DockerImageName.parse("postgres:17-alpine"))
                .withNetwork(network)
                .withNetworkAliases("postgres")
                .withEnv("POSTGRES_USER", "postgres")
                .withEnv("POSTGRES_PASSWORD", "postgres")
                .withEnv("POSTGRES_DB", "demo")
                .withExposedPorts(5432)
                .waitingFor(Wait.forLogMessage(".*database system is ready to accept connections.*\\n", 2));
        vault = new GenericContainer<>(DockerImageName.parse("hashicorp/vault:1.20"))
                .withNetwork(network)
                .withEnv("VAULT_DEV_ROOT_TOKEN_ID", "root")
                .withEnv("VAULT_DEV_LISTEN_ADDRESS", "0.0.0.0:8200")
                .withExposedPorts(8200)
                .waitingFor(Wait.forHttp("/v1/sys/health").forStatusCode(200));
        postgres.start();
        vault.start();

        jdbcUrl = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/demo";
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "postgres", "postgres");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE ROLE app_rw NOLOGIN");
            statement.execute("GRANT CONNECT ON DATABASE demo TO app_rw");
            statement.execute("GRANT USAGE ON SCHEMA public TO app_rw");
        }

        vaultAddr = "http://" + vault.getHost() + ":" + vault.getMappedPort(8200);
        // Database secrets engine with two dynamic roles: each lease is a new member of app_rw
        vaultPost("sys/mounts/database", "{\"type\":\"database\"}");
        vaultPost("database/config/demo-pg", """
                {"plugin_name":"postgresql-database-plugin","allowed_roles":"%s,%s",
                 "connection_url":"postgresql://{{username}}:{{password}}@postgres:5432/demo?sslmode=disable",
                 "username":"postgres","password":"postgres"}""".formatted(ROLE, LONG_ROLE));
        for (String[] role : new String[][] { { ROLE, DEFAULT_TTL, MAX_TTL }, { LONG_ROLE, "10m", "1h" } }) {
            vaultPost("database/roles/" + role[0], """
                    {"db_name":"demo-pg","default_ttl":"%s","max_ttl":"%s",
                     "creation_statements":["CREATE ROLE \\"{{name}}\\" WITH LOGIN PASSWORD '{{password}}' VALID UNTIL '{{expiration}}' IN ROLE app_rw;"],
                     "revocation_statements":["SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '{{name}}';","DROP ROLE IF EXISTS \\"{{name}}\\";"]}"""
                    .formatted(role[1], role[2]));
        }

        // AppRole issuing periodic service tokens; secret IDs can be used any number of times
        vaultPost("sys/policies/acl/" + APPROLE, """
                {"policy":"path \\"database/creds/%s\\" { capabilities = [\\"read\\"] }\\npath \\"database/creds/%s\\" { capabilities = [\\"read\\"] }\\npath \\"sys/leases/renew\\" { capabilities = [\\"update\\"] }\\npath \\"sys/leases/revoke\\" { capabilities = [\\"update\\"] }\\npath \\"auth/token/lookup-self\\" { capabilities = [\\"read\\"] }\\npath \\"auth/token/renew-self\\" { capabilities = [\\"update\\"] }"}"""
                .formatted(ROLE, LONG_ROLE));
        vaultPost("sys/auth/approle", "{\"type\":\"approle\"}");
        vaultPost("auth/approle/role/" + APPROLE, """
                {"token_policies":"%s","token_period":"%s","token_type":"service",
                 "secret_id_num_uses":0,"secret_id_ttl":"0"}""".formatted(APPROLE, TOKEN_PERIOD));
    }

    static String vaultAddr() {
        return vaultAddr;
    }

    static String jdbcUrl() {
        return jdbcUrl;
    }

    /** Revokes a lease as an operator would: Vault runs the role's revocation statements at once. */
    static void revokeLease(String leaseId) throws Exception {
        vaultCall("POST", "sys/leases/revoke", "{\"lease_id\":\"" + leaseId + "\"}");
    }

    /** A superuser connection, to look at sessions and roles from the outside. */
    static Connection admin() throws Exception {
        return DriverManager.getConnection(jdbcUrl, "postgres", "postgres");
    }

    static String roleId() throws Exception {
        return field(vaultCall("GET", "auth/approle/role/" + APPROLE + "/role-id", null), "role_id");
    }

    static String newSecretId() throws Exception {
        return field(vaultCall("POST", "auth/approle/role/" + APPROLE + "/secret-id", "{}"), "secret_id");
    }

    /** Freezes Vault's process: connections are accepted but nothing answers, like a network outage. */
    static void pauseVault() {
        DockerClientFactory.instance().client().pauseContainerCmd(vault.getContainerId()).exec();
    }

    static void unpauseVault() {
        DockerClientFactory.instance().client().unpauseContainerCmd(vault.getContainerId()).exec();
    }

    private static void vaultPost(String path, String json) throws Exception {
        vaultCall("POST", path, json);
    }

    private static String vaultCall(String method, String path, String json) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(vaultAddr + "/v1/" + path))
                .header("X-Vault-Token", "root")
                .header("Content-Type", "application/json");
        builder = "GET".equals(method) ? builder.GET() : builder.POST(HttpRequest.BodyPublishers.ofString(json));
        HttpResponse<String> response = HttpClient.newHttpClient().send(builder.build(),
                HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("Vault " + path + " -> " + response.statusCode() + ": " + response.body());
        }
        return response.body();
    }

    private static String field(String json, String name) {
        Matcher m = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        if (!m.find()) {
            throw new IllegalStateException("No " + name + " in Vault response");
        }
        return m.group(1);
    }
}
