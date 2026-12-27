package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.plugin.api.ScoreAttempt;
import com.osuserverlist.lazer.calculators.ScoreSimulator;
import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;
import com.osuserverlist.lazer.models.BeatmapRecord;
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
import java.util.UUID;

public class ScoreRepository {
    private static final Logger logger = LoggerFactory.getLogger(ScoreRepository.class);

    private static final String SCORE_SELECT = """
            SELECT s.*,
                   COALESCE(u.name, '') AS user_name, COALESCE(u.country, 'XX') AS user_country,
                   cl.id AS clan_id, cl.name AS clan_name, cl.tag AS clan_tag,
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

    public int findScoreRank(String mapMd5, int mode, float pp, long classicScore) {
        if (mapMd5 == null || mapMd5.isBlank()) return 1;
        String sql = "SELECT COUNT(*) + 1 FROM scores s JOIN users u ON u.id = s.userid AND (u.priv & 1) = 1 "
                + "WHERE s.map_md5 = ? AND s.mode = ? AND s.status = 2 AND s.grade != 'F' AND (s.pp > ? OR (s.pp = ? AND s.score > ?))";
        try (Connection conn = db.getConnection();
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

    public List<ScoreRecord> findUserScores(int userId, int mode, String type, boolean includeFails, int limit, int offset) {
        StringBuilder sql = new StringBuilder(SCORE_SELECT).append(" WHERE s.userid = ? AND s.mode = ? ");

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
        BeatmapRecord beatmap = beatmaps.findBeatmapById(beatmapId);
        if (beatmap == null || beatmap.md5 == null || beatmap.md5.isBlank()) {
            return Collections.emptyList();
        }
        String sql = SCORE_SELECT.replace("LEFT JOIN users u", "JOIN users u")
                + " WHERE s.map_md5 = ? AND s.mode = ? AND s.status = 2 AND s.grade != 'F' AND (u.priv & 1) = 1"
                + " ORDER BY s.pp DESC, s.score DESC LIMIT ?";
        List<ScoreRecord> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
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

        long classicScore = UserResponseBuilder.convertStandardisedToClassic(baseRuleset, totalScore, objectCount);

        try (Connection conn = db.getConnection()) {
            conn.setAutoCommit(false);
            try {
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

                if (isPersonalBest && prevBestId != -1) {
                    try (PreparedStatement stmt = conn.prepareStatement("UPDATE scores SET status = 0 WHERE id = ?")) {
                        stmt.setLong(1, prevBestId);
                        stmt.executeUpdate();
                    }
                }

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

                int calculatedUserPp = currentPp;
                if (passed && (mapStatus == 1 || mapStatus == 2) && isPersonalBest) {
                    calculatedUserPp = computeWeightedPp(conn, userId, effectiveMode);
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
                    String rankSql = "SELECT COUNT(*) + 1 AS pos FROM scores s JOIN users u ON u.id = s.userid AND (u.priv & 1) = 1 "
                            + "WHERE s.map_md5 = ? AND s.mode = ? AND s.status = 2 AND s.score > ?";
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

                User user = users.findUserById(userId);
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
        } catch (SQLException e) {
            logger.warn("Could not increment replay views for user {}: {}", ownerUserId, e.getMessage());
        }
    }

    /**
     * Removes a score from the leaderboards (status -1). If it was the player's best on the map, the best remaining score
     * takes its place, and the player's weighted pp is recalculated.
     */
    public boolean hideScore(long scoreId) {
        try (Connection conn = db.getConnection()) {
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

    private int computeWeightedPp(Connection conn, int userId, int mode) throws SQLException {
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
            stmt.setInt(2, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    double wpp = rs.getDouble("weighted_pp");
                    if (!rs.wasNull()) return (int) Math.round(wpp);
                }
            }
        }
        return 0;
    }

    private int recalculateWeightedPp(Connection conn, int userId, int mode) throws SQLException {
        int weighted = computeWeightedPp(conn, userId, mode);
        try (PreparedStatement stmt = conn.prepareStatement("UPDATE stats SET pp = ? WHERE id = ? AND mode = ?")) {
            stmt.setInt(1, weighted);
            stmt.setInt(2, userId);
            stmt.setInt(3, mode);
            stmt.executeUpdate();
        }
        return weighted;
    }
}
