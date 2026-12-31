package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.models.UserStatistics;

import java.sql.*;
import java.util.ArrayList;
import java.util.List;

/** Charts, which the game calls spotlights: beatmap packs of the type "chart", whose maps are played for a while against each other. */
public class ChartRepository {
    /** @param id the game asks for a chart by number, which a pack does not have: its first day and its tag give one */
    public record Chart(int id, String tag, String name, Integer ruleset, String startsAt, String endsAt, int participants, List<Integer> setIds) {}

    private static final String PLAYS = " FROM beatmap_packs p JOIN beatmap_pack_sets ps ON ps.tag = p.tag JOIN maps m ON m.set_id = ps.set_id"
            + " JOIN scores s ON s.map_md5 = m.md5 AND s.grade <> 'F' AND s.play_time >= p.starts_at AND s.play_time < p.ends_at + INTERVAL 1 DAY"
            + " JOIN users u ON u.id = s.userid AND (u.priv & 1) = 1";

    private final DatabaseManager db;

    ChartRepository(DatabaseManager db) {
        this.db = db;
    }

    /** Those that have begun, newest first. */
    public List<Chart> charts() throws SQLException {
        List<Chart> charts = new ArrayList<>();
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT CRC32(CONCAT(tag, starts_at)) & 2147483647 AS id, tag, name, ruleset_id, starts_at, ends_at,"
                        + " (SELECT GROUP_CONCAT(set_id ORDER BY set_id) FROM beatmap_pack_sets s WHERE s.tag = c.tag) AS set_ids FROM beatmap_packs c"
                        + " WHERE type = 'chart' AND starts_at <= CURDATE() ORDER BY starts_at DESC, tag DESC LIMIT 100")) {
            while (rs.next()) {
                List<Integer> sets = new ArrayList<>();
                if (rs.getString("set_ids") != null) for (String set : rs.getString("set_ids").split(",")) sets.add(Integer.parseInt(set));
                charts.add(new Chart(rs.getInt("id"), rs.getString("tag"), rs.getString("name"), (Integer) rs.getObject("ruleset_id", Integer.class),
                        rs.getString("starts_at"), rs.getString("ends_at"), 0, sets));
            }
        }
        return charts;
    }

    public int participants(String tag, int mode) throws SQLException {
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(
                "SELECT COUNT(DISTINCT s.userid)" + PLAYS + " WHERE p.tag = ? AND s.mode = ?")) {
            st.setString(1, tag);
            st.setInt(2, mode);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** The best score of a player on each map, added up. @param friendsOf only this player and their friends, or 0 */
    public List<UserStatistics> ranking(String tag, int mode, int friendsOf) throws SQLException {
        String best = "SELECT s.userid, m.id AS map, MAX(" + ScoreRepository.shownScore("s") + ") AS points, MAX(IF(s.acc > 1, s.acc, s.acc * 100)) AS acc,"
                + " COUNT(*) AS plays, MAX(s.max_combo) AS combo, MAX(s.pp) AS pp" + PLAYS + " WHERE p.tag = ? AND s.mode = ?"
                + (friendsOf > 0 ? " AND (u.id = ? OR u.id IN (SELECT user2 FROM relationships WHERE user1 = ? AND type = 'friend'))" : "")
                + " GROUP BY s.userid, m.id";
        List<UserStatistics> ranking = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement("SELECT userid, SUM(points) AS points, AVG(acc) AS acc,"
                + " SUM(plays) AS plays, MAX(combo) AS combo, SUM(pp) AS pp FROM (" + best + ") b GROUP BY userid ORDER BY points DESC, userid LIMIT 40")) {
            st.setString(1, tag);
            st.setInt(2, mode);
            if (friendsOf > 0) {
                st.setInt(3, friendsOf);
                st.setInt(4, friendsOf);
            }
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    UserStatistics stats = new UserStatistics();
                    stats.id = rs.getInt("userid");
                    stats.mode = mode;
                    stats.totalScore = stats.rankedScore = rs.getLong("points");
                    stats.accuracy = rs.getFloat("acc");
                    stats.plays = rs.getInt("plays");
                    stats.maxCombo = rs.getInt("combo");
                    stats.pp = rs.getInt("pp");
                    stats.globalRank = ranking.size() + 1;
                    ranking.add(stats);
                }
            }
        }
        return ranking;
    }
}
