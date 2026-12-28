package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

public class RankingRepository {
    private static final Logger logger = LoggerFactory.getLogger(RankingRepository.class);

    private final DatabaseManager db;

    public RankingRepository(DatabaseManager db) {
        this.db = db;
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

    public record TeamRankingRecord(User.Team team, int position, int members, long performance, long rankedScore, long playCount) {}

    /** clanPriv: 1 member, 2 officer, 3 owner. */
    public record TeamMember(User user, int clanPriv, int pp) {}

    /**
     * Every clan with a public member, also one without plays. Restricted members are left out of the sums, and the order
     * is that of bancho.jar's get_clan_leaderboard.
     */
    private static final String TEAM_SELECT = """
            SELECT * FROM (
                SELECT c.id AS clan_id, c.name AS clan_name, c.tag AS clan_tag, c.flag AS clan_flag, COUNT(*) AS members,
                       COALESCE(SUM(s.pp), 0) AS performance, COALESCE(SUM(s.rscore), 0) AS ranked_score,
                       COALESCE(SUM(s.plays), 0) AS play_count,
                       ROW_NUMBER() OVER (ORDER BY COALESCE(SUM(s.pp), 0) DESC, c.id) AS position
                FROM clans c
                JOIN users u ON u.clan_id = c.id AND (u.priv & 3) = 3
                LEFT JOIN stats s ON s.id = u.id AND s.mode = ?
                GROUP BY c.id, c.name, c.tag, c.flag
            ) t
            """;

    private static TeamRankingRecord mapTeamRanking(ResultSet rs) throws SQLException {
        return new TeamRankingRecord(UserRepository.mapTeam(rs), rs.getInt("position"), rs.getInt("members"),
                rs.getLong("performance"), rs.getLong("ranked_score"), rs.getLong("play_count"));
    }

    public List<TeamRankingRecord> findTeamRankings(int mode, int page, int pageSize) {
        List<TeamRankingRecord> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(TEAM_SELECT + " ORDER BY position LIMIT ? OFFSET ?")) {
            stmt.setInt(1, mode);
            stmt.setInt(2, pageSize);
            stmt.setLong(3, (page - 1L) * pageSize);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) list.add(mapTeamRanking(rs));
            }
        } catch (SQLException e) {
            logger.error("Error finding team rankings for mode {}: {}", mode, e.getMessage());
        }
        return list;
    }

    public int countTeamRankings() {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT COUNT(DISTINCT c.id) FROM clans c JOIN users u ON u.clan_id = c.id AND (u.priv & 3) = 3");
             ResultSet rs = stmt.executeQuery()) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (SQLException e) {
            logger.error("Error counting team rankings: {}", e.getMessage());
            return 0;
        }
    }

    /** One clan with its sums and its place in the ranking, or null. */
    public TeamRankingRecord findTeam(int teamId, int mode) {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(TEAM_SELECT + " WHERE clan_id = ?")) {
            stmt.setInt(1, mode);
            stmt.setInt(2, teamId);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? mapTeamRanking(rs) : null;
            }
        } catch (SQLException e) {
            logger.error("Error finding team {}: {}", teamId, e.getMessage());
            return null;
        }
    }

    /** The public members of a clan: owner, officers, members, each group by pp. */
    public List<TeamMember> findTeamMembers(int teamId, int mode) {
        List<TeamMember> list = new ArrayList<>();
        String sql = "SELECT t.*, COALESCE(s.pp, 0) AS pp FROM (" + UserRepository.USER_SELECT
                + " WHERE u.clan_id = ? AND (u.priv & 3) = 3) t LEFT JOIN stats s ON s.id = t.id AND s.mode = ? "
                + "ORDER BY t.clan_priv DESC, pp DESC, t.id";
        try (Connection conn = db.getConnection(); PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, teamId);
            stmt.setInt(2, mode);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) list.add(new TeamMember(db.users().mapUser(rs), rs.getInt("clan_priv"), rs.getInt("pp")));
            }
        } catch (SQLException e) {
            logger.error("Error finding the members of team {}: {}", teamId, e.getMessage());
        }
        return list;
    }

    public List<RankingUserRecord> findRankings(int mode, String type, String country, int page, int pageSize) {
        return findRankings(mode, type, country, null, page, pageSize);
    }

    public List<RankingUserRecord> findRankings(int mode, String type, String country, Integer friendsOfUserId, int page, int pageSize) {
        StringBuilder sql = new StringBuilder("""
                SELECT u.id AS user_id, u.name AS user_name, u.safe_name, u.country AS user_country,
                       u.donor_end, u.creation_time, u.latest_activity, u.custom_banner, u.priv,
                       u.clan_id, c.name AS clan_name, c.tag AS clan_tag, c.flag AS clan_flag,
                       s.tscore, s.rscore, s.pp, s.plays, s.playtime, s.acc, s.max_combo, s.total_hits,
                       s.xh_count, s.x_count, s.sh_count, s.s_count, s.a_count
                FROM stats s
                JOIN users u ON u.id = s.id
                LEFT JOIN clans c ON c.id = u.clan_id
                WHERE s.mode = ? AND (u.priv & 1) = 1 AND (s.plays > 0 OR s.pp > 0 OR s.tscore > 0)
                """);

        boolean hasCountry = country != null && !country.isBlank();
        if (hasCountry) {
            sql.append(" AND UPPER(u.country) = UPPER(?) ");
        }
        boolean hasFriendsFilter = friendsOfUserId != null && friendsOfUserId > 0;
        if (hasFriendsFilter) {
            sql.append(" AND (u.id = ? OR u.id IN (SELECT user2 FROM relationships WHERE user1 = ? AND type = 'friend')) ");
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
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            stmt.setInt(p++, mode);
            if (hasCountry) {
                stmt.setString(p++, country.trim());
            }
            if (hasFriendsFilter) {
                stmt.setInt(p++, friendsOfUserId);
                stmt.setInt(p++, friendsOfUserId);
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
                    u.team = UserRepository.mapTeam(rs);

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
                    st.level = UserRepository.calculateLevel(st.totalScore);
                    st.levelProgress = UserRepository.calculateLevelProgress(st.totalScore);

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
        return countRankings(mode, country, null);
    }

    public int countRankings(int mode, String country, Integer friendsOfUserId) {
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
        boolean hasFriendsFilter = friendsOfUserId != null && friendsOfUserId > 0;
        if (hasFriendsFilter) {
            sql.append(" AND (u.id = ? OR u.id IN (SELECT user2 FROM relationships WHERE user1 = ? AND type = 'friend')) ");
        }

        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            stmt.setInt(p++, mode);
            if (hasCountry) {
                stmt.setString(p++, country.trim());
            }
            if (hasFriendsFilter) {
                stmt.setInt(p++, friendsOfUserId);
                stmt.setInt(p++, friendsOfUserId);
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
        try (Connection conn = db.getConnection();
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
        try (Connection conn = db.getConnection();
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
}
