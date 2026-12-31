package com.osuserverlist.lazer.multiplayer;

import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.MultiplayerRoomData.*;
import com.osuserverlist.lazer.models.ScoreDetails;

import java.sql.*;
import java.util.*;
import java.util.stream.Collectors;

/** Keeps the live matches in the same tables as bancho.jar keeps those of the stable client, so that both are found in one place. */
public class MatchHistory {
    private static final int TEAM_VERSUS = 2;

    private final DatabaseManager db;

    public MatchHistory(DatabaseManager db) {
        this.db = db;
    }

    /** One score of a live room. The match and the game appear with their first score. */
    public void save(Room room, long itemId, Map<String, Object> score, int userId) throws SQLException {
        int now = (int) (System.currentTimeMillis() / 1000);
        synchronized (room) {
            try (Connection conn = db.getConnection()) {
                if (room.historyId == null) {
                    room.historyId = insert(conn, "INSERT INTO mp_matches (name, created_at, lazer) VALUES (?, ?, 1)",
                            cut(room.settings.name == null || room.settings.name.isBlank() ? room.name : room.settings.name, 100), (int) (room.createdAt / 1000));
                }
                Integer game = room.historyGames.get(itemId);
                if (game == null) {
                    game = insertGame(conn, room, itemId, score, now);
                    room.historyGames.put(itemId, game);
                }
                insertScore(conn, room, game, score, userId);
                // A room can stay open for hours; it ended with the last map that was played.
                run(conn, "UPDATE mp_games SET ended_at = ? WHERE id = ?", now, game);
                run(conn, "UPDATE mp_matches SET ended_at = ? WHERE id = ?", now, room.historyId);
            }
        }
    }

    private int insertGame(Connection conn, Room room, long itemId, Map<String, Object> score, int now) throws SQLException {
        PlaylistItem item = room.playlist.stream().filter(one -> one.id == itemId).findFirst().orElseGet(PlaylistItem::new);
        int mapId = number(score, "beatmap_id");
        BeatmapRecord map = db.beatmaps().findBeatmapById(mapId);
        String name = map == null ? "" : map.artist + " - " + map.title + " [" + map.version + "]";
        return insert(conn, "INSERT INTO mp_games (match_id, map_id, map_md5, map_name, mode, mods, scoring_type, team_type, started_at, ended_at)"
                        + " VALUES (?, ?, ?, ?, ?, ?, 0, ?, ?, ?)", room.historyId, mapId, map == null ? "" : cut(map.md5, 32), cut(name, 255),
                number(score, "ruleset_id"), UserResponseBuilder.modsToInt(item.requiredMods), room.settings.matchType == TEAM_VERSUS ? 2 : 0,
                Math.max(0, now - (map == null ? 0 : map.totalLength)), now);
    }

    @SuppressWarnings("unchecked")
    private static void insertScore(Connection conn, Room room, int game, Map<String, Object> score, int userId) throws SQLException {
        List<Object> mods = score.get("mods") instanceof List<?> list ? (List<Object>) list : List.of();
        int[] hits = ScoreDetails.columns(number(score, "ruleset_id"), (Map<String, Object>) score.get("statistics"));
        RoomUser player = room.users.get(userId);
        // Stable counts blue as 1 and red as 2.
        int team = room.settings.matchType != TEAM_VERSUS || player == null ? 0 : player.team == 1 ? 1 : 2;
        int slot = room.slots == null ? -1 : Arrays.asList(room.slots).indexOf(userId);
        run(conn, "REPLACE INTO mp_scores (game_id, user_id, slot, team, mods, score, max_combo, n300, n100, n50, nmiss, ngeki, nkatu, passed, lazer_mods)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)", game, userId, Math.max(0, slot), team, UserResponseBuilder.modsToInt(mods),
                score.get("total_score"), number(score, "max_combo"), hits[0], hits[1], hits[2], hits[3], hits[4], hits[5],
                !Boolean.FALSE.equals(score.get("passed")), cut(acronyms(mods), 100));
    }

    /** Many mods of lazer have no bit in stable's number. */
    static String acronyms(List<Object> mods) {
        return mods.stream().map(mod -> String.valueOf(mod instanceof Map<?, ?> map ? map.get("acronym") : mod)).collect(Collectors.joining(","));
    }

    private static int number(Map<String, Object> score, String key) {
        return score.get(key) instanceof Number n ? n.intValue() : 0;
    }

    private static String cut(String text, int longest) {
        return text == null ? "" : text.length() <= longest ? text : text.substring(0, longest);
    }

    private static int insert(Connection conn, String sql, Object... values) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS)) {
            fill(st, values).executeUpdate();
            try (ResultSet keys = st.getGeneratedKeys()) {
                keys.next();
                return keys.getInt(1);
            }
        }
    }

    private static void run(Connection conn, String sql, Object... values) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement(sql)) {
            fill(st, values).executeUpdate();
        }
    }

    private static PreparedStatement fill(PreparedStatement st, Object... values) throws SQLException {
        for (int i = 0; i < values.length; i++) st.setObject(i + 1, values[i]);
        return st;
    }
}
