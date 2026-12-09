package io.byteoasis.demo;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** PostgreSQL and a dev-mode Vault with a static role that rotates every 20 seconds. */
final class LocalInfrastructure {

    static final String ROLE = "app-static";
    static final String ROTATION_PERIOD = "20s";

    private static Network network;
    private static GenericContainer<?> postgres;
    private static GenericContainer<?> vault;

    private LocalInfrastructure() {
    }

    static void start() throws Exception {
        network = Network.newNetwork();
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

        String jdbcUrl = "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432) + "/demo";
        try (Connection connection = DriverManager.getConnection(jdbcUrl, "postgres", "postgres");
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE ROLE app_user LOGIN PASSWORD 'initial'");
            statement.execute("GRANT CONNECT ON DATABASE demo TO app_user");
        }

        String vaultAddr = "http://" + vault.getHost() + ":" + vault.getMappedPort(8200);
        vaultWrite(vaultAddr, "sys/mounts/database", "{\"type\":\"database\"}");
        vaultWrite(vaultAddr, "database/config/demo-pg", """
                {"plugin_name":"postgresql-database-plugin","allowed_roles":"%s",
                 "connection_url":"postgresql://{{username}}:{{password}}@postgres:5432/demo?sslmode=disable",
                 "username":"postgres","password":"postgres"}""".formatted(ROLE));
        vaultWrite(vaultAddr, "database/static-roles/" + ROLE, """
                {"db_name":"demo-pg","username":"app_user","rotation_period":"%s"}""".formatted(ROTATION_PERIOD));

        System.setProperty("spring.cloud.vault.uri", vaultAddr);
        System.setProperty("spring.cloud.vault.token", "root");
        System.setProperty("spring.datasource.url", jdbcUrl);
    }

    static void stop() {
        System.clearProperty("spring.cloud.vault.uri");
        System.clearProperty("spring.cloud.vault.token");
        System.clearProperty("spring.datasource.url");
        if (vault != null) {
            vault.stop();
        }
        if (postgres != null) {
            postgres.stop();
        }
        if (network != null) {
            network.close();
        }
    }

    private static void vaultWrite(String vaultAddr, String path, String json) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(vaultAddr + "/v1/" + path))
                .header("X-Vault-Token", "root")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json))
                .build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() / 100 != 2) {
            throw new IllegalStateException("Vault " + path + " -> " + response.statusCode() + ": " + response.body());
        }
    }
}
