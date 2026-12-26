package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.config.ServerConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPool;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * Owns the HikariCP MySQL pool, Redis leaderboard handle, startup schema migrations,
 * and exposes cohesive domain repositories.
 */
public class DatabaseManager {
    private static final Logger logger = LoggerFactory.getLogger(DatabaseManager.class);

    private HikariDataSource dataSource;
    private volatile JedisPool jedisPool;
    private ServerConfig config;

    private final UserRepository users;
    private final BeatmapRepository beatmaps;
    private final ScoreRepository scores;
    private final RankingRepository rankings;
    private final AnticheatRepository anticheat;
    private final TelemetryRepository telemetry;

    public DatabaseManager() {
        this.users = new UserRepository(this);
        this.beatmaps = new BeatmapRepository(this);
        this.scores = new ScoreRepository(this, this.users, this.beatmaps);
        this.rankings = new RankingRepository(this);
        this.anticheat = new AnticheatRepository(this, this.users);
        this.telemetry = new TelemetryRepository(this);
    }

    public UserRepository users() { return users; }
    public BeatmapRepository beatmaps() { return beatmaps; }
    public ScoreRepository scores() { return scores; }
    public RankingRepository rankings() { return rankings; }
    public AnticheatRepository anticheat() { return anticheat; }
    public TelemetryRepository telemetry() { return telemetry; }

    public ServerConfig getConfig() { return config; }

    public void setJedisPool(JedisPool jedisPool) {
        this.jedisPool = jedisPool;
    }

    public JedisPool getJedisPool() {
        return jedisPool;
    }

