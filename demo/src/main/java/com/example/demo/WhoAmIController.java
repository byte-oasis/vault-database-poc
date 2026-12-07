package com.example.demo;

import java.util.Map;

import com.zaxxer.hikari.HikariDataSource;
import javax.sql.DataSource;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
class WhoAmIController {

    private final JdbcClient jdbc;
    private final DataSource dataSource;

    WhoAmIController(JdbcClient jdbc, DataSource dataSource) {
        this.jdbc = jdbc;
        this.dataSource = dataSource;
    }

    /** Shows which DB user the pool is currently using. Never return the password. */
    @GetMapping("/whoami")
    Map<String, Object> whoami() throws Exception {
        String user = jdbc.sql("select current_user").query(String.class).single();
        String db = jdbc.sql("select current_database()").query(String.class).single();
        var hikari = dataSource.unwrap(HikariDataSource.class);
        var pool = hikari.getHikariPoolMXBean();
        return Map.of(
            "dbUser", user,
            "database", db,
            "poolActive", pool.getActiveConnections(),
            "poolIdle", pool.getIdleConnections());
    }
}
