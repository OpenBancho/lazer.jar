package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.plugin.PluginHost;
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
    private final MatchmakingRepository matchmaking;
    private final PluginHost plugins;

    public DatabaseManager(PluginHost plugins) {
        this.plugins = plugins;
        this.users = new UserRepository(this);
        this.beatmaps = new BeatmapRepository(this);
        this.scores = new ScoreRepository(this, this.users, this.beatmaps);
        this.rankings = new RankingRepository(this);
        this.matchmaking = new MatchmakingRepository(this);
    }

    public UserRepository users() { return users; }
    public BeatmapRepository beatmaps() { return beatmaps; }
    public ScoreRepository scores() { return scores; }
    public RankingRepository rankings() { return rankings; }
    public MatchmakingRepository matchmaking() { return matchmaking; }
    public PluginHost plugins() { return plugins; }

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
            ensureLazerModsColumn();
            ensureScorePinsTable();
            ensureNotificationsTable();
            ensureUserAchievementsTimestamp();
            ensureUserColumn("pm_friends_only", "TINYINT(1) NOT NULL DEFAULT 0");
            ensureUserColumn("email_verified", "TINYINT(1) NOT NULL DEFAULT 1");
            matchmaking.ensureTable();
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

    private void ensureLazerModsColumn() {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), null, "scores", "lazer_mods")) {
                if (!rs.next()) {
                    logger.info("Adding 'lazer_mods' column to scores table...");
                    stmt.executeUpdate("ALTER TABLE scores ADD COLUMN lazer_mods TEXT NULL");
                    logger.info("'lazer_mods' column added successfully.");
                }
            }
        } catch (Exception e) {
            logger.warn("Could not check/add lazer_mods column: {}", e.getMessage());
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

    private void ensureNotificationsTable() {
        String sql = "CREATE TABLE IF NOT EXISTS lazer_notifications (" +
                "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                "user_id INT NOT NULL, " +
                "name VARCHAR(64) NOT NULL, " +
                "category VARCHAR(32) NOT NULL DEFAULT 'system', " +
                "details_json TEXT NOT NULL, " +
                "is_read TINYINT(1) NOT NULL DEFAULT 0, " +
                "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, " +
                "INDEX idx_lazer_notif_user (user_id, is_read, id)) DEFAULT CHARSET=utf8mb4";
        try (Connection conn = getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate(sql);
        } catch (SQLException e) {
            logger.warn("Could not check/create lazer_notifications table: {}", e.getMessage());
        }
    }

    /** Every account is read with these columns, so without them the server must not start. */
    private void ensureUserColumn(String column, String definition) throws SQLException {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = conn.getMetaData().getColumns(conn.getCatalog(), null, "users", column)) {
            if (!rs.next()) {
                stmt.executeUpdate("ALTER TABLE users ADD COLUMN " + column + " " + definition);
                logger.info("Added the column '{}' to the users table", column);
            }
        }
    }

    private void ensureUserAchievementsTimestamp() {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement()) {
            DatabaseMetaData meta = conn.getMetaData();
            try (ResultSet rs = meta.getColumns(conn.getCatalog(), null, "user_achievements", "achieved_at")) {
                if (!rs.next()) {
                    logger.info("Adding 'achieved_at' column to user_achievements table...");
                    stmt.executeUpdate("ALTER TABLE user_achievements ADD COLUMN achieved_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP");
                    logger.info("'achieved_at' column added successfully.");
                }
            }
        } catch (Exception e) {
            logger.warn("Could not check/add user_achievements.achieved_at column: {}", e.getMessage());
        }
    }
}