    static String sanitizeUtf8mb3(String s, int maxLen) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(s.length(), maxLen));
        for (int i = 0; i < s.length() && sb.length() < maxLen; ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            if (cp <= 0xFFFF) sb.append((char) cp);
        }
        return sb.toString();
    }

    public void init(ServerConfig config) {
        this.config = config;
        HikariConfig hikariConfig = new HikariConfig();
        String jdbcUrl = String.format(
                "jdbc:mysql://%s:%d/%s?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=%s&characterEncoding=UTF-8",
                config.dbHost, config.dbPort, config.dbName, config.dbTimezone
        );
        hikariConfig.setJdbcUrl(jdbcUrl);
        hikariConfig.setUsername(config.dbUser);
        hikariConfig.setPassword(config.dbPass);
        hikariConfig.setMaximumPoolSize(30);
        hikariConfig.setMinimumIdle(5);
        hikariConfig.setConnectionTimeout(3000);
        hikariConfig.setIdleTimeout(60000);
        hikariConfig.setMaxLifetime(1800000);
        hikariConfig.setPoolName("LazerHikariPool");

        try {
            this.dataSource = new HikariDataSource(hikariConfig);
            logger.info("Connected to MySQL database [{}] at {}:{}", config.dbName, config.dbHost, config.dbPort);
            ensureLazerScoreColumn();
            ensureTelemetryTable();
            ensureAnticheatFlagsTable();
            ensureAnticheatCommandsTable();
            ensureScorePinsTable();
        } catch (Exception e) {
            logger.error("Failed to connect to MySQL database: {}", e.getMessage());
            throw new IllegalStateException("Failed to initialize MySQL database", e);
        }
    }

    public Connection getConnection() throws SQLException {
        if (dataSource == null) {
            throw new SQLException("DatabaseManager is not initialized or datasource is null");
        }
        return dataSource.getConnection();
    }

    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    private void ensureLazerScoreColumn() {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), null, "scores", "lazer_score")) {
                if (!rs.next()) {
                    logger.info("Adding 'lazer_score' column to scores table...");
                    stmt.executeUpdate("ALTER TABLE scores ADD COLUMN lazer_score BIGINT NOT NULL DEFAULT 0");
                    logger.info("'lazer_score' column added successfully.");
                }
            }
        } catch (Exception e) {
            logger.warn("Could not check/add lazer_score column: {}", e.getMessage());
        }
    }

    /** The commands of the anti-cheat that were carried out: a command_id is executed once, however often it is delivered. */
    private void ensureAnticheatCommandsTable() {
        String sql = "CREATE TABLE IF NOT EXISTS anticheat_commands (" +
                "command_id VARCHAR(64) PRIMARY KEY, " +
                "type VARCHAR(16) NOT NULL, " +
                "user_id INT NOT NULL, " +
                "executed_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, " +
                "INDEX idx_command_user (user_id)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
        } catch (SQLException e) {
            logger.warn("Could not check/create anticheat_commands table: {}", e.getMessage());
        }
    }

    private void ensureAnticheatFlagsTable() {
        String sql = "CREATE TABLE IF NOT EXISTS anticheat_flags (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "user_id INT NOT NULL, " +
                "username VARCHAR(64) NOT NULL, " +
                "ip VARCHAR(45) NOT NULL DEFAULT '', " +
                "code VARCHAR(32) NOT NULL, " +
                "reason VARCHAR(1024) NOT NULL, " +
                "client_version VARCHAR(64), " +
                "hint VARCHAR(512), " +
                "source VARCHAR(64), " +
                "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, " +
                "INDEX idx_flag_user (user_id), " +
                "INDEX idx_flag_code (code)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);

            // Tables created by earlier versions lack the columns used by the API-driven flow.
            for (String column : new String[] {"hint VARCHAR(512)", "source VARCHAR(64)"}) {
                String name = column.substring(0, column.indexOf(' '));
                try (ResultSet rs = conn.getMetaData().getColumns(conn.getCatalog(), null, "anticheat_flags", name)) {
                    if (!rs.next()) {
                        stmt.executeUpdate("ALTER TABLE anticheat_flags ADD COLUMN " + column);
                    }
                }
            }
            stmt.executeUpdate("ALTER TABLE anticheat_flags MODIFY ip VARCHAR(45) NOT NULL DEFAULT ''");
            logger.info("anticheat_flags table verified.");
        } catch (Exception e) {
            logger.warn("Could not check/create anticheat_flags table: {}", e.getMessage());
        }
    }

    private void ensureScorePinsTable() {
        String sql = "CREATE TABLE IF NOT EXISTS score_pins (" +
                "score_id BIGINT NOT NULL PRIMARY KEY, " +
                "user_id INT NOT NULL, " +
                "pinned_order INT NOT NULL DEFAULT 0, " +
                "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, " +
                "INDEX idx_score_pins_user (user_id)) DEFAULT CHARSET=utf8mb4";
        try (Connection conn = getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
        } catch (SQLException e) {
            logger.warn("Could not check/create score_pins table: {}", e.getMessage());
        }
    }

    private void ensureTelemetryTable() {
        String sql = "CREATE TABLE IF NOT EXISTS user_telemetry (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "user_id INT NOT NULL, " +
                "username VARCHAR(64) NOT NULL, " +
                "ip VARCHAR(45) NOT NULL, " +
                "system_fingerprint VARCHAR(64) NOT NULL, " +
                "hardware_hash VARCHAR(64) NOT NULL, " +
                "os VARCHAR(128), " +
                "lazer_version VARCHAR(64), " +
                "arch VARCHAR(32), " +
                "cpu VARCHAR(128), " +
                "cores INT, " +
                "gpu VARCHAR(128), " +
                "ram_mb INT, " +
                "resolution VARCHAR(64), " +
                "refresh_rate INT, " +
                "locale VARCHAR(32), " +
                "timezone VARCHAR(64), " +
                "raw_json TEXT, " +
                "created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, " +
                "INDEX idx_user_id (user_id), " +
                "INDEX idx_fingerprint (system_fingerprint), " +
                "INDEX idx_hardware_hash (hardware_hash), " +
                "INDEX idx_ip (ip)" +
                ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
            logger.info("user_telemetry table verified.");
        } catch (Exception e) {
            logger.warn("Could not check/create user_telemetry table: {}", e.getMessage());
        }
    }
}
