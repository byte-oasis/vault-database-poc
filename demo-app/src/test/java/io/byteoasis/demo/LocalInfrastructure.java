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
 * a static role that rotates every 20 seconds, and an AppRole that issues periodic tokens.
 */
final class LocalInfrastructure {

    static final String ROLE = "app-static";
    static final String ROTATION_PERIOD = "20s";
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
            statement.execute("CREATE ROLE app_user LOGIN PASSWORD 'initial'");
            statement.execute("GRANT CONNECT ON DATABASE demo TO app_user");
        }

        vaultAddr = "http://" + vault.getHost() + ":" + vault.getMappedPort(8200);
        // Database secrets engine with one static role
        vaultPost("sys/mounts/database", "{\"type\":\"database\"}");
        vaultPost("database/config/demo-pg", """
                {"plugin_name":"postgresql-database-plugin","allowed_roles":"%s",
                 "connection_url":"postgresql://{{username}}:{{password}}@postgres:5432/demo?sslmode=disable",
                 "username":"postgres","password":"postgres"}""".formatted(ROLE));
        vaultPost("database/static-roles/" + ROLE, """
                {"db_name":"demo-pg","username":"app_user","rotation_period":"%s"}""".formatted(ROTATION_PERIOD));

        // AppRole issuing periodic service tokens; secret IDs can be used any number of times
        vaultPost("sys/policies/acl/" + APPROLE, """
                {"policy":"path \\"database/static-creds/%s\\" { capabilities = [\\"read\\"] }\\npath \\"auth/token/lookup-self\\" { capabilities = [\\"read\\"] }\\npath \\"auth/token/renew-self\\" { capabilities = [\\"update\\"] }"}"""
                .formatted(ROLE));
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
