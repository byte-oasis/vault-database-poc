package io.byteoasis.vault.dbcredentials;

import java.util.function.Consumer;

import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.ObjectProvider;

/**
 * After a rotation, asks every Hikari pool to retire its connections: idle ones close now, busy ones close
 * when they are returned, and the pool opens replacements as the new user. Nothing is interrupted, and the
 * old user's connections are gone well before Vault drops that user at the end of its lease.
 */
class HikariPoolEvictor implements Consumer<DbCredentials> {

    private static final Logger log = LoggerFactory.getLogger(HikariPoolEvictor.class);

    private final ObjectProvider<HikariDataSource> dataSources;

    HikariPoolEvictor(ObjectProvider<HikariDataSource> dataSources) {
        this.dataSources = dataSources;
    }

    @Override
    public void accept(DbCredentials fresh) {
        dataSources.orderedStream().forEach(ds -> {
            HikariPoolMXBean pool = ds.getHikariPoolMXBean();
            if (pool != null) {
                pool.softEvictConnections();
                log.info("Pool '{}': retiring connections of the previous user; new ones log in as {}",
                        ds.getPoolName(), fresh.username());
            }
        });
    }
}
