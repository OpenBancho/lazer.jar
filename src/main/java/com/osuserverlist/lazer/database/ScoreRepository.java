package com.osuserverlist.lazer.database;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.calculators.AchievementEvaluator;
import com.osuserverlist.lazer.plugin.api.ScoreAttempt;
import com.osuserverlist.lazer.calculators.ScoreSimulator;
import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.ScoreDetails;
import com.osuserverlist.lazer.models.ScoreRecord;
import com.osuserverlist.lazer.models.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPool;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public class ScoreRepository {
    private static final Logger logger = LoggerFactory.getLogger(ScoreRepository.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long ACHIEVEMENTS_CACHE_TTL_MS = 5L * 60 * 1000;

    /** @param file the name of its picture, which starts with the mode unless it counts in all of them */
    public record AchievementDef(int id, String cond, String file, String name, String description) {
        /** What the game reads as UserAchievementUnlock. */
        public Map<String, Object> details(int userId) {
            String mode = file.contains("-") ? file.substring(0, file.indexOf('-')) : "";
            Map<String, Object> details = new java.util.LinkedHashMap<>();
            details.put("achievement_id", id);
            details.put("achievement_mode", List.of("osu", "taiko", "fruits", "mania").contains(mode) ? mode : null);
            details.put("cover_url", "https://assets.ppy.sh/medals/web/" + file + ".png");
            details.put("slug", file);
            details.put("title", name);
            details.put("description", description);
            details.put("user_id", userId);
            return details;
        }
    }
    private record CachedAchievements(List<AchievementDef> defs, long expiresAt) {}
    private volatile CachedAchievements achievementsCache;

    /**
     * The points of a play as lazer shows them. A play of stable has points on another scale (from thousands to hundreds of millions),
     * so they are worked out from what is known of it with the formulas of the game. It needs the map as m.
     */
    static String shownScore(String s) {
        String accuracy = "IF(@.acc > 1, @.acc / 100, @.acc)";
        String full = "GREATEST(COALESCE(m.max_combo, 0), @.max_combo, 1)";
        String rest = "(" + full + " - @.max_combo)";
        // The combo counts more the longer it is. What came next to the longest one is taken as shared out evenly between the misses.
        String combo = "((POW(@.max_combo, 1.5) + POW(" + rest + ", 1.5) / SQRT(GREATEST(@.nmiss, 1))) / POW(" + full + ", 1.5))";
        String flatCombo = "((@.max_combo + 0.8 * " + rest + ") / " + full + ")";
        String points = "CASE @.mode % 4 WHEN 1 THEN 250000 * " + flatCombo + " + 750000 * POW(" + accuracy + ", 3.6) "
                + "WHEN 2 THEN 1000000 * " + flatCombo + " * " + accuracy + " WHEN 3 THEN @.score "
                + "ELSE 500000 * " + accuracy + " * " + combo + " + 500000 * POW(" + accuracy + ", 5) END";
        String mods = "IF(@.mode % 4 = 3, 1, 0.96 * IF(@.mods & 1, 0.5, 1) * IF(@.mods & 2, 0.5, 1) * IF(@.mods & 8, 1.06, 1) * IF(@.mods & 16, 1.06, 1) "
                + "* IF(@.mods & 64, 1.1, 1) * IF(@.mods & 256, 0.3, 1) * IF(@.mods & 1024, 1.12, 1) * IF(@.mods & 4096, 0.9, 1) * IF(@.mods & 8320, 0.1, 1))";
        String reached = "IF(@.grade = 'F' AND @.mode % 4 != 3, LEAST(1, (@.n300 + @.n100 + @.n50) / " + full + "), 1)";
        return ("IF(@.lazer_score > 0, @.lazer_score, ROUND((" + points + ") * " + mods + " * " + reached + "))").replace("@", s);
    }

    private static final String SHOWN_SCORE = shownScore("s");

    private static final String SCORE_SELECT = "SELECT " + SHOWN_SCORE + " AS shown_score, " + """
            s.*,
                   COALESCE(u.name, '') AS user_name, COALESCE(u.country, 'XX') AS user_country,
                   cl.id AS clan_id, cl.name AS clan_name, cl.tag AS clan_tag, cl.flag AS clan_flag,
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
            LEFT JOIN clans cl ON cl.id = u.clan_id
            LEFT JOIN maps m ON m.md5 = s.map_md5
            """;

    private final DatabaseManager db;
    private final UserRepository users;
    private final BeatmapRepository beatmaps;

    public ScoreRepository(DatabaseManager db, UserRepository users, BeatmapRepository beatmaps) {
        this.db = db;
        this.users = users;
        this.beatmaps = beatmaps;
    }

    public static class ScoreSubmitResult {
        public ScoreRecord score;
        public int position;
        public boolean isPersonalBest;
    }

    void syncLeaderboardRedis(int userId, int mode, int pp) {
        JedisPool jedisPool = db.getJedisPool();
        if (jedisPool == null) return;
        User u = users.findUserById(userId);
        if (u == null || (u.privileges & 1) == 0) return;
        try (Jedis jedis = jedisPool.getResource()) {
            jedis.zadd("bjar:leaderboard:" + mode, pp, String.valueOf(userId));
        } catch (Exception e) {
            logger.warn("Failed to sync Redis leaderboard for user {} mode {}: {}", userId, mode, e.getMessage());
        }
    }

    public int findScoreRank(String mapMd5, int mode, float pp, long shownScore) {
        if (mapMd5 == null || mapMd5.isBlank()) return 1;
        try (Connection conn = db.getConnection()) {
            return findScoreRank(conn, mapMd5, mode, pp, shownScore);
        } catch (SQLException e) {
            logger.debug("Error computing score rank: {}", e.getMessage());
            return 1;
        }
    }

    /**
     * Whether the score s2 is above the score s on a leaderboard. They are sorted by pp in the relax modes and by score in the
     * others, by the points that the game shows. Which play of a player counts is decided by pp everywhere. Needs the map as m.
     */
    public static final String BETTER_ON_LEADERBOARD = "IF(s.mode >= 4, s2.pp > s.pp OR (s2.pp = s.pp AND s2.id < s.id), "
            + shownScore("s2") + " > " + SHOWN_SCORE + " OR (" + shownScore("s2") + " = " + SHOWN_SCORE + " AND s2.id < s.id))";

    /** The play with the most pp counts, and only without a difference the score decides. */
    static boolean beats(float pp, long score, float otherPp, long otherScore) {
        return pp > otherPp || (pp == otherPp && score > otherScore);
    }

    int findScoreRank(Connection conn, String mapMd5, int mode, float pp, long shownScore) throws SQLException {
        if (mapMd5 == null || mapMd5.isBlank()) return 1;
        String sql = "SELECT COUNT(*) + 1 FROM scores s JOIN users u ON u.id = s.userid AND (u.priv & 1) = 1 LEFT JOIN maps m ON m.md5 = s.map_md5 "
                + "WHERE s.map_md5 = ? AND s.mode = ? AND s.status = 2 AND s.grade != 'F' AND "
                + (mode >= 4 ? "(s.pp > ? OR (s.pp = ? AND " + SHOWN_SCORE + " > ?))" : SHOWN_SCORE + " > ?");
        try (PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, mapMd5);
            stmt.setInt(2, mode);
            int p = 3;
            if (mode >= 4) {
                stmt.setFloat(p++, pp);
                stmt.setFloat(p++, pp);
            }
            stmt.setLong(p, shownScore);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        }
        return 1;
    }

    public List<ScoreRecord> findUserScores(int userId, int mode, String type, boolean includeFails, int limit, int offset) {
        StringBuilder sql = new StringBuilder(SCORE_SELECT).append(" WHERE s.userid = ? AND s.mode = ? ");

        if ("firsts".equalsIgnoreCase(type)) {
            sql.append(" AND s.status = 2 AND s.grade != 'F' "
                    + "AND NOT EXISTS ("
                    + "SELECT 1 FROM scores s2 JOIN users u2 ON u2.id = s2.userid "
                    + "WHERE s2.map_md5 = s.map_md5 AND s2.mode = s.mode AND s2.status = 2 AND s2.grade != 'F' "
                    + "AND (u2.priv & 1) > 0 "
                    + "AND " + BETTER_ON_LEADERBOARD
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
        try (Connection conn = db.getConnection();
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

    public List<ScoreRecord> findBeatmapLeaderboard(int beatmapId, int mode, int limit) {
        return findBeatmapLeaderboard(beatmapId, mode, limit, "global", null, null, null, false);
    }

    public List<ScoreRecord> findBeatmapLeaderboard(int beatmapId, int mode, int limit,
                                                    String type, Integer viewerUserId, String viewerCountry,
                                                    Integer modsFilter, boolean legacyOnly) {
        List<ScoreRecord> list = new ArrayList<>();
        boolean known = leaderboard(SCORE_SELECT.replace("LEFT JOIN users u", "JOIN users u"),
                " ORDER BY " + (mode >= 4 ? "s.pp DESC, " : "") + "shown_score DESC, s.id LIMIT " + Math.clamp(limit, 1, 100),
                beatmapId, mode, type, viewerUserId, viewerCountry, modsFilter, legacyOnly, rs -> list.add(mapScoreRecord(rs)));
        return known ? list : Collections.emptyList();
    }

    /** How many players are on a leaderboard, not only on the part of it that is shown. */
    public int countBeatmapLeaderboard(int beatmapId, int mode, String type, Integer viewerUserId, String viewerCountry,
                                       Integer modsFilter, boolean legacyOnly) {
        int[] count = {0};
        leaderboard("SELECT COUNT(*) FROM scores s JOIN users u ON u.id = s.userid", "", beatmapId, mode, type, viewerUserId,
                viewerCountry, modsFilter, legacyOnly, rs -> count[0] = rs.getInt(1));
        return count[0];
    }

    private interface RowReader {
        void read(ResultSet rs) throws SQLException;
    }

    private boolean leaderboard(String select, String end, int beatmapId, int mode, String type, Integer viewerUserId,
                                String viewerCountry, Integer modsFilter, boolean legacyOnly, RowReader reader) {
        BeatmapRecord beatmap = beatmaps.findBeatmapById(beatmapId);
        if (beatmap == null || beatmap.md5 == null || beatmap.md5.isBlank()) return false;
        String scope = type == null ? "global" : type.trim().toLowerCase();
        if ("country".equals(scope) && (viewerCountry == null || viewerCountry.isBlank())) return false;
        boolean ofViewer = "friend".equals(scope) || "team".equals(scope);
        if (ofViewer && (viewerUserId == null || viewerUserId <= 0)) return false;

        List<Object> values = new ArrayList<>(List.of(beatmap.md5, mode));
        StringBuilder sql = new StringBuilder(select)
                .append(" WHERE s.map_md5 = ? AND s.mode = ? AND s.grade != 'F' AND (u.priv & 1) = 1 ");
        if (modsFilter != null) {
            // The best play with these mods, which need not be the best one of the player.
            sql.append(" AND s.status IN (1, 2) AND s.mods = ? AND NOT EXISTS (SELECT 1 FROM scores o WHERE o.userid = s.userid"
                    + " AND o.map_md5 = s.map_md5 AND o.mode = s.mode AND o.mods = s.mods AND o.status IN (1, 2) AND o.grade != 'F'"
                    + (legacyOnly ? " AND o.lazer_score = 0" : "")
                    + " AND (o.pp > s.pp OR (o.pp = s.pp AND (o.score > s.score OR (o.score = s.score AND o.id < s.id))))) ");
            values.add(modsFilter);
        } else {
            sql.append(" AND s.status = 2 ");
        }
        if (legacyOnly) sql.append(" AND s.lazer_score = 0 ");
        switch (scope) {
            case "country" -> {
                sql.append(" AND UPPER(u.country) = UPPER(?) ");
                values.add(viewerCountry.trim());
            }
            case "friend" -> {
                sql.append(" AND (s.userid = ? OR s.userid IN (SELECT user2 FROM relationships WHERE user1 = ? AND type = 'friend')) ");
                values.add(viewerUserId);
                values.add(viewerUserId);
            }
            case "team" -> {
                sql.append(" AND u.clan_id > 0 AND u.clan_id = (SELECT clan_id FROM users WHERE id = ?) ");
                values.add(viewerUserId);
            }
            default -> { }
        }
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.append(end).toString())) {
            for (int i = 0; i < values.size(); i++) stmt.setObject(i + 1, values.get(i));
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) reader.read(rs);
            }
        } catch (SQLException e) {
            logger.error("Error reading the leaderboard of beatmap {}: {}", beatmapId, e.getMessage());
        }
        return true;
    }

    public ScoreRecord findUserBeatmapScore(int beatmapId, int userId, int mode) {
        BeatmapRecord beatmap = beatmaps.findBeatmapById(beatmapId);
        if (beatmap == null || beatmap.md5 == null || beatmap.md5.isBlank()) {
            return null;
        }
        String sql = SCORE_SELECT.replace("LEFT JOIN users u", "JOIN users u")
                + " WHERE s.userid = ? AND s.map_md5 = ? AND s.mode = ? AND s.status = 2 AND s.grade != 'F'"
                + " ORDER BY s.pp DESC, s.score DESC LIMIT 1";
        try (Connection conn = db.getConnection();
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

        BeatmapRecord beatmap = beatmaps.findBeatmapById(beatmapId);
        if (beatmap == null && beatmapHash != null && !beatmapHash.isBlank()) {
            beatmap = beatmaps.findBeatmapByMd5(beatmapHash);
        }

        String problem = db.plugins().scoreProblem(new ScoreAttempt(userId,
                beatmap != null ? beatmap.maxCombo : 0, beatmap != null ? beatmap.totalLength : 0, effectiveMode,
                totalScore, totalScoreWithoutMods, accuracy, maxCombo, pp, passed, modsBitmask,
                n300, n100, n50, nmiss, ngeki, nkatu, timeElapsed));

        if (problem != null) {
            logger.warn("Rejecting impossible score in ScoreRepository for user {} on beatmap {}: {}",
                    userId, beatmapId, problem);
            return null;
        }

        String mapMd5 = (beatmap != null && beatmap.md5 != null && !beatmap.md5.isBlank())
                ? beatmap.md5
                : (beatmapHash != null ? beatmapHash : "");
        int mapStatus = (beatmap != null) ? beatmap.status : 0;
        int mapMaxCombo = (beatmap != null) ? beatmap.maxCombo : 0;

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
            logger.warn("Rejecting score in ScoreRepository after simulation for user {} on beatmap {}: {}",
                    userId, beatmapId, sim.rejectionReason);
            return null;
        }

        accuracy = sim.accuracy;
        rank = sim.grade;
        pp = sim.pp;

        return submitValidatedScore(userId, beatmap, effectiveMode, totalScore, accuracy, maxCombo, pp, rank,
                passed, modsBitmask, n300, n100, n50, nmiss, ngeki, nkatu, objectCount, timeElapsed, beatmapHash, apiMods, null);
    }

    /** Persists a score that has already passed plugin validation and server-side simulation. */
    public ScoreSubmitResult submitValidatedScore(
            int userId,
            BeatmapRecord beatmap,
            int effectiveMode,
            long totalScore,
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
            List<?> apiMods,
            ScoreDetails details
    ) {
        int baseRuleset = effectiveMode % 4;
        String mapMd5 = (beatmap != null && beatmap.md5 != null && !beatmap.md5.isBlank())
                ? beatmap.md5
                : (beatmapHash != null ? beatmapHash : "");
        int mapStatus = (beatmap != null) ? beatmap.status : 0;
        int mapMaxCombo = (beatmap != null) ? beatmap.maxCombo : 0;
        long classicScore = UserResponseBuilder.convertStandardisedToClassic(baseRuleset, totalScore, objectCount);
        String lazerModsJson = serializeLazerMods(apiMods);
        String normalizedRank = rank != null && !rank.isBlank() ? rank.toUpperCase() : "D";

        ScoreSubmitResult result;
        int calculatedUserPp;
        boolean shouldSyncRedis;

        try (Connection conn = db.getConnection()) {
            conn.setAutoCommit(false);
            try {
                long prevBestScore = 0;
                float prevBestPp = 0f;
                long prevBestId = -1;
                String prevBestGrade = null;
                boolean hasPreviousBest = false;

                if (!mapMd5.isBlank()) {
                    String checkPbSql = "SELECT id, score, pp, grade FROM scores WHERE userid = ? AND map_md5 = ? AND mode = ? AND status = 2 ORDER BY pp DESC, score DESC LIMIT 1";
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
                                prevBestGrade = rs.getString("grade");
                            }
                        }
                    }
                }

                boolean isPersonalBest = passed && (!hasPreviousBest || beats(pp, classicScore, prevBestPp, prevBestScore));
                int newStatus = !passed ? 0 : (isPersonalBest ? 2 : 1);

                if (isPersonalBest && prevBestId != -1) {
                    try (PreparedStatement stmt = conn.prepareStatement("UPDATE scores SET status = 1 WHERE id = ?")) {
                        stmt.setLong(1, prevBestId);
                        stmt.executeUpdate();
                    }
                }

                long newScoreId = -1;
                String insertSql = """
                        INSERT INTO scores (
                            userid, map_md5, score, lazer_score, pp, acc, max_combo, mods, lazer_mods,
                            n300, n100, n50, nmiss, ngeki, nkatu, grade, status, mode,
                            play_time, time_elapsed, client_flags, perfect, online_checksum, lazer_data
                        ) VALUES (
                            ?, ?, ?, ?, ?, ?, ?, ?, ?,
                            ?, ?, ?, ?, ?, ?, ?, ?, ?,
                            NOW(), ?, 0, ?, ?, ?
                        )
                        """;
                String checksum = UUID.randomUUID().toString().replace("-", "");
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
                    stmt.setString(9, lazerModsJson);
                    stmt.setInt(10, n300);
                    stmt.setInt(11, n100);
                    stmt.setInt(12, n50);
                    stmt.setInt(13, nmiss);
                    stmt.setInt(14, ngeki);
                    stmt.setInt(15, nkatu);
                    stmt.setString(16, normalizedRank);
                    stmt.setInt(17, newStatus);
                    stmt.setInt(18, effectiveMode);
                    stmt.setInt(19, timeElapsed);
                    stmt.setBoolean(20, isPerfect);
                    stmt.setString(21, checksum);
                    stmt.setString(22, details == null ? null : details.toJson());
                    stmt.executeUpdate();

                    try (ResultSet rs = stmt.getGeneratedKeys()) {
                        if (rs.next()) {
                            newScoreId = rs.getLong(1);
                        }
                    }
                }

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
                totalHits += n300 + n100 + n50 + (baseRuleset == 3 ? ngeki + nkatu : 0);
                tscore += classicScore;

                boolean isRankedMap = mapStatus == 1 || mapStatus == 2;
                if (passed) {
                    userMaxCombo = Math.max(userMaxCombo, maxCombo);

                    if (isRankedMap && isPersonalBest) {
                        if (prevBestId != -1 && prevBestGrade != null) {
                            switch (prevBestGrade.toUpperCase()) {
                                case "XH" -> xh = Math.max(0, xh - 1);
                                case "X" -> x = Math.max(0, x - 1);
                                case "SH" -> sh = Math.max(0, sh - 1);
                                case "S" -> s = Math.max(0, s - 1);
                                case "A" -> a = Math.max(0, a - 1);
                            }
                        }
                        switch (normalizedRank) {
                            case "XH" -> xh++;
                            case "X" -> x++;
                            case "SH" -> sh++;
                            case "S" -> s++;
                            case "A" -> a++;
                        }
                        // Less than before is possible: the best play is the one with the most pp.
                        rscore += classicScore - prevBestScore;
                    }
                }

                calculatedUserPp = currentPp;
                if (passed && isRankedMap && isPersonalBest) {
                    calculatedUserPp = computeWeightedPp(conn, userId, effectiveMode);
                    currentAcc = computeWeightedAccuracy(conn, userId, effectiveMode);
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

                if (beatmap != null && beatmap.id > 0) {
                    String mapUpdate = passed
                            ? "UPDATE maps SET plays = plays + 1, passes = passes + 1 WHERE id = ?"
                            : "UPDATE maps SET plays = plays + 1 WHERE id = ?";
                    try (PreparedStatement stmt = conn.prepareStatement(mapUpdate)) {
                        stmt.setInt(1, beatmap.id);
                        stmt.executeUpdate();
                    }
                }

                int position = 1;
                if (passed && !mapMd5.isBlank()) {
                    position = findScoreRank(conn, mapMd5, effectiveMode, pp, totalScore);
                }

                conn.commit();
                shouldSyncRedis = passed && isRankedMap && isPersonalBest;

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
                sc.lazerModsJson = lazerModsJson;
                sc.n300 = n300;
                sc.n100 = n100;
                sc.n50 = n50;
                sc.nmiss = nmiss;
                sc.ngeki = ngeki;
                sc.nkatu = nkatu;
                sc.grade = normalizedRank;
                sc.status = newStatus;
                sc.mode = effectiveMode;
                sc.playTimeEpochSec = System.currentTimeMillis() / 1000;
                sc.timeElapsed = timeElapsed;
                sc.details = details;
                sc.shownScore = totalScore;
                sc.perfect = isPerfect;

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

                result = new ScoreSubmitResult();
                result.score = sc;
                result.position = position;
                result.isPersonalBest = isPersonalBest;

            } catch (Exception e) {
                conn.rollback();
                throw e;
            } finally {
                conn.setAutoCommit(true);
            }
        } catch (SQLException e) {
            logger.error("Failed to submit score for user {} on beatmap {}: {}", userId, beatmap != null ? beatmap.id : 0, e.getMessage(), e);
            return null;
        }

        // Run outside the transaction connection so we never hold nested HikariCP connections.
        if (shouldSyncRedis) {
            syncLeaderboardRedis(userId, effectiveMode, calculatedUserPp);
        }
        if (passed && (modsBitmask & (128 | 8192)) == 0) {
            awardAchievements(userId, result.score, beatmap != null ? beatmap.diff : 0.0, baseRuleset);
        }
        User user = users.findUserById(userId);
        if (user != null) {
            result.score.username = user.name;
            result.score.country = user.country;
        }
        return result;
    }

    /** Told about each new medal of a player. */
    private volatile java.util.function.BiConsumer<Integer, AchievementDef> medalListener = (userId, medal) -> { };

    public void setMedalListener(java.util.function.BiConsumer<Integer, AchievementDef> listener) {
        this.medalListener = listener;
    }

    private void awardAchievements(int userId, ScoreRecord score, double starRating, int modeVn) {
        if (userId <= 0 || score == null) return;
        try (Connection conn = db.getConnection()) {
            List<AchievementDef> defs = loadAchievements(conn);
            if (defs.isEmpty()) return;

            java.util.Set<Integer> earned = new java.util.HashSet<>();
            try (PreparedStatement stmt = conn.prepareStatement("SELECT achid FROM user_achievements WHERE userid = ?")) {
                stmt.setInt(1, userId);
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) earned.add(rs.getInt("achid"));
                }
            }

            List<Integer> newlyEarned = new ArrayList<>();
            for (AchievementDef def : defs) {
                if (!earned.contains(def.id()) && AchievementEvaluator.matches(def.cond(), score, starRating, modeVn)) {
                    newlyEarned.add(def.id());
                }
            }
            if (!newlyEarned.isEmpty()) {
                try (PreparedStatement ins = conn.prepareStatement("INSERT IGNORE INTO user_achievements (userid, achid) VALUES (?, ?)")) {
                    for (int achId : newlyEarned) {
                        ins.setInt(1, userId);
                        ins.setInt(2, achId);
                        ins.addBatch();
                    }
                    ins.executeBatch();
                }
                logger.info("Awarded {} achievement(s) to user {}: {}", newlyEarned.size(), userId, newlyEarned);
                for (AchievementDef def : defs) {
                    if (newlyEarned.contains(def.id())) medalListener.accept(userId, def);
                }
            }
        } catch (Exception e) {
            logger.warn("Achievement evaluation failed for user {}: {}", userId, e.getMessage());
        }
    }

    private List<AchievementDef> loadAchievements(Connection conn) throws SQLException {
        long now = System.currentTimeMillis();
        CachedAchievements cached = this.achievementsCache;
        if (cached != null && now < cached.expiresAt()) {
            return cached.defs();
        }
        List<AchievementDef> list = new ArrayList<>();
        try (Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT id, cond, file, name, `desc` FROM achievements")) {
            while (rs.next()) {
                list.add(new AchievementDef(rs.getInt("id"), rs.getString("cond"), rs.getString("file"), rs.getString("name"), rs.getString("desc")));
            }
        }
        this.achievementsCache = new CachedAchievements(list, now + ACHIEVEMENTS_CACHE_TTL_MS);
        return list;
    }

    /** Pins one of the user's own, visible scores. Returns false if the score is not theirs. */
    public boolean pinScore(int userId, long scoreId) {
        try (Connection conn = db.getConnection()) {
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
        try (Connection conn = db.getConnection();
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
        try (Connection conn = db.getConnection()) {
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

    /** A single score by id (any status except hidden), with user and beatmap data joined. */
    public ScoreRecord findScoreById(long scoreId) {
        String sql = SCORE_SELECT + " WHERE s.id = ? AND s.status != -1 LIMIT 1";
        try (Connection conn = db.getConnection();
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
        BeatmapRecord beatmap = beatmaps.findBeatmapById(beatmapId);
        if (beatmap == null || beatmap.md5 == null || beatmap.md5.isBlank()) {
            return Collections.emptyList();
        }
        String sql = SCORE_SELECT + " WHERE s.userid = ? AND s.map_md5 = ? AND s.mode = ? AND s.status != -1"
                + " AND s.grade != 'F' ORDER BY s.pp DESC, s.score DESC LIMIT 100";
        List<ScoreRecord> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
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
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("UPDATE stats SET replay_views = replay_views + 1 WHERE id = ? AND mode = ?")) {
            stmt.setInt(1, ownerUserId);
            stmt.setInt(2, mode);
            stmt.executeUpdate();
            try (PreparedStatement month = conn.prepareStatement("INSERT INTO replay_views (user_id, month, count) VALUES (?, DATE_FORMAT(UTC_DATE(), '%Y-%m-01'), 1) "
                    + "ON DUPLICATE KEY UPDATE count = count + 1")) {
                month.setInt(1, ownerUserId);
                month.executeUpdate();
            }
        } catch (SQLException e) {
            logger.warn("Could not increment replay views for user {}: {}", ownerUserId, e.getMessage());
        }
    }

    /**
     * Removes a score from the leaderboards (status -1). If it was the player's best on the map, the best remaining score
     * takes its place, and the player's weighted pp is recalculated.
     */
    public boolean hideScore(long scoreId) {
        int userId;
        int mode;
        int newPp;
        try (Connection conn = db.getConnection()) {
            String mapMd5;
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
                String bestSql = "SELECT id FROM scores WHERE userid = ? AND map_md5 = ? AND mode = ? AND status IN (0, 1) AND grade != 'F' ORDER BY pp DESC, score DESC LIMIT 1";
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

            newPp = recalculateWeightedPp(conn, userId, mode);
        } catch (SQLException e) {
            logger.error("Error hiding score {}: {}", scoreId, e.getMessage());
            return false;
        }
        syncLeaderboardRedis(userId, mode, newPp);
        return true;
    }

    public int countScores() {
        String sql = "SELECT COUNT(*) FROM scores";
        try (Connection conn = db.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            logger.error("Error counting scores: {}", e.getMessage());
        }
        return 0;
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
        sc.shownScore = rs.getLong("shown_score");
        sc.details = ScoreDetails.fromJson(rs.getString("lazer_data"));
        sc.pp = rs.getFloat("pp");
        sc.acc = rs.getFloat("acc");
        sc.maxCombo = rs.getInt("max_combo");
        sc.mods = rs.getInt("mods");
        try {
            sc.lazerModsJson = rs.getString("lazer_mods");
        } catch (SQLException ignored) {}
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
            sc.team = UserRepository.mapTeam(rs);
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

    public static double withBonusPp(double weightedPp, int rankedPbCount) {
        return weightedPp + (417.0 - 1.0 / 3.0) * (1.0 - Math.pow(0.995, Math.clamp(rankedPbCount, 0, 1000)));
    }

    public static float calculateWeightedAccuracy(List<Double> topAccValues) {
        if (topAccValues == null || topAccValues.isEmpty()) return 0f;
        double weightedSum = 0.0;
        double weightTotal = 0.0;
        int limit = Math.min(topAccValues.size(), 100);
        for (int i = 0; i < limit; i++) {
            double raw = topAccValues.get(i);
            double accFraction = raw > 1.0 ? raw / 100.0 : raw;
            double weight = Math.pow(0.95, i);
            weightedSum += accFraction * weight;
            weightTotal += weight;
        }
        return weightTotal > 0.0 ? (float) (weightedSum / weightTotal) : 0f;
    }

    private static String serializeLazerMods(List<?> apiMods) {
        if (apiMods == null || apiMods.isEmpty()) return null;
        try {
            return JSON.writeValueAsString(apiMods);
        } catch (Exception e) {
            logger.debug("Failed to serialize lazer_mods: {}", e.getMessage());
            return null;
        }
    }

    private float computeWeightedAccuracy(Connection conn, int userId, int mode) throws SQLException {
        String accSql = """
                SELECT s.acc
                FROM scores s
                JOIN maps m ON s.map_md5 = m.md5
                WHERE s.userid = ? AND s.mode = ? AND m.status IN (1, 2) AND s.status = 2
                ORDER BY s.pp DESC
                LIMIT 100
                """;
        List<Double> accs = new ArrayList<>();
        try (PreparedStatement stmt = conn.prepareStatement(accSql)) {
            stmt.setInt(1, userId);
            stmt.setInt(2, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    accs.add(rs.getDouble("acc"));
                }
            }
        }
        return calculateWeightedAccuracy(accs);
    }

    private int computeWeightedPp(Connection conn, int userId, int mode) throws SQLException {
        return (int) Math.round(exactPp(conn, userId, mode));
    }

    /** The pp of a player before they are rounded for the table of statistics. */
    public double exactPp(Connection conn, int userId, int mode) throws SQLException {
        String ppSql = """
                SELECT SUM(pp * POW(0.95, rn - 1)) AS weighted_pp, COUNT(*) AS pb_count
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
            stmt.setInt(2, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    int pbCount = rs.getInt("pb_count");
                    double wpp = rs.getDouble("weighted_pp");
                    if (pbCount <= 0 || rs.wasNull()) return 0;
                    return withBonusPp(wpp, pbCount);
                }
            }
        }
        return 0;
    }

    private int recalculateWeightedPp(Connection conn, int userId, int mode) throws SQLException {
        int weighted = computeWeightedPp(conn, userId, mode);
        float acc = computeWeightedAccuracy(conn, userId, mode);
        try (PreparedStatement stmt = conn.prepareStatement("UPDATE stats SET pp = ?, acc = ? WHERE id = ? AND mode = ?")) {
            stmt.setInt(1, weighted);
            stmt.setFloat(2, acc);
            stmt.setInt(3, userId);
            stmt.setInt(4, mode);
            stmt.executeUpdate();
        }
        return weighted;
    }
}
