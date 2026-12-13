package io.byteoasis.demo;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import javax.sql.DataSource;

import io.byteoasis.vault.dbcredentials.DbCredentialManager;
import io.byteoasis.vault.dbcredentials.DbCredentials;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Shows which database user the app is connected as, and when its lease ends. Never returns the password. */
@RestController
class WhoAmIController {

    private final DataSource dataSource;
    private final DbCredentialManager credentials;

    WhoAmIController(DataSource dataSource, DbCredentialManager credentials) {
        this.dataSource = dataSource;
        this.credentials = credentials;
    }

    @GetMapping("/whoami")
    Map<String, Object> whoami() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rs = statement.executeQuery("select current_user")) {
            rs.next();
            DbCredentials current = credentials.current();
            return Map.of(
                    "dbUser", rs.getString(1),
                    "credentialsIssuedAt", current.issuedAt().toString(),
                    "leaseExpiresAt", current.expiresAt().toString());
        }
    }
}
