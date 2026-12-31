package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class UserRepository {
    private static final Logger logger = LoggerFactory.getLogger(UserRepository.class);

    /** Accounts as {@link #mapUser} reads them, with their clan. */
    static final String USER_SELECT = "SELECT u.*, c.name AS clan_name, c.tag AS clan_tag, c.flag AS clan_flag FROM users u LEFT JOIN clans c ON c.id = u.clan_id";

    private final DatabaseManager db;

    public UserRepository(DatabaseManager db) {
        this.db = db;
    }

    public static class ScoreCounts {
        public int best = 0;
        public int recent = 0;
        public int firsts = 0;
        public int pinned = 0;
    }

    public User findUserByName(String name) {
        if (name == null || name.isBlank()) return null;
        String safeName = name.toLowerCase().replaceAll(" ", "_");

        String sql = USER_SELECT + " WHERE u.name = ? OR u.safe_name = ? LIMIT 1";
        try (Connection conn = db.getConnection();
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

        String sql = USER_SELECT + " WHERE u.id = ? LIMIT 1";
        try (Connection conn = db.getConnection();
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

    /**
     * The authenticator secret of an account, or null when 2FA is off. Throws when the database cannot say, so that a
     * failing database never lets a login through without its code.
     */
    public String findTotpSecret(int id) {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT totp_secret FROM users WHERE id = ?")) {
            stmt.setInt(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                String secret = rs.next() ? rs.getString(1) : null;
                return secret == null || secret.isBlank() ? null : secret;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("Could not read the 2FA state of user " + id, e);
        }
    }

    public void setPmFriendsOnly(int id, boolean friendsOnly) throws SQLException {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("UPDATE users SET pm_friends_only = ? WHERE id = ?")) {
            stmt.setBoolean(1, friendsOnly);
            stmt.setInt(2, id);
            stmt.executeUpdate();
        }
    }

    /** Several accounts with one query, by their id. */
    public Map<Integer, User> findUsersByIds(Collection<Integer> ids) throws SQLException {
        try (Connection conn = db.getConnection()) {
            return findUsersByIds(conn, ids);
        }
    }

    public Map<Integer, User> findUsersByIds(Connection conn, Collection<Integer> ids) throws SQLException {
        Map<Integer, User> users = new LinkedHashMap<>();
        if (ids.isEmpty()) return users;
        String in = String.join(",", Collections.nCopies(ids.size(), "?"));
        try (PreparedStatement stmt = conn.prepareStatement(USER_SELECT + " WHERE u.id IN (" + in + ")")) {
            int p = 1;
            for (int id : ids) stmt.setInt(p++, id);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    User user = mapUser(rs);
                    users.put(user.id, user);
                }
            }
        }
        return users;
    }

    public void updateUserLatestActivity(int userId) {
        if (userId <= 0) return;
        long now = System.currentTimeMillis() / 1000;
        String sql = "UPDATE users SET latest_activity = ? WHERE id = ?";
        try (Connection conn = db.getConnection();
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
        try (Connection conn = db.getConnection();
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
        try (Connection conn = db.getConnection();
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

    private record SlowCount(int count, long until) {}

    /** The first places of players with thousands of scores take a while to count, so those are remembered for five minutes. */
    private final Map<String, SlowCount> slowFirsts = new java.util.concurrent.ConcurrentHashMap<>();

    public ScoreCounts findScoreCounts(int userId, int mode) {
        ScoreCounts counts = new ScoreCounts();
        String sqlBest = "SELECT COUNT(*) FROM scores WHERE userid = ? AND mode = ? AND status = 2 AND grade != 'F'";
        String sqlRecent = "SELECT COUNT(*) FROM scores WHERE userid = ? AND mode = ? AND status != -1 AND play_time >= DATE_SUB(NOW(), INTERVAL 24 HOUR)";
        String sqlFirsts = "SELECT COUNT(*) FROM scores s LEFT JOIN maps m ON m.md5 = s.map_md5 WHERE s.userid = ? AND s.mode = ? AND s.status = 2 AND s.grade != 'F' "
                + "AND NOT EXISTS ("
                + "SELECT 1 FROM scores s2 JOIN users u2 ON u2.id = s2.userid "
                + "WHERE s2.map_md5 = s.map_md5 AND s2.mode = s.mode AND s2.status = 2 AND s2.grade != 'F' "
                + "AND (u2.priv & 1) > 0 "
                + "AND " + ScoreRepository.BETTER_ON_LEADERBOARD
                + ")";
        String sqlPinned = "SELECT COUNT(*) FROM score_pins sp JOIN scores s ON s.id = sp.score_id "
                + "WHERE sp.user_id = ? AND s.mode = ? AND s.status != -1";

        try (Connection conn = db.getConnection()) {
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
            SlowCount known = slowFirsts.get(userId + ":" + mode);
            if (known != null && known.until() > System.currentTimeMillis()) {
                counts.firsts = known.count();
            } else {
                long start = System.currentTimeMillis();
                try (PreparedStatement stmt = conn.prepareStatement(sqlFirsts)) {
                    stmt.setInt(1, userId);
                    stmt.setInt(2, mode);
                    try (ResultSet rs = stmt.executeQuery()) {
                        if (rs.next()) counts.firsts = rs.getInt(1);
                    }
                }
                long now = System.currentTimeMillis();
                slowFirsts.values().removeIf(count -> count.until() <= now);
                if (now - start > 100) slowFirsts.put(userId + ":" + mode, new SlowCount(counts.firsts, now + 5 * 60 * 1000));
            }
            try (PreparedStatement stmt = conn.prepareStatement(sqlPinned)) {
                stmt.setInt(1, userId);
                stmt.setInt(2, mode);
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) counts.pinned = rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            logger.debug("Error finding score counts: {}", e.getMessage());
        }
        return counts;
    }

    public int findFollowerCount(int userId) {
        String sql = "SELECT COUNT(*) AS total FROM relationships WHERE user2 = ? AND type = 'friend'";
        try (Connection conn = db.getConnection();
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

    public List<Integer> findFriendUserIds(int userId) {
        String sql = "SELECT user2 FROM relationships WHERE user1 = ? AND type = 'friend'";
        List<Integer> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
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

    public List<Integer> findBlockedUserIds(int userId) {
        String sql = "SELECT user2 FROM relationships WHERE user1 = ? AND type = 'block'";
        List<Integer> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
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

    public List<Integer> findReverseFriendUserIds(int userId) {
        String sql = "SELECT user1 FROM relationships WHERE user2 = ? AND type = 'friend'";
        List<Integer> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(rs.getInt("user1"));
                }
            }
        } catch (SQLException e) {
            logger.debug("Error finding reverse friends for user {}: {}", userId, e.getMessage());
        }
        return list;
    }

    public boolean setRelationship(int userId, int targetId, String type) {
        if (userId <= 0 || targetId <= 0 || userId == targetId) return false;
        try (Connection conn = db.getConnection()) {
            try (PreparedStatement del = conn.prepareStatement("DELETE FROM relationships WHERE user1 = ? AND user2 = ?")) {
                del.setInt(1, userId);
                del.setInt(2, targetId);
                del.executeUpdate();
            }
            try (PreparedStatement ins = conn.prepareStatement("INSERT INTO relationships (user1, user2, type) VALUES (?, ?, ?)")) {
                ins.setInt(1, userId);
                ins.setInt(2, targetId);
                ins.setString(3, type);
                ins.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            logger.error("Error setting relationship {} -> {} ({}): {}", userId, targetId, type, e.getMessage());
            return false;
        }
    }

    public boolean removeRelationship(int userId, int targetId, String type) {
        if (userId <= 0 || targetId <= 0) return false;
        try (Connection conn = db.getConnection();
             PreparedStatement del = conn.prepareStatement("DELETE FROM relationships WHERE user1 = ? AND user2 = ? AND type = ?")) {
            del.setInt(1, userId);
            del.setInt(2, targetId);
            del.setString(3, type);
            return del.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("Error removing relationship {} -> {} ({}): {}", userId, targetId, type, e.getMessage());
            return false;
        }
    }

    /** The pp of an account in every mode that has any, for the leaderboards of stable. */
    public Map<Integer, Double> findPpByMode(int userId) {
        Map<Integer, Double> result = new LinkedHashMap<>();
        try (Connection conn = db.getConnection();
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

    public List<User> searchUsers(String query, int limit, int offset) {
        StringBuilder sql = new StringBuilder(USER_SELECT).append(" WHERE (u.priv & 1) = 1");
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" AND (u.name LIKE ? OR u.safe_name LIKE ?)");
        }
        sql.append(" ORDER BY u.latest_activity DESC, u.id ASC LIMIT ? OFFSET ?");

        List<User> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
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
        try (Connection conn = db.getConnection();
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
        try (Connection conn = db.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            logger.error("Error counting users: {}", e.getMessage());
        }
        return 0;
    }

    /** The clan from the columns clan_id, clan_name, clan_tag and clan_flag, or null. */
    static User.Team mapTeam(ResultSet rs) throws SQLException {
        String name = rs.getString("clan_name");
        return name == null ? null : new User.Team(rs.getInt("clan_id"), name, rs.getString("clan_tag"), rs.getString("clan_flag"));
    }

    User mapUser(ResultSet rs) throws SQLException {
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
        user.pmFriendsOnly = rs.getBoolean("pm_friends_only");
        user.emailVerified = rs.getBoolean("email_verified");
        user.team = mapTeam(rs);
        try {
            user.customBadgeName = rs.getString("custom_badge_name");
            user.customBadgeIcon = rs.getString("custom_badge_icon");
        } catch (SQLException ignored) {}
        try {
            user.customBanner = rs.getString("custom_banner");
        } catch (SQLException ignored) {}
        try {
            user.customBackground = rs.getString("custom_background");
        } catch (SQLException ignored) {}
        try {
            user.profileColor = rs.getString("profile_color");
            user.profileColorSecondary = rs.getString("profile_color_secondary");
        } catch (SQLException ignored) {}
        return user;
    }
}
