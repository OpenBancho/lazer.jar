package com.osuserverlist.lazer.database;

import static com.osuserverlist.shared.database.DatabaseChanges.addColumn;

import com.osuserverlist.shared.database.DatabaseChanges;
import com.osuserverlist.shared.database.DatabaseChanges.Change;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.plugin.PluginHost;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.JedisPool;

import java.util.List;
import java.util.Map;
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
    private final ChartRepository charts = new ChartRepository(this);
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
    public ChartRepository charts() { return charts; }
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
            DatabaseChanges.run(dataSource, "lazer", changes());
            // The numbered changes of bancho.jar this server works with.
            DatabaseChanges.await(dataSource, "bancho", BANCHO_CHANGE);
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

    /** Whether the database and Redis answer. */
    public Map<String, Boolean> health() {
        boolean database = false, redis = false;
        try (Connection conn = getConnection()) {
            database = conn.isValid(3);
        } catch (SQLException e) {
            logger.warn("The database does not answer: {}", e.getMessage());
        }
        try (redis.clients.jedis.Jedis jedis = jedisPool.getResource()) {
            redis = "PONG".equals(jedis.ping());
        } catch (RuntimeException e) {
            logger.warn("Redis does not answer: {}", e.getMessage());
        }
        return Map.of("database", database, "redis", redis);
    }

    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }

    private static final int BANCHO_CHANGE = 3;

    /** Add new ones at the end and leave the old ones alone: each runs once. */
    private List<Change> changes() {
        return List.of(new Change(1, "Everything up to the end of 2026", (conn, stmt) -> {
            addColumn(conn, stmt, "scores", "lazer_score", "BIGINT NOT NULL DEFAULT 0");
            addColumn(conn, stmt, "scores", "lazer_mods", "TEXT NULL");
            scoreDetails(conn, stmt);
            stmt.executeUpdate("CREATE TABLE IF NOT EXISTS score_pins (" +
                    "score_id BIGINT NOT NULL PRIMARY KEY, " +
                    "user_id INT NOT NULL, " +
                    "pinned_order INT NOT NULL DEFAULT 0, " +
                    "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, " +
                    "INDEX idx_score_pins_user (user_id)) DEFAULT CHARSET=utf8mb4");
            stmt.executeUpdate("CREATE TABLE IF NOT EXISTS lazer_notifications (" +
                    "id BIGINT AUTO_INCREMENT PRIMARY KEY, " +
                    "user_id INT NOT NULL, " +
                    "name VARCHAR(64) NOT NULL, " +
                    "category VARCHAR(32) NOT NULL DEFAULT 'system', " +
                    "details_json TEXT NOT NULL, " +
                    "is_read TINYINT(1) NOT NULL DEFAULT 0, " +
                    "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, " +
                    "INDEX idx_lazer_notif_user (user_id, is_read, id)) DEFAULT CHARSET=utf8mb4");
            addColumn(conn, stmt, "user_achievements", "achieved_at", "TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP");
            addColumn(conn, stmt, "users", "pm_friends_only", "TINYINT(1) NOT NULL DEFAULT 0");
            addColumn(conn, stmt, "users", "email_verified", "TINYINT(1) NOT NULL DEFAULT 1");
            for (String column : List.of("location", "interests", "occupation", "twitter", "discord", "website")) {
                addColumn(conn, stmt, "users", column, "VARCHAR(100) NOT NULL DEFAULT ''");
            }
            addColumn(conn, stmt, "clans", "flag", "VARCHAR(64) NULL");
            // How often the replays of a player were watched, by month. bancho.jar counts here too.
            stmt.executeUpdate("CREATE TABLE IF NOT EXISTS replay_views (user_id INT NOT NULL, month DATE NOT NULL, count INT NOT NULL DEFAULT 0, "
                    + "PRIMARY KEY (user_id, month)) DEFAULT CHARSET=utf8mb4");
            matchmaking.tables(conn, stmt);
            beatmaps.tables(stmt);
        }), new Change(2, "Beatmap discussions and kudosu", (conn, stmt) -> com.osuserverlist.lazer.handlers.beatmaps.DiscussionHandler.tables(stmt)));
    }

    /** Room for everything the game tells about a play, and for the whole accuracy. bancho.jar does the same, whichever starts first. */
    private static void scoreDetails(Connection conn, Statement stmt) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        try (ResultSet rs = meta.getColumns(conn.getCatalog(), null, "scores", "lazer_data")) {
            if (!rs.next()) stmt.executeUpdate("ALTER TABLE scores ADD COLUMN lazer_data TEXT NULL");
        }
        try (ResultSet rs = meta.getColumns(conn.getCatalog(), null, "scores", "acc")) {
            if (!rs.next() || !"FLOAT".equalsIgnoreCase(rs.getString("TYPE_NAME")) || rs.getInt("DECIMAL_DIGITS") != 3) return;
        }
        stmt.executeUpdate("ALTER TABLE scores MODIFY COLUMN acc DOUBLE NOT NULL");
        stmt.executeUpdate("ALTER TABLE stats MODIFY COLUMN acc DOUBLE NOT NULL DEFAULT 0");
        // It was cut to three digits. For the plays of stable the hits tell the rest.
        stmt.executeUpdate(EXACT_ACCURACY);
        logger.info("The accuracy of scores is now stored in full");
    }

    /** Also in DatabaseManager of bancho.jar. */
    static final String EXACT_ACCURACY = "UPDATE scores SET acc = CASE mode % 4 "
            + "WHEN 1 THEN (n300 + 0.5 * n100) / (n300 + n100 + nmiss) "
            + "WHEN 2 THEN (n300 + n100 + n50) / (n300 + n100 + n50 + nkatu + nmiss) "
            + "WHEN 3 THEN (300 * (n300 + ngeki) + 200 * nkatu + 100 * n100 + 50 * n50) / (300 * (n300 + ngeki + nkatu + n100 + n50 + nmiss)) "
            + "ELSE (300 * n300 + 100 * n100 + 50 * n50) / (300 * (n300 + n100 + n50 + nmiss)) END "
            + "WHERE lazer_score = 0 AND n300 + n100 + nmiss > 0";

}
