package com.osuserverlist.lazer.handlers.users;

import com.osuserverlist.lazer.database.ScoreRepository;
import com.osuserverlist.lazer.handlers.beatmaps.BeatmapHandler;
import com.osuserverlist.lazer.models.User;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What a profile lists under "recent": places on leaderboards, first places that were lost, and medals. Nothing of it is stored, it follows from the plays. */
final class RecentActivity {
    private static final String OF_SOMEBODY_ELSE = "FROM scores s2 JOIN users u2 ON u2.id = s2.userid AND (u2.priv & 1) = 1 "
            + "WHERE s2.map_md5 = s.map_md5 AND s2.mode = s.mode AND s2.userid != s.userid AND s2.grade != 'F' AND " + ScoreRepository.BETTER_ON_LEADERBOARD;

    private static final String RANKS = "SELECT s.id, s.grade, s.mode, s.play_time AS at, m.id AS map_id, m.artist, m.title, m.version, "
            + "(SELECT COUNT(*) + 1 " + OF_SOMEBODY_ELSE + " AND s2.status = 2) AS place "
            + "FROM scores s JOIN maps m ON m.md5 = s.map_md5 WHERE s.userid = ? AND s.status = 2 AND s.grade IN ('S', 'SH', 'X', 'XH') "
            + "ORDER BY s.play_time DESC LIMIT ?";

    /** The play was the best one when it was made, and a later one is better. */
    private static final String LOST = "SELECT * FROM (SELECT s.id, s.grade, s.mode, m.id AS map_id, m.artist, m.title, m.version, 1 AS place, "
            + "(SELECT MIN(s2.play_time) " + OF_SOMEBODY_ELSE + " AND s2.status IN (1, 2) AND s2.id > s.id) AS at "
            + "FROM scores s JOIN maps m ON m.md5 = s.map_md5 WHERE s.userid = ? AND s.status = 2 AND s.grade != 'F' "
            + "AND NOT EXISTS (SELECT 1 " + OF_SOMEBODY_ELSE + " AND s2.status IN (1, 2) AND s2.id < s.id)) lost "
            + "WHERE at IS NOT NULL ORDER BY at DESC LIMIT ?";

    private static final String MEDALS = "SELECT a.id, a.file, a.name, ua.achieved_at AS at FROM user_achievements ua JOIN achievements a ON a.id = ua.achid "
            + "WHERE ua.userid = ? ORDER BY ua.achieved_at DESC LIMIT ?";

    private record Event(Timestamp at, Map<String, Object> row) { }

    private RecentActivity() { }

    static List<Map<String, Object>> of(Connection conn, User user, int offset, int limit) throws SQLException {
        List<Event> events = new ArrayList<>();
        for (String sql : List.of(RANKS, LOST, MEDALS)) {
            try (PreparedStatement st = conn.prepareStatement(sql)) {
                st.setInt(1, user.id);
                st.setInt(2, offset + limit);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        Map<String, Object> row = sql.equals(MEDALS) ? medal(rs) : play(rs, sql.equals(LOST));
                        String at = ProfileNumbers.isoOf(rs.getTimestamp("at"));
                        row.put("createdAt", at);
                        row.put("created_at", at);
                        row.put("user", Map.of("username", user.name, "url", "/users/" + user.id));
                        events.add(new Event(rs.getTimestamp("at"), row));
                    }
                }
            }
        }
        events.sort(Comparator.comparing(Event::at, Comparator.nullsFirst(Comparator.naturalOrder())).reversed());
        return events.stream().skip(offset).limit(limit).map(Event::row).toList();
    }

    private static Map<String, Object> medal(ResultSet rs) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getInt("id"));
        row.put("type", "achievement");
        row.put("achievement", Map.of("slug", rs.getString("file"), "name", rs.getString("name")));
        return row;
    }

    private static Map<String, Object> play(ResultSet rs, boolean lost) throws SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getLong("id"));
        row.put("type", lost ? "rankLost" : "rank");
        row.put("scoreRank", rs.getString("grade"));
        row.put("rank", rs.getInt("place"));
        row.put("mode", BeatmapHandler.modeToString(rs.getInt("mode") % 4));
        row.put("beatmap", Map.of("title", rs.getString("artist") + " - " + rs.getString("title") + " [" + rs.getString("version") + "]",
                "url", "/beatmaps/" + rs.getInt("map_id")));
        return row;
    }
}
