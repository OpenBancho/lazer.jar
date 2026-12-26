package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.anticheat.ScoreAntiCheat;
import com.osuserverlist.lazer.calculators.ScoreSimulator;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.handlers.UserResponseBuilder;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.ScoreRecord;
import com.osuserverlist.lazer.models.TelemetryRecord;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public class DatabaseManager {
    private static final Logger logger = LoggerFactory.getLogger(DatabaseManager.class);
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final java.net.http.HttpClient httpClient = java.net.http.HttpClient.newBuilder()
            .connectTimeout(java.time.Duration.ofMillis(1500))
            .build();
    private HikariDataSource dataSource;
    private volatile redis.clients.jedis.JedisPool jedisPool;
    private ServerConfig config;

    // Fast in-memory caches
    private final java.util.Map<Integer, BeatmapRecord> beatmapIdCache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<String, BeatmapRecord> beatmapMd5Cache = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Map<Integer, List<BeatmapRecord>> beatmapSetCache = new java.util.concurrent.ConcurrentHashMap<>();

    public void setJedisPool(redis.clients.jedis.JedisPool jedisPool) {
        this.jedisPool = jedisPool;
    }

    private void syncLeaderboardRedis(int userId, int mode, int pp) {
        if (jedisPool == null) return;
        User u = findUserById(userId);
        if (u == null || (u.privileges & 1) == 0) return;
        try (redis.clients.jedis.Jedis jedis = jedisPool.getResource()) {
            jedis.zadd("bjar:leaderboard:" + mode, pp, String.valueOf(userId));
        } catch (Exception e) {
            logger.warn("Failed to sync Redis leaderboard for user {} mode {}: {}", userId, mode, e.getMessage());
        }
    }

    private static String sanitizeUtf8mb3(String s, int maxLen) {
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

    public Connection getConnection() throws SQLException {
        if (dataSource == null) {
            throw new SQLException("DatabaseManager is not initialized or datasource is null");
        }
        return dataSource.getConnection();
    }

    public User findUserByName(String name) {
        if (name == null || name.isBlank()) return null;
        String safeName = name.toLowerCase().replaceAll(" ", "_");

        String sql = "SELECT * FROM users WHERE name = ? OR safe_name = ? LIMIT 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, name);
            stmt.setString(2, safeName);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return mapUser(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding user by name '{}': {}", name, e.getMessage());
        }
        return null;
    }

    public User findUserById(int id) {
        if (id <= 0) return null;

        String sql = "SELECT * FROM users WHERE id = ? LIMIT 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return mapUser(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding user by id {}: {}", id, e.getMessage());
        }
        return null;
    }

    public void updateUserLatestActivity(int userId) {
        if (userId <= 0) return;
        long now = System.currentTimeMillis() / 1000;
        String sql = "UPDATE users SET latest_activity = ? WHERE id = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, now);
            stmt.setInt(2, userId);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.debug("Error updating latest_activity for user {}: {}", userId, e.getMessage());
        }
    }

    /**
     * Sets privilege bits on an account, leaving the others as they are. Returns true when the account did not
     * have all of them yet, so a caller can tell the first time from every later one.
     */
    public boolean grantPrivileges(int userId, int bits) {
        if (userId <= 0 || bits == 0) return false;
        String sql = "UPDATE users SET priv = priv | ? WHERE id = ? AND (priv & ?) <> ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, bits);
            stmt.setInt(2, userId);
            stmt.setInt(3, bits);
            stmt.setInt(4, bits);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.warn("Error granting privileges {} to user {}: {}", bits, userId, e.getMessage());
            return false;
        }
    }

    public UserStatistics findUserStats(int userId, int mode) {
        String sql = """
                SELECT s.*,
                    (SELECT COUNT(*) + 1 FROM stats s2 JOIN users u ON u.id = s2.id WHERE s2.mode = s.mode AND s2.pp > s.pp AND (u.priv & 1) > 0) AS global_rank,
                    (SELECT COUNT(*) + 1 FROM stats s3 JOIN users u2 ON u2.id = s3.id WHERE s3.mode = s.mode AND s3.pp > s.pp AND (u2.priv & 1) > 0 AND LOWER(u2.country) = (SELECT LOWER(country) FROM users WHERE id = s.id)) AS country_rank
                FROM stats s WHERE s.id = ? AND s.mode = ? LIMIT 1
                """;
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            stmt.setInt(2, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    UserStatistics stats = new UserStatistics();
                    stats.id = rs.getInt("id");
                    stats.mode = rs.getInt("mode");
                    stats.totalScore = rs.getLong("tscore");
                    stats.rankedScore = rs.getLong("rscore");
                    stats.pp = rs.getInt("pp");
                    stats.plays = rs.getInt("plays");
                    stats.playTime = rs.getInt("playtime");
                    stats.accuracy = rs.getFloat("acc");
                    stats.maxCombo = rs.getInt("max_combo");
                    stats.totalHits = rs.getInt("total_hits");
                    stats.replayViews = rs.getInt("replay_views");
                    stats.xhCount = rs.getInt("xh_count");
                    stats.xCount = rs.getInt("x_count");
                    stats.shCount = rs.getInt("sh_count");
                    stats.sCount = rs.getInt("s_count");
                    stats.aCount = rs.getInt("a_count");

                    if (stats.pp > 0) {
                        stats.globalRank = rs.getInt("global_rank");
                        stats.countryRank = rs.getInt("country_rank");
                    } else {
                        stats.globalRank = null;
                        stats.countryRank = null;
                    }

                    stats.level = calculateLevel(stats.totalScore);
                    stats.levelProgress = calculateLevelProgress(stats.totalScore);
                    return stats;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding user stats for user {}: {}", userId, e.getMessage());
        }
        return null;
    }

    public static int calculateLevel(long totalScore) {
        int level = 1;
        while (level < 200 && totalScore >= requiredScore(level + 1)) {
            level++;
        }
        return level;
    }

    public static double calculateLevelProgress(long totalScore) {
        int level = calculateLevel(totalScore);
        if (level >= 200) return 100.0;
        double reached = requiredScore(level);
        double next = requiredScore(level + 1);
        double span = next - reached;
        if (span <= 0) return 0.0;
        double progress = (totalScore - reached) / span * 100.0;
        return Math.max(0.0, Math.min(100.0, progress));
    }

    private static double requiredScore(int level) {
        if (level <= 1) return 0.0;
        if (level <= 100) {
            return 5000.0 / 3.0 * (4.0 * Math.pow(level, 3) - 3.0 * Math.pow(level, 2) - level)
                    + 1.25 * Math.pow(1.8, level - 60);
        }
        return 26931190829.0 + 100000000000.0 * (level - 100);
    }

    public static class ScoreCounts {
        public int best = 0;
        public int recent = 0;
        public int firsts = 0;
        public int pinned = 0;
    }

    public ScoreCounts findScoreCounts(int userId, int mode) {
        ScoreCounts counts = new ScoreCounts();
        String sqlBest = "SELECT COUNT(*) FROM scores WHERE userid = ? AND mode = ? AND status = 2 AND grade != 'F'";
        String sqlRecent = "SELECT COUNT(*) FROM scores WHERE userid = ? AND mode = ? AND grade != 'F' AND play_time >= DATE_SUB(NOW(), INTERVAL 24 HOUR)";

        try (Connection conn = getConnection()) {
            try (PreparedStatement stmt = conn.prepareStatement(sqlBest)) {
                stmt.setInt(1, userId);
                stmt.setInt(2, mode);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) counts.best = rs.getInt(1);
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement(sqlRecent)) {
                stmt.setInt(1, userId);
                stmt.setInt(2, mode);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) counts.recent = rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            logger.debug("Error finding score counts: {}", e.getMessage());
        }
        return counts;
    }

    public int findScoreRank(String mapMd5, int mode, float pp, long classicScore) {
        if (mapMd5 == null || mapMd5.isBlank()) return 1;
        String sql = "SELECT COUNT(*) + 1 FROM scores WHERE map_md5 = ? AND mode = ? AND status = 2 "
                + "AND grade != 'F' AND (pp > ? OR (pp = ? AND score > ?))";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, mapMd5);
            stmt.setInt(2, mode);
            stmt.setFloat(3, pp);
            stmt.setFloat(4, pp);
            stmt.setLong(5, classicScore);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException e) {
            logger.debug("Error computing score rank: {}", e.getMessage());
        }
        return 1;
    }

    public int findFollowerCount(int userId) {
        String sql = "SELECT COUNT(*) AS total FROM relationships WHERE user2 = ? AND type = 'friend'";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt("total");
                }
            }
        } catch (SQLException e) {
            logger.debug("Error finding followers for user {}: {}", userId, e.getMessage());
        }
        return 0;
    }

    public List<ScoreRecord> findUserScores(int userId, int mode, String type, boolean includeFails, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT s.*,
                       COALESCE(u.name, '') AS user_name, COALESCE(u.country, 'XX') AS user_country,
                       COALESCE(m.id, 0) AS map_id, COALESCE(m.set_id, 0) AS set_id,
                       COALESCE(m.status, 0) AS map_status,
                       COALESCE(m.artist, '') AS artist, COALESCE(m.title, '') AS title,
                       COALESCE(m.version, '') AS version, COALESCE(m.creator, '') AS creator,
                       COALESCE(m.diff, 0.0) AS diff, COALESCE(m.bpm, 0.0) AS bpm,
                       COALESCE(m.cs, 0.0) AS cs, COALESCE(m.ar, 0.0) AS ar,
                       COALESCE(m.od, 0.0) AS od, COALESCE(m.hp, 0.0) AS hp,
                       COALESCE(m.total_length, 0) AS total_length, COALESCE(m.max_combo, 0) AS map_max_combo
                FROM scores s
                LEFT JOIN users u ON u.id = s.userid
                LEFT JOIN maps m ON m.md5 = s.map_md5
                WHERE s.userid = ? AND s.mode = ?
                """);

        if ("firsts".equalsIgnoreCase(type)) {
            sql.append(" AND s.status = 2 AND s.grade != 'F' "
                    + "AND NOT EXISTS ("
                    + "SELECT 1 FROM scores s2 JOIN users u2 ON u2.id = s2.userid "
                    + "WHERE s2.map_md5 = s.map_md5 AND s2.mode = s.mode AND s2.status = 2 AND s2.grade != 'F' "
                    + "AND (u2.priv & 1) > 0 "
                    + "AND (s2.pp > s.pp OR (s2.pp = s.pp AND s2.score > s.score))"
                    + ") ORDER BY s.pp DESC, s.score DESC ");
        } else if ("pinned".equalsIgnoreCase(type)) {
            sql.append(" AND s.id IN (SELECT score_id FROM score_pins WHERE user_id = s.userid) AND s.status != -1"
                    + " ORDER BY (SELECT pinned_order FROM score_pins p WHERE p.score_id = s.id) DESC ");
        } else if ("best".equalsIgnoreCase(type)) {
            sql.append(" AND s.status = 2 AND s.grade != 'F' ORDER BY s.pp DESC, s.score DESC ");
        } else if ("recent".equalsIgnoreCase(type)) {
            sql.append(" AND s.play_time >= DATE_SUB(NOW(), INTERVAL 24 HOUR) ");
            if (!includeFails) {
                sql.append(" AND s.grade != 'F' ");
            }
            sql.append(" ORDER BY s.play_time DESC ");
        } else {
            if (!includeFails) {
                sql.append(" AND s.grade != 'F' ");
            }
            sql.append(" ORDER BY s.play_time DESC ");
        }
        sql.append(" LIMIT ? OFFSET ?");

        List<ScoreRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            stmt.setInt(1, userId);
            stmt.setInt(2, mode);
            stmt.setInt(3, Math.min(Math.max(limit, 1), 100));
            stmt.setInt(4, Math.max(offset, 0));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(mapScoreRecord(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding scores for user {}: {}", userId, e.getMessage());
        }
        return list;
    }

    public ScoreRecord mapScoreRecord(ResultSet rs) throws SQLException {
        ScoreRecord sc = new ScoreRecord();
        sc.id = rs.getLong("id");
        sc.mapMd5 = rs.getString("map_md5");
        sc.score = rs.getLong("score");
        try {
            sc.lazerScore = rs.getLong("lazer_score");
        } catch (SQLException e) {
            sc.lazerScore = 0;
        }
        sc.pp = rs.getFloat("pp");
        sc.acc = rs.getFloat("acc");
        sc.maxCombo = rs.getInt("max_combo");
        sc.mods = rs.getInt("mods");
        sc.n300 = rs.getInt("n300");
        sc.n100 = rs.getInt("n100");
        sc.n50 = rs.getInt("n50");
        sc.nmiss = rs.getInt("nmiss");
        sc.ngeki = rs.getInt("ngeki");
        sc.nkatu = rs.getInt("nkatu");
        sc.grade = rs.getString("grade");
        sc.status = rs.getInt("status");
        sc.mode = rs.getInt("mode");

        Timestamp ts = rs.getTimestamp("play_time");
        sc.playTimeEpochSec = ts != null ? ts.getTime() / 1000 : System.currentTimeMillis() / 1000;
        sc.timeElapsed = rs.getInt("time_elapsed");
        sc.perfect = rs.getInt("perfect") == 1;
        sc.userId = rs.getInt("userid");

        try {
            sc.username = rs.getString("user_name");
            sc.country = rs.getString("user_country");
        } catch (SQLException ignored) {}

        try {
            sc.mapId = rs.getInt("map_id");
            sc.setId = rs.getInt("set_id");
            sc.mapStatus = rs.getInt("map_status");
            sc.artist = rs.getString("artist");
            sc.title = rs.getString("title");
            sc.version = rs.getString("version");
            sc.creator = rs.getString("creator");
            sc.diff = rs.getFloat("diff");
            sc.bpm = rs.getFloat("bpm");
            sc.cs = rs.getFloat("cs");
            sc.ar = rs.getFloat("ar");
            sc.od = rs.getFloat("od");
            sc.hp = rs.getFloat("hp");
            sc.totalLength = rs.getInt("total_length");
            sc.mapMaxCombo = rs.getInt("map_max_combo");
        } catch (SQLException ignored) {}

        return sc;
    }

    private User mapUser(ResultSet rs) throws SQLException {
        User user = new User();
        user.id = rs.getInt("id");
        user.name = rs.getString("name");
        user.safeName = rs.getString("safe_name");
        user.email = rs.getString("email");
        user.privileges = rs.getInt("priv");
        user.passwordHash = rs.getString("pw_bcrypt");
        user.country = rs.getString("country");
        user.silenceEnd = rs.getInt("silence_end");
        user.donorEnd = rs.getInt("donor_end");
        user.creationTime = rs.getInt("creation_time");
        user.latestActivity = rs.getInt("latest_activity");
        user.preferredMode = rs.getInt("preferred_mode");
        try {
            user.customBadgeName = rs.getString("custom_badge_name");
            user.customBadgeIcon = rs.getString("custom_badge_icon");
        } catch (SQLException ignored) {}
        try {
            user.customBanner = rs.getString("custom_banner");
        } catch (SQLException ignored) {}
        // Newer columns: an older database simply does not have them yet.
        try {
            user.customBackground = rs.getString("custom_background");
        } catch (SQLException ignored) {}
        try {
            user.profileColor = rs.getString("profile_color");
            user.profileColorSecondary = rs.getString("profile_color_secondary");
        } catch (SQLException ignored) {}
        return user;
    }

    public java.util.List<Integer> findFriendUserIds(int userId) {
        String sql = "SELECT user2 FROM relationships WHERE user1 = ? AND type = 'friend'";
        java.util.List<Integer> list = new java.util.ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(rs.getInt("user2"));
                }
            }
        } catch (SQLException e) {
            logger.debug("Error finding friends for user {}: {}", userId, e.getMessage());
        }
        return list;
    }

    public java.util.List<Integer> findBlockedUserIds(int userId) {
        String sql = "SELECT user2 FROM relationships WHERE user1 = ? AND type = 'block'";
        java.util.List<Integer> list = new java.util.ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(rs.getInt("user2"));
                }
            }
        } catch (SQLException e) {
            logger.debug("Error finding blocks for user {}: {}", userId, e.getMessage());
        }
        return list;
    }

    public BeatmapRecord findBeatmapById(int id) {
        if (id <= 0) return null;
        BeatmapRecord cached = beatmapIdCache.get(id);
        if (cached != null) return cached;

        String sql = "SELECT * FROM maps WHERE id = ? LIMIT 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    if (bm != null) {
                        beatmapIdCache.put(bm.id, bm);
                        if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
                    }
                    return bm;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmap by id {}: {}", id, e.getMessage());
        }
        return fetchAndSaveBeatmap(id, null);
    }

    public BeatmapRecord findBeatmapByMd5(String md5) {
        if (md5 == null || md5.isBlank()) return null;
        BeatmapRecord cached = beatmapMd5Cache.get(md5);
        if (cached != null) return cached;

        String sql = "SELECT * FROM maps WHERE md5 = ? LIMIT 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, md5);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    if (bm != null) {
                        beatmapMd5Cache.put(bm.md5, bm);
                        if (bm.id > 0) beatmapIdCache.put(bm.id, bm);
                    }
                    return bm;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmap by md5 {}: {}", md5, e.getMessage());
        }
        return fetchAndSaveBeatmap(0, md5);
    }

    public List<BeatmapRecord> findBeatmapsBySetId(int setId) {
        if (setId <= 0) return Collections.emptyList();
        List<BeatmapRecord> cached = beatmapSetCache.get(setId);
        if (cached != null && !cached.isEmpty()) return cached;

        String sql = "SELECT * FROM maps WHERE set_id = ? ORDER BY diff ASC";
        List<BeatmapRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, setId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    list.add(bm);
                    beatmapIdCache.put(bm.id, bm);
                    if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmaps for set id {}: {}", setId, e.getMessage());
        }
        if (list.isEmpty()) {
            fetchAndSaveBeatmapSet(setId);
            try (Connection conn = getConnection();
                 PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setInt(1, setId);
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        BeatmapRecord bm = mapBeatmapRecord(rs);
                        list.add(bm);
                        beatmapIdCache.put(bm.id, bm);
                        if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
                    }
                }
            } catch (SQLException ignored) {}
        }
        if (!list.isEmpty()) {
            beatmapSetCache.put(setId, list);
        }
        return list;
    }

    public BeatmapRecord fetchAndSaveBeatmap(int id, String md5) {
        String apiKey = (config != null && config.osuApiKey != null && !config.osuApiKey.isBlank())
                ? config.osuApiKey : "";
        if (apiKey.isEmpty()) {
            return null;
        }

        // Try fast mirror direct search / lookup first or official osu! API with 1.5s timeout
        String url = (id > 0)
                ? "https://osu.ppy.sh/api/get_beatmaps?k=" + apiKey + "&b=" + id
                : "https://osu.ppy.sh/api/get_beatmaps?k=" + apiKey + "&h=" + md5;

        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofMillis(1500))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> resp = httpClient.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                com.fasterxml.jackson.databind.JsonNode arr = JSON.readTree(resp.body());
                if (arr.isArray() && arr.size() > 0) {
                    com.fasterxml.jackson.databind.JsonNode m = arr.get(0);
                    return saveBeatmapJsonNode(m);
                }
            }
        } catch (Exception e) {
            logger.debug("Beatmap fetch timeout or unavailable (id={}, md5={}): {}", id, md5, e.getMessage());
        }
        return null;
    }

    public void fetchAndSaveBeatmapSet(int setId) {
        String apiKey = (config != null && config.osuApiKey != null && !config.osuApiKey.isBlank())
                ? config.osuApiKey : "";
        if (apiKey.isEmpty()) {
            return;
        }

        String url = "https://osu.ppy.sh/api/get_beatmaps?k=" + apiKey + "&s=" + setId;
        try {
            java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                    .uri(java.net.URI.create(url))
                    .timeout(java.time.Duration.ofMillis(2000))
                    .GET()
                    .build();
            java.net.http.HttpResponse<String> resp = httpClient.send(req, java.net.http.HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                com.fasterxml.jackson.databind.JsonNode arr = JSON.readTree(resp.body());
                if (arr.isArray()) {
                    for (com.fasterxml.jackson.databind.JsonNode m : arr) {
                        saveBeatmapJsonNode(m);
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("Beatmapset fetch timeout or unavailable (setId={}): {}", setId, e.getMessage());
        }
    }

    private BeatmapRecord saveBeatmapJsonNode(com.fasterxml.jackson.databind.JsonNode m) {
        try {
            int bId = m.path("beatmap_id").asInt();
            long setId = m.path("beatmapset_id").asLong();
            int status = m.path("approved").asInt();
            String fileMd5 = m.path("file_md5").asText("");
            String artist = sanitizeUtf8mb3(m.path("artist").asText(""), 128);
            String title = sanitizeUtf8mb3(m.path("title").asText(""), 128);
            String version = sanitizeUtf8mb3(m.path("version").asText(""), 128);
            String creator = sanitizeUtf8mb3(m.path("creator").asText(""), 19);
            String filename = sanitizeUtf8mb3(artist + " - " + title + " [" + version + "].osu", 256);
            int totalLength = m.path("total_length").asInt();
            int maxCombo = m.path("max_combo").asInt(0);
            int mode = m.path("mode").asInt(0);
            float bpm = (float) m.path("bpm").asDouble(0.0);
            float cs = (float) m.path("diff_size").asDouble(0.0);
            float od = (float) m.path("diff_overall").asDouble(0.0);
            float ar = (float) m.path("diff_approach").asDouble(0.0);
            float hp = (float) m.path("diff_drain").asDouble(0.0);
            float diff = (float) m.path("difficultyrating").asDouble(0.0);

            String insertMap = """
                    INSERT INTO maps (
                        id, server, set_id, status, md5, artist, title, version, creator,
                        filename, last_update, total_length, max_combo, frozen, plays, passes,
                        mode, bpm, cs, ar, od, hp, diff
                    ) VALUES (
                        ?, 'osu!', ?, ?, ?, ?, ?, ?, ?,
                        ?, NOW(), ?, ?, 0, 0, 0,
                        ?, ?, ?, ?, ?, ?, ?
                    ) ON DUPLICATE KEY UPDATE md5 = VALUES(md5), set_id = VALUES(set_id), status = VALUES(status)
                    """;
            try (Connection conn = getConnection();
                 PreparedStatement stmt = conn.prepareStatement(insertMap)) {
                stmt.setInt(1, bId);
                stmt.setLong(2, setId);
                stmt.setInt(3, status);
                stmt.setString(4, fileMd5);
                stmt.setString(5, artist);
                stmt.setString(6, title);
                stmt.setString(7, version);
                stmt.setString(8, creator);
                stmt.setString(9, filename);
                stmt.setInt(10, totalLength);
                stmt.setInt(11, maxCombo);
                stmt.setInt(12, mode);
                stmt.setFloat(13, bpm);
                stmt.setFloat(14, cs);
                stmt.setFloat(15, ar);
                stmt.setFloat(16, od);
                stmt.setFloat(17, hp);
                stmt.setFloat(18, diff);
                stmt.executeUpdate();
            }

            BeatmapRecord bm = new BeatmapRecord();
            bm.id = bId;
            bm.setId = (int) setId;
            bm.status = status;
            bm.md5 = fileMd5;
            bm.artist = artist;
            bm.title = title;
            bm.version = version;
            bm.creator = creator;
            bm.totalLength = totalLength;
            bm.maxCombo = maxCombo;
            bm.mode = mode;
            bm.bpm = bpm;
            bm.cs = cs;
            bm.od = od;
            bm.ar = ar;
            bm.hp = hp;
            bm.diff = diff;

            beatmapIdCache.put(bm.id, bm);
            if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
            return bm;
        } catch (Exception e) {
            logger.warn("Failed to parse and save beatmap JSON: {}", e.getMessage());
            return null;
        }
    }

    private BeatmapRecord mapBeatmapRecord(ResultSet rs) throws SQLException {
        BeatmapRecord bm = new BeatmapRecord();
        bm.id = rs.getInt("id");
        bm.setId = rs.getInt("set_id");
        bm.status = rs.getInt("status");
        bm.md5 = rs.getString("md5");
        bm.artist = rs.getString("artist");
        bm.title = rs.getString("title");
        bm.version = rs.getString("version");
        bm.creator = rs.getString("creator");
        bm.totalLength = rs.getInt("total_length");
        bm.maxCombo = rs.getInt("max_combo");
        bm.mode = rs.getInt("mode");
        bm.bpm = rs.getFloat("bpm");
        bm.cs = rs.getFloat("cs");
        bm.ar = rs.getFloat("ar");
        bm.od = rs.getFloat("od");
        bm.hp = rs.getFloat("hp");
        bm.diff = rs.getFloat("diff");
        return bm;
    }

    public List<ScoreRecord> findBeatmapLeaderboard(int beatmapId, int mode, int limit) {
        BeatmapRecord beatmap = findBeatmapById(beatmapId);
        if (beatmap == null || beatmap.md5 == null || beatmap.md5.isBlank()) {
            return Collections.emptyList();
        }
        String sql = """
                SELECT s.*,
                       COALESCE(u.name, '') AS user_name, COALESCE(u.country, 'XX') AS user_country,
                       COALESCE(m.id, 0) AS map_id, COALESCE(m.set_id, 0) AS set_id,
                       COALESCE(m.status, 0) AS map_status,
                       COALESCE(m.artist, '') AS artist, COALESCE(m.title, '') AS title,
                       COALESCE(m.version, '') AS version, COALESCE(m.creator, '') AS creator,
                       COALESCE(m.diff, 0.0) AS diff, COALESCE(m.bpm, 0.0) AS bpm,
                       COALESCE(m.cs, 0.0) AS cs, COALESCE(m.ar, 0.0) AS ar,
                       COALESCE(m.od, 0.0) AS od, COALESCE(m.hp, 0.0) AS hp,
                       COALESCE(m.total_length, 0) AS total_length, COALESCE(m.max_combo, 0) AS map_max_combo
                FROM scores s
                JOIN users u ON u.id = s.userid
                LEFT JOIN maps m ON m.md5 = s.map_md5
                WHERE s.map_md5 = ? AND s.mode = ? AND s.status = 2 AND s.grade != 'F'
                ORDER BY s.pp DESC, s.score DESC
                LIMIT ?
                """;
        List<ScoreRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, beatmap.md5);
            stmt.setInt(2, mode);
            stmt.setInt(3, Math.min(Math.max(limit, 1), 50));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(mapScoreRecord(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmap leaderboard for {}: {}", beatmapId, e.getMessage());
        }
        return list;
    }

    public ScoreRecord findUserBeatmapScore(int beatmapId, int userId, int mode) {
        BeatmapRecord beatmap = findBeatmapById(beatmapId);
        if (beatmap == null || beatmap.md5 == null || beatmap.md5.isBlank()) {
            return null;
        }
        String sql = """
                SELECT s.*,
                       COALESCE(u.name, '') AS user_name, COALESCE(u.country, 'XX') AS user_country,
                       COALESCE(m.id, 0) AS map_id, COALESCE(m.set_id, 0) AS set_id,
                       COALESCE(m.status, 0) AS map_status,
                       COALESCE(m.artist, '') AS artist, COALESCE(m.title, '') AS title,
                       COALESCE(m.version, '') AS version, COALESCE(m.creator, '') AS creator,
                       COALESCE(m.diff, 0.0) AS diff, COALESCE(m.bpm, 0.0) AS bpm,
                       COALESCE(m.cs, 0.0) AS cs, COALESCE(m.ar, 0.0) AS ar,
                       COALESCE(m.od, 0.0) AS od, COALESCE(m.hp, 0.0) AS hp,
                       COALESCE(m.total_length, 0) AS total_length, COALESCE(m.max_combo, 0) AS map_max_combo
                FROM scores s
                JOIN users u ON u.id = s.userid
                LEFT JOIN maps m ON m.md5 = s.map_md5
                WHERE s.userid = ? AND s.map_md5 = ? AND s.mode = ? AND s.status = 2 AND s.grade != 'F'
                ORDER BY s.pp DESC, s.score DESC
                LIMIT 1
                """;
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            stmt.setString(2, beatmap.md5);
            stmt.setInt(3, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return mapScoreRecord(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding user beatmap score for user {} map {}: {}", userId, beatmapId, e.getMessage());
        }
        return null;
    }

    public static class ScoreSubmitResult {
        public ScoreRecord score;
        public int position;
        public boolean isPersonalBest;
    }

    public ScoreSubmitResult submitScore(
            int userId,
            int beatmapId,
            int rulesetId,
            long totalScore,
            long totalScoreWithoutMods,
            float accuracy,
            int maxCombo,
            float pp,
            String rank,
            boolean passed,
            int modsBitmask,
            int n300, int n100, int n50, int nmiss, int ngeki, int nkatu,
            int objectCount,
            int timeElapsed,
            String beatmapHash
    ) {
        return submitScore(userId, beatmapId, rulesetId, totalScore, totalScoreWithoutMods, accuracy, maxCombo, pp, rank,
                passed, modsBitmask, n300, n100, n50, nmiss, ngeki, nkatu, objectCount, timeElapsed, beatmapHash, null);
    }

    /** @param apiMods the client's mods with their settings, used for the server-side PP calculation */
    public ScoreSubmitResult submitScore(
            int userId,
            int beatmapId,
            int rulesetId,
            long totalScore,
            long totalScoreWithoutMods,
            float accuracy,
            int maxCombo,
            float pp,
            String rank,
            boolean passed,
            int modsBitmask,
            int n300, int n100, int n50, int nmiss, int ngeki, int nkatu,
            int objectCount,
            int timeElapsed,
            String beatmapHash,
            List<?> apiMods
    ) {
        int effectiveMode = UserResponseBuilder.getEffectiveMode(rulesetId, modsBitmask);
        int baseRuleset = effectiveMode % 4;

        BeatmapRecord beatmap = findBeatmapById(beatmapId);
        if (beatmap == null && beatmapHash != null && !beatmapHash.isBlank()) {
            beatmap = findBeatmapByMd5(beatmapHash);
        }

        ScoreAntiCheat.ValidationResult validation = ScoreAntiCheat.validateScore(
                userId,
                beatmap,
                effectiveMode,
                totalScore,
                totalScoreWithoutMods,
                accuracy,
                maxCombo,
                pp,
                passed,
                modsBitmask,
                n300, n100, n50, nmiss, ngeki, nkatu,
                timeElapsed
        );

        if (!validation.isValid()) {
            logger.warn("Rejecting impossible score in DatabaseManager for user {} on beatmap {}: {}",
                    userId, beatmapId, validation.getReason());
            return null;
        }

        String mapMd5 = (beatmap != null && beatmap.md5 != null && !beatmap.md5.isBlank())
                ? beatmap.md5
                : (beatmapHash != null ? beatmapHash : "");
        int mapStatus = (beatmap != null) ? beatmap.status : 0;
        int mapMaxCombo = (beatmap != null) ? beatmap.maxCombo : 0;

        // Server-side simulation: never trust client accuracy, grade or PP
        ScoreSimulator.SimulationResult sim = ScoreSimulator.simulateAndValidate(
                userId,
                beatmap,
                effectiveMode,
                totalScore,
                accuracy,
                maxCombo,
                passed,
                modsBitmask,
                n300, n100, n50, nmiss, ngeki, nkatu,
                timeElapsed,
                apiMods
        );

        if (!sim.valid) {
            logger.warn("Rejecting score in DatabaseManager after simulation for user {} on beatmap {}: {}",
                    userId, beatmapId, sim.rejectionReason);
            return null;
        }

        accuracy = sim.accuracy;
        rank = sim.grade;
        pp = sim.pp;

        long classicScore = UserResponseBuilder.convertStandardisedToClassic(baseRuleset, totalScore, objectCount);

        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                // 1. Check existing best score
                long prevBestScore = 0;
                float prevBestPp = 0f;
                long prevBestId = -1;
                boolean hasPreviousBest = false;

                if (!mapMd5.isBlank()) {
                    String checkPbSql = "SELECT id, score, pp FROM scores WHERE userid = ? AND map_md5 = ? AND mode = ? AND status = 2 ORDER BY pp DESC, score DESC LIMIT 1";
                    try (PreparedStatement stmt = conn.prepareStatement(checkPbSql)) {
                        stmt.setInt(1, userId);
                        stmt.setString(2, mapMd5);
                        stmt.setInt(3, effectiveMode);
                        try (ResultSet rs = stmt.executeQuery()) {
                            if (rs.next()) {
                                hasPreviousBest = true;
                                prevBestId = rs.getLong("id");
                                prevBestScore = rs.getLong("score");
                                prevBestPp = rs.getFloat("pp");
                            }
                        }
                    }
                }

                boolean isPersonalBest = passed && (!hasPreviousBest || (mapStatus > 0 && pp > 0 ? pp > prevBestPp : classicScore > prevBestScore));
                int newStatus = (isPersonalBest && passed) ? 2 : 0;

                // 2. Demote previous personal best if new PB
                if (isPersonalBest && prevBestId != -1) {
                    try (PreparedStatement stmt = conn.prepareStatement("UPDATE scores SET status = 0 WHERE id = ?")) {
                        stmt.setLong(1, prevBestId);
                        stmt.executeUpdate();
                    }
                }

                // 3. Insert new score record
                long newScoreId = -1;
                String insertSql = """
                        INSERT INTO scores (
                            userid, map_md5, score, lazer_score, pp, acc, max_combo, mods,
                            n300, n100, n50, nmiss, ngeki, nkatu, grade, status, mode,
                            play_time, time_elapsed, client_flags, perfect, online_checksum
                        ) VALUES (
                            ?, ?, ?, ?, ?, ?, ?, ?,
                            ?, ?, ?, ?, ?, ?, ?, ?, ?,
                            NOW(), ?, 0, ?, ?
                        )
                        """;
                String checksum = java.util.UUID.randomUUID().toString().replace("-", "");
                boolean isPerfect = passed && mapMaxCombo > 0 && maxCombo >= mapMaxCombo;

                try (PreparedStatement stmt = conn.prepareStatement(insertSql, Statement.RETURN_GENERATED_KEYS)) {
                    stmt.setInt(1, userId);
                    stmt.setString(2, mapMd5);
                    stmt.setLong(3, Math.min(classicScore, Integer.MAX_VALUE));
                    stmt.setLong(4, totalScore);
                    stmt.setFloat(5, pp);
                    stmt.setFloat(6, accuracy);
                    stmt.setInt(7, maxCombo);
                    stmt.setInt(8, modsBitmask);
                    stmt.setInt(9, n300);
                    stmt.setInt(10, n100);
                    stmt.setInt(11, n50);
                    stmt.setInt(12, nmiss);
                    stmt.setInt(13, ngeki);
                    stmt.setInt(14, nkatu);
                    stmt.setString(15, rank != null && !rank.isBlank() ? rank.toUpperCase() : "D");
                    stmt.setInt(16, newStatus);
                    stmt.setInt(17, effectiveMode);
                    stmt.setInt(18, timeElapsed);
                    stmt.setBoolean(19, isPerfect);
                    stmt.setString(20, checksum);
                    stmt.executeUpdate();

                    try (ResultSet rs = stmt.getGeneratedKeys()) {
                        if (rs.next()) {
                            newScoreId = rs.getLong(1);
                        }
                    }
                }

                // 4. Update stats for user
                int plays = 0, playtime = 0, totalHits = 0, userMaxCombo = 0, currentPp = 0;
                long tscore = 0, rscore = 0;
                float currentAcc = 0f;
                int xh = 0, x = 0, sh = 0, s = 0, a = 0;
                boolean statsExists = false;

                String selectStatsSql = "SELECT * FROM stats WHERE id = ? AND mode = ? LIMIT 1 FOR UPDATE";
                try (PreparedStatement stmt = conn.prepareStatement(selectStatsSql)) {
                    stmt.setInt(1, userId);
                    stmt.setInt(2, effectiveMode);
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            statsExists = true;
                            tscore = rs.getLong("tscore");
                            rscore = rs.getLong("rscore");
                            currentPp = rs.getInt("pp");
                            plays = rs.getInt("plays");
                            playtime = rs.getInt("playtime");
                            currentAcc = rs.getFloat("acc");
                            userMaxCombo = rs.getInt("max_combo");
                            totalHits = rs.getInt("total_hits");
                            xh = rs.getInt("xh_count");
                            x = rs.getInt("x_count");
                            sh = rs.getInt("sh_count");
                            s = rs.getInt("s_count");
                            a = rs.getInt("a_count");
                        }
                    }
                }

                plays++;
                playtime += Math.max(timeElapsed / 1000, 1);
                totalHits += (n300 + n100 + n50);
                tscore += classicScore;

                if (passed) {
                    userMaxCombo = Math.max(userMaxCombo, maxCombo);
                    float accFraction = accuracy > 1.0f ? accuracy / 100.0f : accuracy;
                    currentAcc = currentAcc == 0 ? accFraction : (currentAcc + accFraction) / 2.0f;

                    if (isPersonalBest && rank != null) {
                        switch (rank.toUpperCase()) {
                            case "XH" -> xh++;
                            case "X" -> x++;
                            case "SH" -> sh++;
                            case "S" -> s++;
                            case "A" -> a++;
                        }
                    }

                    if (mapStatus > 0 && isPersonalBest) {
                        rscore += Math.max(0, classicScore - prevBestScore);
                    }
                }

                // Weighted PP calculation if ranked or approved map
                int calculatedUserPp = currentPp;
                if (passed && (mapStatus == 1 || mapStatus == 2) && isPersonalBest) {
                    String ppSql = """
                            SELECT SUM(pp * POW(0.95, rn - 1)) AS weighted_pp
                            FROM (
                                SELECT pp, ROW_NUMBER() OVER (ORDER BY pp DESC) AS rn
                                FROM (
                                    SELECT MAX(s.pp) AS pp
                                    FROM scores s
                                    JOIN maps m ON s.map_md5 = m.md5
                                    WHERE s.userid = ? AND s.mode = ? AND m.status IN (1, 2) AND s.status = 2
                                    GROUP BY s.map_md5
                                ) best_scores
                            ) ranked
                            """;
                    try (PreparedStatement stmt = conn.prepareStatement(ppSql)) {
                        stmt.setInt(1, userId);
                        stmt.setInt(2, effectiveMode);
                        try (ResultSet rs = stmt.executeQuery()) {
                            if (rs.next()) {
                                double wpp = rs.getDouble("weighted_pp");
                                if (!rs.wasNull()) {
                                    calculatedUserPp = (int) Math.round(wpp);
                                }
                            }
                        }
                    }
                }

                if (statsExists) {
                    String updateStatsSql = """
                            UPDATE stats SET
                                tscore = ?, rscore = ?, pp = ?, plays = ?, playtime = ?,
                                acc = ?, max_combo = ?, total_hits = ?,
                                xh_count = ?, x_count = ?, sh_count = ?, s_count = ?, a_count = ?
                            WHERE id = ? AND mode = ?
                            """;
                    try (PreparedStatement stmt = conn.prepareStatement(updateStatsSql)) {
                        stmt.setLong(1, tscore);
                        stmt.setLong(2, rscore);
                        stmt.setInt(3, calculatedUserPp);
                        stmt.setInt(4, plays);
                        stmt.setInt(5, playtime);
                        stmt.setFloat(6, currentAcc);
                        stmt.setInt(7, userMaxCombo);
                        stmt.setInt(8, totalHits);
                        stmt.setInt(9, xh);
                        stmt.setInt(10, x);
                        stmt.setInt(11, sh);
                        stmt.setInt(12, s);
                        stmt.setInt(13, a);
                        stmt.setInt(14, userId);
                        stmt.setInt(15, effectiveMode);
                        stmt.executeUpdate();
                    }
                } else {
                    String insertStatsSql = """
                            INSERT INTO stats (
                                id, mode, tscore, rscore, pp, plays, playtime,
                                acc, max_combo, total_hits, xh_count, x_count, sh_count, s_count, a_count
                            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                            """;
                    try (PreparedStatement stmt = conn.prepareStatement(insertStatsSql)) {
                        stmt.setInt(1, userId);
                        stmt.setInt(2, effectiveMode);
                        stmt.setLong(3, tscore);
                        stmt.setLong(4, rscore);
                        stmt.setInt(5, calculatedUserPp);
                        stmt.setInt(6, plays);
                        stmt.setInt(7, playtime);
                        stmt.setFloat(8, currentAcc);
                        stmt.setInt(9, userMaxCombo);
                        stmt.setInt(10, totalHits);
                        stmt.setInt(11, xh);
                        stmt.setInt(12, x);
                        stmt.setInt(13, sh);
                        stmt.setInt(14, s);
                        stmt.setInt(15, a);
                        stmt.executeUpdate();
                    }
                }

                // 5. Update map play & pass counts
                if (beatmap != null && beatmap.id > 0) {
                    String mapUpdate = passed
                            ? "UPDATE maps SET plays = plays + 1, passes = passes + 1 WHERE id = ?"
                            : "UPDATE maps SET plays = plays + 1 WHERE id = ?";
                    try (PreparedStatement stmt = conn.prepareStatement(mapUpdate)) {
                        stmt.setInt(1, beatmap.id);
                        stmt.executeUpdate();
                    }
                }

                // 6. Calculate position on map leaderboard
                int position = 1;
                if (passed && !mapMd5.isBlank()) {
                    String rankSql = "SELECT COUNT(*) + 1 AS pos FROM scores WHERE map_md5 = ? AND mode = ? AND status = 2 AND score > ?";
                    try (PreparedStatement stmt = conn.prepareStatement(rankSql)) {
                        stmt.setString(1, mapMd5);
                        stmt.setInt(2, effectiveMode);
                        stmt.setLong(3, Math.min(classicScore, Integer.MAX_VALUE));
                        try (ResultSet rs = stmt.executeQuery()) {
                            if (rs.next()) {
                                position = rs.getInt("pos");
                            }
                        }
                    }
                }

                conn.commit();

                if (passed && (mapStatus == 1 || mapStatus == 2) && isPersonalBest) {
                    syncLeaderboardRedis(userId, effectiveMode, calculatedUserPp);
                }

                // Prepare return score record
                ScoreRecord sc = new ScoreRecord();
                sc.id = newScoreId;
                sc.userId = userId;
                sc.mapMd5 = mapMd5;
                sc.score = classicScore;
                sc.lazerScore = totalScore;
                sc.pp = pp;
                sc.acc = accuracy;
                sc.maxCombo = maxCombo;
                sc.mods = modsBitmask;
                sc.n300 = n300;
                sc.n100 = n100;
                sc.n50 = n50;
                sc.nmiss = nmiss;
                sc.ngeki = ngeki;
                sc.nkatu = nkatu;
                sc.grade = rank;
                sc.status = newStatus;
                sc.mode = effectiveMode;
                sc.playTimeEpochSec = System.currentTimeMillis() / 1000;
                sc.timeElapsed = timeElapsed;
                sc.perfect = isPerfect;

                User user = findUserById(userId);
                if (user != null) {
                    sc.username = user.name;
                    sc.country = user.country;
                }
                if (beatmap != null) {
                    sc.mapId = beatmap.id;
                    sc.setId = beatmap.setId;
                    sc.mapStatus = beatmap.status;
                    sc.artist = beatmap.artist;
                    sc.title = beatmap.title;
                    sc.version = beatmap.version;
                    sc.creator = beatmap.creator;
                    sc.diff = beatmap.diff;
                    sc.bpm = beatmap.bpm;
                    sc.cs = beatmap.cs;
                    sc.ar = beatmap.ar;
                    sc.od = beatmap.od;
                    sc.hp = beatmap.hp;
                    sc.totalLength = beatmap.totalLength;
                    sc.mapMaxCombo = beatmap.maxCombo;
                }

                ScoreSubmitResult result = new ScoreSubmitResult();
                result.score = sc;
                result.position = position;
                result.isPersonalBest = isPersonalBest;
                return result;

            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            logger.error("Failed to submit score for user {} on beatmap {}: {}", userId, beatmapId, e.getMessage(), e);
            return null;
        }
    }

    public static class RankingUserRecord {
        public User user;
        public UserStatistics stats;
        public int globalRank;
    }

    public static class CountryRankingRecord {
        public String code;
        public long activeUsers;
        public long playCount;
        public long rankedScore;
        public long performance;
    }

    public List<RankingUserRecord> findRankings(int mode, String type, String country, int page, int pageSize) {
        StringBuilder sql = new StringBuilder("""
                SELECT u.id AS user_id, u.name AS user_name, u.safe_name, u.country AS user_country,
                       u.donor_end, u.creation_time, u.latest_activity, u.custom_banner, u.priv,
                       s.tscore, s.rscore, s.pp, s.plays, s.playtime, s.acc, s.max_combo, s.total_hits,
                       s.xh_count, s.x_count, s.sh_count, s.s_count, s.a_count
                FROM stats s
                JOIN users u ON u.id = s.id
                WHERE s.mode = ? AND (u.priv & 1) = 1 AND (s.plays > 0 OR s.pp > 0 OR s.tscore > 0)
                """);

        boolean hasCountry = country != null && !country.isBlank();
        if (hasCountry) {
            sql.append(" AND UPPER(u.country) = UPPER(?) ");
        }

        if ("score".equalsIgnoreCase(type) || "ranked_score".equalsIgnoreCase(type)) {
            sql.append(" ORDER BY s.rscore DESC, s.tscore DESC ");
        } else if ("all".equalsIgnoreCase(type) || "total_score".equalsIgnoreCase(type)) {
            sql.append(" ORDER BY s.tscore DESC, s.rscore DESC ");
        } else {
            sql.append(" ORDER BY s.pp DESC, s.rscore DESC ");
        }

        sql.append(" LIMIT ? OFFSET ? ");

        int limit = Math.min(Math.max(pageSize, 1), 100);
        int offset = Math.max((page - 1) * limit, 0);

        List<RankingUserRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            stmt.setInt(p++, mode);
            if (hasCountry) {
                stmt.setString(p++, country.trim());
            }
            stmt.setInt(p++, limit);
            stmt.setInt(p++, offset);

            try (ResultSet rs = stmt.executeQuery()) {
                int index = 0;
                while (rs.next()) {
                    RankingUserRecord rec = new RankingUserRecord();
                    User u = new User();
                    u.id = rs.getInt("user_id");
                    u.name = rs.getString("user_name");
                    u.safeName = rs.getString("safe_name");
                    u.country = rs.getString("user_country");
                    u.donorEnd = rs.getInt("donor_end");
                    u.creationTime = rs.getInt("creation_time");
                    u.latestActivity = rs.getInt("latest_activity");
                    u.customBanner = rs.getString("custom_banner");
                    u.privileges = rs.getInt("priv");

                    UserStatistics st = new UserStatistics();
                    st.id = u.id;
                    st.mode = mode;
                    st.totalScore = rs.getLong("tscore");
                    st.rankedScore = rs.getLong("rscore");
                    st.pp = rs.getInt("pp");
                    st.plays = rs.getInt("plays");
                    st.playTime = rs.getInt("playtime");
                    st.accuracy = rs.getFloat("acc");
                    st.maxCombo = rs.getInt("max_combo");
                    st.totalHits = rs.getInt("total_hits");
                    st.xhCount = rs.getInt("xh_count");
                    st.xCount = rs.getInt("x_count");
                    st.shCount = rs.getInt("sh_count");
                    st.sCount = rs.getInt("s_count");
                    st.aCount = rs.getInt("a_count");
                    st.level = calculateLevel(st.totalScore);
                    st.levelProgress = calculateLevelProgress(st.totalScore);

                    rec.user = u;
                    rec.stats = st;
                    rec.globalRank = offset + index + 1;
                    st.globalRank = rec.globalRank;
                    list.add(rec);
                    index++;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding rankings for mode {}: {}", mode, e.getMessage());
        }
        return list;
    }

    public int countRankings(int mode, String country) {
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(*)
                FROM stats s
                JOIN users u ON u.id = s.id
                WHERE s.mode = ? AND (u.priv & 1) = 1 AND (s.plays > 0 OR s.pp > 0 OR s.tscore > 0)
                """);
        boolean hasCountry = country != null && !country.isBlank();
        if (hasCountry) {
            sql.append(" AND UPPER(u.country) = UPPER(?) ");
        }

        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            stmt.setInt(1, mode);
            if (hasCountry) {
                stmt.setString(2, country.trim());
            }
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            logger.error("Error counting rankings for mode {}: {}", mode, e.getMessage());
        }
        return 0;
    }

    public List<CountryRankingRecord> findCountryRankings(int mode, int page, int pageSize) {
        String sql = """
                SELECT UPPER(u.country) AS code,
                       COUNT(DISTINCT u.id) AS active_users,
                       COALESCE(SUM(s.plays), 0) AS play_count,
                       COALESCE(SUM(s.rscore), 0) AS ranked_score,
                       COALESCE(SUM(s.pp), 0) AS performance
                FROM users u
                JOIN stats s ON s.id = u.id AND s.mode = ?
                WHERE (u.priv & 1) = 1 AND (s.plays > 0 OR s.pp > 0 OR s.tscore > 0)
                  AND u.country IS NOT NULL AND u.country != '' AND u.country != 'XX'
                GROUP BY UPPER(u.country)
                ORDER BY performance DESC, ranked_score DESC
                LIMIT ? OFFSET ?
                """;

        int limit = Math.min(Math.max(pageSize, 1), 100);
        int offset = Math.max((page - 1) * limit, 0);

        List<CountryRankingRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, mode);
            stmt.setInt(2, limit);
            stmt.setInt(3, offset);

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    CountryRankingRecord c = new CountryRankingRecord();
                    c.code = rs.getString("code");
                    c.activeUsers = rs.getLong("active_users");
                    c.playCount = rs.getLong("play_count");
                    c.rankedScore = rs.getLong("ranked_score");
                    c.performance = rs.getLong("performance");
                    list.add(c);
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding country rankings for mode {}: {}", mode, e.getMessage());
        }
        return list;
    }

    public int countCountryRankings(int mode) {
        String sql = """
                SELECT COUNT(DISTINCT UPPER(u.country))
                FROM users u
                JOIN stats s ON s.id = u.id AND s.mode = ?
                WHERE (u.priv & 1) = 1 AND (s.plays > 0 OR s.pp > 0 OR s.tscore > 0)
                  AND u.country IS NOT NULL AND u.country != '' AND u.country != 'XX'
                """;
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            logger.error("Error counting country rankings for mode {}: {}", mode, e.getMessage());
        }
        return 0;
    }

    public List<Integer> findBeatmapsetIdsLocal(String query, int mode, int status, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT set_id
                FROM maps
                WHERE set_id > 0
                """);
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" AND (artist LIKE ? OR title LIKE ? OR creator LIKE ? OR version LIKE ?) ");
        }
        if (mode >= 0) {
            sql.append(" AND mode = ? ");
        }
        if (status != Integer.MIN_VALUE && status != -999) {
            sql.append(" AND status = ? ");
        }
        sql.append(" GROUP BY set_id ORDER BY MAX(last_update) DESC LIMIT ? OFFSET ? ");

        List<Integer> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            if (hasQuery) {
                String pattern = "%" + query.trim() + "%";
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
            }
            if (mode >= 0) {
                stmt.setInt(p++, mode);
            }
            if (status != Integer.MIN_VALUE && status != -999) {
                stmt.setInt(p++, status);
            }
            stmt.setInt(p++, Math.min(Math.max(limit, 1), 100));
            stmt.setInt(p++, Math.max(offset, 0));

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(rs.getInt("set_id"));
                }
            }
        } catch (SQLException e) {
            logger.error("Error searching local beatmapsets: {}", e.getMessage());
        }
        return list;
    }

    public int countBeatmapsetsLocal(String query, int mode, int status) {
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(DISTINCT set_id)
                FROM maps
                WHERE set_id > 0
                """);
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" AND (artist LIKE ? OR title LIKE ? OR creator LIKE ? OR version LIKE ?) ");
        }
        if (mode >= 0) {
            sql.append(" AND mode = ? ");
        }
        if (status != Integer.MIN_VALUE && status != -999) {
            sql.append(" AND status = ? ");
        }

        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            if (hasQuery) {
                String pattern = "%" + query.trim() + "%";
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
            }
            if (mode >= 0) {
                stmt.setInt(p++, mode);
            }
            if (status != Integer.MIN_VALUE && status != -999) {
                stmt.setInt(p++, status);
            }
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            logger.error("Error counting local beatmapsets: {}", e.getMessage());
        }
        return 0;
    }

    public List<User> searchUsers(String query, int limit, int offset) {
        StringBuilder sql = new StringBuilder("SELECT * FROM users WHERE (priv & 1) = 1");
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" AND (name LIKE ? OR safe_name LIKE ?)");
        }
        sql.append(" ORDER BY latest_activity DESC, id ASC LIMIT ? OFFSET ?");

        List<User> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            if (hasQuery) {
                String q = "%" + query.trim() + "%";
                stmt.setString(p++, q);
                stmt.setString(p++, q);
            }
            stmt.setInt(p++, Math.min(Math.max(limit, 1), 100));
            stmt.setInt(p++, Math.max(offset, 0));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(mapUser(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("Error searching users with query '{}': {}", query, e.getMessage());
        }
        return list;
    }

    public int countSearchUsers(String query) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM users WHERE (priv & 1) = 1");
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" AND (name LIKE ? OR safe_name LIKE ?)");
        }
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            if (hasQuery) {
                String q = "%" + query.trim() + "%";
                stmt.setString(1, q);
                stmt.setString(2, q);
            }
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException e) {
            logger.error("Error counting search users: {}", e.getMessage());
        }
        return 0;
    }

    public int countUsers() {
        String sql = "SELECT COUNT(*) FROM users WHERE (priv & 1) = 1";
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            logger.error("Error counting users: {}", e.getMessage());
        }
        return 0;
    }

    public int countBeatmapsets() {
        String sql = "SELECT COUNT(DISTINCT set_id) FROM maps WHERE set_id > 0";
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            logger.error("Error counting beatmapsets: {}", e.getMessage());
        }
        return 0;
    }

    public int countScores() {
        String sql = "SELECT COUNT(*) FROM scores";
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            logger.error("Error counting scores: {}", e.getMessage());
        }
        return 0;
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

    /** True when this call is the first to claim the command; false when it was claimed (executed) before. */
    public boolean claimAnticheatCommand(String commandId, String type, int userId) {
        String sql = "INSERT IGNORE INTO anticheat_commands (command_id, type, user_id) VALUES (?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, commandId);
            stmt.setString(2, type);
            stmt.setInt(3, userId);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("Error claiming anti-cheat command {}: {}", commandId, e.getMessage());
            throw new IllegalStateException("the command could not be recorded", e);
        }
    }

    /** Gives a claim back, so that a command that failed to run is executed when the anti-cheat delivers it again. */
    public void releaseAnticheatCommand(String commandId) {
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement("DELETE FROM anticheat_commands WHERE command_id = ?")) {
            stmt.setString(1, commandId);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("Error releasing anti-cheat command {}: {}", commandId, e.getMessage());
        }
    }

    /**
     * Restricts or unrestricts an account: the UNRESTRICT bit (1) of priv, the one bancho.jar uses. Rankings, chat and spectating
     * of this server read it. The cached copies of the account are dropped so that the change is seen at once.
     * Returns false when the account does not exist or could not be updated.
     */
    public boolean setRestricted(int userId, boolean restricted) {
        User user = findUserById(userId);
        if (user == null) return false;

        String sql = restricted ? "UPDATE users SET priv = priv & ~1 WHERE id = ?" : "UPDATE users SET priv = priv | 1 WHERE id = ?";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("Error {} user {}: {}", restricted ? "restricting" : "unrestricting", userId, e.getMessage());
            return false;
        }

        return true;
    }

    /** One line in the staff log that bancho.jar shows in its admin panel (from_id 0 = the system). Never throws. */
    public void writeStaffLog(int fromId, int toId, String action, String message) {
        String sql = "INSERT INTO staff_logs (from_id, to_id, action, msg) VALUES (?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, fromId);
            stmt.setInt(2, toId);
            stmt.setString(3, action.length() > 32 ? action.substring(0, 32) : action);
            stmt.setString(4, message != null && message.length() > 2048 ? message.substring(0, 2048) : message);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.warn("Could not write the staff log entry '{}' for user {}: {}", action, toId, e.getMessage());
        }
    }

    /** Removes the anti-cheat flags of one code from an account. Returns how many were removed. */
    public int deleteAnticheatFlags(int userId, String code) {
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement("DELETE FROM anticheat_flags WHERE user_id = ? AND code = ?")) {
            stmt.setInt(1, userId);
            stmt.setString(2, code);
            return stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("Error removing flags {} of user {}: {}", code, userId, e.getMessage());
            throw new IllegalStateException("the flags could not be removed", e);
        }
    }

    /** The pp of an account in every mode that has any, for the leaderboards of stable. */
    public java.util.Map<Integer, Double> findPpByMode(int userId) {
        java.util.Map<Integer, Double> result = new java.util.LinkedHashMap<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT mode, pp FROM stats WHERE id = ?")) {
            stmt.setInt(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getInt("mode"), rs.getDouble("pp"));
                }
            }
        } catch (SQLException e) {
            logger.warn("Could not read the pp of user {}: {}", userId, e.getMessage());
        }
        return result;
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

    // ---- score pins ----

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

    /** Pins one of the user's own, visible scores. Returns false if the score is not theirs. */
    public boolean pinScore(int userId, long scoreId) {
        try (Connection conn = getConnection()) {
            try (PreparedStatement st = conn.prepareStatement("SELECT 1 FROM scores WHERE id = ? AND userid = ? AND status != -1")) {
                st.setLong(1, scoreId);
                st.setInt(2, userId);
                try (ResultSet rs = st.executeQuery()) {
                    if (!rs.next()) return false;
                }
            }
            String sql = "INSERT IGNORE INTO score_pins (score_id, user_id, pinned_order) "
                    + "SELECT ?, ?, COALESCE(MAX(pinned_order), 0) + 1 FROM score_pins WHERE user_id = ?";
            try (PreparedStatement st = conn.prepareStatement(sql)) {
                st.setLong(1, scoreId);
                st.setInt(2, userId);
                st.setInt(3, userId);
                st.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            logger.error("Error pinning score {}: {}", scoreId, e.getMessage());
            return false;
        }
    }

    public boolean unpinScore(int userId, long scoreId) {
        try (Connection conn = getConnection();
             PreparedStatement st = conn.prepareStatement("DELETE FROM score_pins WHERE score_id = ? AND user_id = ?")) {
            st.setLong(1, scoreId);
            st.setInt(2, userId);
            return st.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("Error unpinning score {}: {}", scoreId, e.getMessage());
            return false;
        }
    }

    /** Moves a pinned score right after {@code afterId} or right before {@code beforeId} (display order, top first). */
    public boolean reorderPin(int userId, long scoreId, Long afterId, Long beforeId) {
        try (Connection conn = getConnection()) {
            List<Long> order = new ArrayList<>();
            try (PreparedStatement st = conn.prepareStatement("SELECT score_id FROM score_pins WHERE user_id = ? ORDER BY pinned_order DESC")) {
                st.setInt(1, userId);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) order.add(rs.getLong(1));
                }
            }
            if (!order.remove(Long.valueOf(scoreId))) return false;
            int idx = 0;
            if (afterId != null && order.contains(afterId)) {
                idx = order.indexOf(afterId) + 1;
            } else if (beforeId != null && order.contains(beforeId)) {
                idx = order.indexOf(beforeId);
            }
            order.add(idx, scoreId);
            try (PreparedStatement st = conn.prepareStatement("UPDATE score_pins SET pinned_order = ? WHERE score_id = ? AND user_id = ?")) {
                int value = order.size();
                for (long id : order) {
                    st.setInt(1, value--);
                    st.setLong(2, id);
                    st.setInt(3, userId);
                    st.addBatch();
                }
                st.executeBatch();
            }
            return true;
        } catch (SQLException e) {
            logger.error("Error reordering pin {}: {}", scoreId, e.getMessage());
            return false;
        }
    }

    private static final String SCORE_SELECT = """
            SELECT s.*,
                   COALESCE(u.name, '') AS user_name, COALESCE(u.country, 'XX') AS user_country,
                   COALESCE(m.id, 0) AS map_id, COALESCE(m.set_id, 0) AS set_id,
                   COALESCE(m.status, 0) AS map_status,
                   COALESCE(m.artist, '') AS artist, COALESCE(m.title, '') AS title,
                   COALESCE(m.version, '') AS version, COALESCE(m.creator, '') AS creator,
                   COALESCE(m.diff, 0.0) AS diff, COALESCE(m.bpm, 0.0) AS bpm,
                   COALESCE(m.cs, 0.0) AS cs, COALESCE(m.ar, 0.0) AS ar,
                   COALESCE(m.od, 0.0) AS od, COALESCE(m.hp, 0.0) AS hp,
                   COALESCE(m.total_length, 0) AS total_length, COALESCE(m.max_combo, 0) AS map_max_combo
            FROM scores s
            LEFT JOIN users u ON u.id = s.userid
            LEFT JOIN maps m ON m.md5 = s.map_md5
            """;

    /** A single score by id (any status except hidden), with user and beatmap data joined. */
    public ScoreRecord findScoreById(long scoreId) {
        String sql = SCORE_SELECT + " WHERE s.id = ? AND s.status != -1 LIMIT 1";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setLong(1, scoreId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return mapScoreRecord(rs);
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding score {}: {}", scoreId, e.getMessage());
        }
        return null;
    }

    /** Every non-failed visible score of a user on one beatmap, best first. */
    public List<ScoreRecord> findUserBeatmapScores(int beatmapId, int userId, int mode) {
        BeatmapRecord beatmap = findBeatmapById(beatmapId);
        if (beatmap == null || beatmap.md5 == null || beatmap.md5.isBlank()) {
            return Collections.emptyList();
        }
        String sql = SCORE_SELECT + " WHERE s.userid = ? AND s.map_md5 = ? AND s.mode = ? AND s.status != -1"
                + " AND s.grade != 'F' ORDER BY s.pp DESC, s.score DESC LIMIT 100";
        List<ScoreRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            stmt.setString(2, beatmap.md5);
            stmt.setInt(3, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(mapScoreRecord(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding scores of user {} on map {}: {}", userId, beatmapId, e.getMessage());
        }
        return list;
    }

    /** Counts a replay view for the score owner (shown as "replays watched by others"). */
    public void incrementReplayViews(int ownerUserId, int mode) {
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement("UPDATE stats SET replay_views = replay_views + 1 WHERE id = ? AND mode = ?")) {
            stmt.setInt(1, ownerUserId);
            stmt.setInt(2, mode);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.warn("Could not increment replay views for user {}: {}", ownerUserId, e.getMessage());
        }
    }

    /**
     * Removes a score from the leaderboards (status -1). If it was the player's best on the map, the best remaining score
     * takes its place, and the player's weighted pp is recalculated.
     */
    public boolean hideScore(long scoreId) {
        try (Connection conn = getConnection()) {
            int userId;
            String mapMd5;
            int mode;
            int status;

            try (PreparedStatement stmt = conn.prepareStatement("SELECT userid, map_md5, mode, status FROM scores WHERE id = ?")) {
                stmt.setLong(1, scoreId);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (!rs.next()) return false;
                    userId = rs.getInt("userid");
                    mapMd5 = rs.getString("map_md5");
                    mode = rs.getInt("mode");
                    status = rs.getInt("status");
                }
            }

            if (status == -1) return true;

            try (PreparedStatement stmt = conn.prepareStatement("UPDATE scores SET status = -1 WHERE id = ?")) {
                stmt.setLong(1, scoreId);
                stmt.executeUpdate();
            }

            if (status == 2) {
                String bestSql = "SELECT id FROM scores WHERE userid = ? AND map_md5 = ? AND mode = ? AND status = 0 AND grade != 'F' ORDER BY pp DESC, score DESC LIMIT 1";
                try (PreparedStatement stmt = conn.prepareStatement(bestSql)) {
                    stmt.setInt(1, userId);
                    stmt.setString(2, mapMd5);
                    stmt.setInt(3, mode);
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) {
                            try (PreparedStatement restore = conn.prepareStatement("UPDATE scores SET status = 2 WHERE id = ?")) {
                                restore.setLong(1, rs.getLong("id"));
                                restore.executeUpdate();
                            }
                        }
                    }
                }
            }

            int newPp = recalculateWeightedPp(conn, userId, mode);
            syncLeaderboardRedis(userId, mode, newPp);
            return true;
        } catch (SQLException e) {
            logger.error("Error hiding score {}: {}", scoreId, e.getMessage());
            return false;
        }
    }

    private int recalculateWeightedPp(Connection conn, int userId, int mode) throws SQLException {
        String ppSql = """
                SELECT SUM(pp * POW(0.95, rn - 1)) AS weighted_pp
                FROM (
                    SELECT pp, ROW_NUMBER() OVER (ORDER BY pp DESC) AS rn
                    FROM (
                        SELECT MAX(s.pp) AS pp
                        FROM scores s
                        JOIN maps m ON s.map_md5 = m.md5
                        WHERE s.userid = ? AND s.mode = ? AND m.status IN (1, 2) AND s.status = 2
                        GROUP BY s.map_md5
                    ) best_scores
                ) ranked
                """;
        int weighted = 0;
        try (PreparedStatement stmt = conn.prepareStatement(ppSql)) {
            stmt.setInt(1, userId);
            stmt.setInt(2, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    double wpp = rs.getDouble("weighted_pp");
                    if (!rs.wasNull()) weighted = (int) Math.round(wpp);
                }
            }
        }
        try (PreparedStatement stmt = conn.prepareStatement("UPDATE stats SET pp = ? WHERE id = ? AND mode = ?")) {
            stmt.setInt(1, weighted);
            stmt.setInt(2, userId);
            stmt.setInt(3, mode);
            stmt.executeUpdate();
        }
        return weighted;
    }

    public boolean saveAnticheatFlag(int userId, String username, String code, String summary, String hint, String source) {
        String sql = "INSERT INTO anticheat_flags (user_id, username, code, reason, hint, source) VALUES (?, ?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            stmt.setString(2, username != null ? username : "");
            stmt.setString(3, code);
            stmt.setString(4, summary);
            stmt.setString(5, hint);
            stmt.setString(6, source);
            stmt.executeUpdate();
            return true;
        } catch (SQLException e) {
            logger.error("Error saving anticheat flag for user {}: {}", userId, e.getMessage());
            return false;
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

    public void saveTelemetry(TelemetryRecord record) {
        String sql = "INSERT INTO user_telemetry " +
                "(user_id, username, ip, system_fingerprint, hardware_hash, os, lazer_version, arch, cpu, cores, gpu, ram_mb, resolution, refresh_rate, locale, timezone, raw_json) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, record.userId);
            stmt.setString(2, record.username != null ? record.username : "");
            stmt.setString(3, record.ip != null ? record.ip : "");
            stmt.setString(4, record.systemFingerprint != null ? record.systemFingerprint : "");
            stmt.setString(5, record.hardwareHash != null ? record.hardwareHash : "");
            stmt.setString(6, record.os);
            stmt.setString(7, record.lazerVersion);
            stmt.setString(8, record.arch);
            stmt.setString(9, record.cpu);
            stmt.setInt(10, record.cores);
            stmt.setString(11, record.gpu);
            stmt.setInt(12, record.ramMb);
            stmt.setString(13, record.resolution);
            stmt.setInt(14, record.refreshRate);
            stmt.setString(15, record.locale);
            stmt.setString(16, record.timezone);
            stmt.setString(17, record.rawJson);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("Error saving telemetry for user {}: {}", record.userId, e.getMessage());
        }
    }

    public List<TelemetryRecord> findOtherAccountsByFingerprint(String systemFingerprint, int excludeUserId) {
        if (systemFingerprint == null || systemFingerprint.isBlank()) return Collections.emptyList();
        String sql = "SELECT ut.* FROM user_telemetry ut " +
                "INNER JOIN (" +
                "  SELECT MAX(id) AS max_id FROM user_telemetry " +
                "  WHERE system_fingerprint = ? AND user_id != ? " +
                "  GROUP BY user_id LIMIT 10" +
                ") sub ON ut.id = sub.max_id ORDER BY ut.id DESC";
        return queryTelemetryList(sql, systemFingerprint, excludeUserId);
    }

    public List<TelemetryRecord> findOtherAccountsByHardwareHash(String hardwareHash, int excludeUserId) {
        if (hardwareHash == null || hardwareHash.isBlank()) return Collections.emptyList();
        String sql = "SELECT ut.* FROM user_telemetry ut " +
                "INNER JOIN (" +
                "  SELECT MAX(id) AS max_id FROM user_telemetry " +
                "  WHERE hardware_hash = ? AND user_id != ? " +
                "  GROUP BY user_id LIMIT 10" +
                ") sub ON ut.id = sub.max_id ORDER BY ut.id DESC";
        return queryTelemetryList(sql, hardwareHash, excludeUserId);
    }

    public List<TelemetryRecord> findOtherAccountsByIp(String ip, int excludeUserId) {
        if (ip == null || ip.isBlank() || "127.0.0.1".equals(ip)) return Collections.emptyList();
        String sql = "SELECT ut.* FROM user_telemetry ut " +
                "INNER JOIN (" +
                "  SELECT MAX(id) AS max_id FROM user_telemetry " +
                "  WHERE ip = ? AND user_id != ? " +
                "  GROUP BY user_id LIMIT 10" +
                ") sub ON ut.id = sub.max_id ORDER BY ut.id DESC";
        return queryTelemetryList(sql, ip, excludeUserId);
    }

    public List<TelemetryRecord> getRecentTelemetry(int userId, int limit) {
        String sql = "SELECT * FROM user_telemetry WHERE user_id = ? ORDER BY id DESC LIMIT " + Math.max(1, limit);
        List<TelemetryRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(mapTelemetryRecord(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("Error querying recent telemetry for user {}: {}", userId, e.getMessage());
        }
        return list;
    }

    private List<TelemetryRecord> queryTelemetryList(String sql, String param, int excludeUserId) {
        List<TelemetryRecord> list = new ArrayList<>();
        try (Connection conn = getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, param);
            stmt.setInt(2, excludeUserId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(mapTelemetryRecord(rs));
                }
            }
        } catch (SQLException e) {
            logger.error("Error querying telemetry list: {}", e.getMessage());
        }
        return list;
    }

    private TelemetryRecord mapTelemetryRecord(ResultSet rs) throws SQLException {
        TelemetryRecord r = new TelemetryRecord();
        r.id = rs.getLong("id");
        r.userId = rs.getInt("user_id");
        r.username = rs.getString("username");
        r.ip = rs.getString("ip");
        r.systemFingerprint = rs.getString("system_fingerprint");
        r.hardwareHash = rs.getString("hardware_hash");
        r.os = rs.getString("os");
        r.lazerVersion = rs.getString("lazer_version");
        r.arch = rs.getString("arch");
        r.cpu = rs.getString("cpu");
        r.cores = rs.getInt("cores");
        r.gpu = rs.getString("gpu");
        r.ramMb = rs.getInt("ram_mb");
        r.resolution = rs.getString("resolution");
        r.refreshRate = rs.getInt("refresh_rate");
        r.locale = rs.getString("locale");
        r.timezone = rs.getString("timezone");
        r.rawJson = rs.getString("raw_json");
        r.createdAt = rs.getTimestamp("created_at");
        return r;
    }

    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }
}
