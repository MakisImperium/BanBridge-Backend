package org.backendbridge;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.flywaydb.core.Flyway;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;

/**
 * Database wrapper backed by HikariCP.
 */
public final class Db implements AutoCloseable {

    private final HikariDataSource ds;

    public Db(AppConfig.DbCfg cfg) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(cfg.jdbcUrl());
        hc.setUsername(cfg.username());
        hc.setPassword(cfg.password());

        hc.setMaximumPoolSize(10);
        hc.setMinimumIdle(2);
        hc.setConnectionTimeout(10_000);
        hc.setIdleTimeout(60_000);
        hc.setMaxLifetime(10 * 60_000);

        // Sitzung und Umrechnung immer in UTC: sonst verschieben sich Zeiten aus Java (z. B. Bann-Ende)
        // um den Abstand zwischen JVM-Zeitzone und Datenbank-Zeitzone
        hc.addDataSourceProperty("connectionTimeZone", "UTC");
        hc.addDataSourceProperty("forceConnectionTimeZoneToSession", "true");

        // MySQL useful defaults
        hc.addDataSourceProperty("cachePrepStmts", "true");
        hc.addDataSourceProperty("prepStmtCacheSize", "250");
        hc.addDataSourceProperty("prepStmtCacheSqlLimit", "2048");

        this.ds = new HikariDataSource(hc);
    }

    /**
     * Bringt das Schema auf den neuesten Stand (src/main/resources/db/migration).
     * Bestehende Datenbanken ohne Flyway-Historie werden als Version 1 übernommen.
     */
    public void migrate() {
        Flyway.configure()
                .dataSource(ds)
                .baselineOnMigrate(true)
                .baselineVersion("1")
                .load()
                .migrate();
    }

    public Connection getConnection() throws Exception {
        return ds.getConnection();
    }

    public boolean ping() {
        try (Connection c = ds.getConnection();
             PreparedStatement ps = c.prepareStatement("SELECT 1");
             ResultSet rs = ps.executeQuery()) {
            return rs.next();
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public void close() {
        ds.close();
    }
}