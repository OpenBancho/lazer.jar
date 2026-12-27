package com.osuserverlist.lazer.multiplayer;

import com.fasterxml.jackson.annotation.JsonAutoDetect.Visibility;
import com.fasterxml.jackson.annotation.PropertyAccessor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomEvent;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomSettings;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Keeps playlist rooms in the database, so that a restart of the server does not end them. Live rooms are not kept: the game leaves
 * them by itself when it loses the server.
 */
public class RoomStore {
    private static final Logger logger = LoggerFactory.getLogger(RoomStore.class);
    private static final ObjectMapper MAPPER = new ObjectMapper().setVisibility(PropertyAccessor.IS_GETTER, Visibility.NONE);
    private static final int SAVE_EVERY_SECONDS = 10;

    /** Everything of a room but its scores and who is in it right now. */
    public record Saved(long id, int hostId, String category, boolean closed, RoomSettings settings, List<PlaylistItem> playlist,
                        Set<Integer> participants, Integer duration, Integer maxAttempts, long startsAt, Long endsAt,
                        long createdAt, long lastActivity, List<RoomEvent> events) {}

    private final DatabaseManager db;
    private final MultiplayerManager rooms;
    /** The last activity of each room at the time it was saved. */
    private final Map<Long, Long> saved = new HashMap<>();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "room-store");
        t.setDaemon(true);
        return t;
    });

    public RoomStore(DatabaseManager db, MultiplayerManager rooms) {
        this.db = db;
        this.rooms = rooms;
    }

    static String toJson(Room room, List<RoomEvent> events) throws Exception {
        return MAPPER.writeValueAsString(new Saved(room.roomId, room.hostUserId, room.category, room.state == RoomState.CLOSED, room.settings,
                room.playlist, room.recentParticipants, room.duration, room.maxAttempts, room.startsAt, room.endsAt,
                room.createdAt, room.lastActivity, events));
    }

    static Saved fromJson(String json) throws Exception {
        return MAPPER.readValue(json, Saved.class);
    }

    /** Brings the rooms back and keeps them saved from now on. */
    public void start() {
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS lazer_rooms (id BIGINT NOT NULL PRIMARY KEY, host_id INT NOT NULL, "
                    + "body MEDIUMTEXT NOT NULL, INDEX idx_lazer_rooms_host (host_id)) DEFAULT CHARSET=utf8mb4");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS lazer_room_scores (id BIGINT AUTO_INCREMENT PRIMARY KEY, room_id BIGINT NOT NULL, "
                    + "item_id BIGINT NOT NULL, user_id INT NOT NULL, body MEDIUMTEXT NOT NULL, "
                    + "INDEX idx_lazer_room_scores_room (room_id), INDEX idx_lazer_room_scores_user (user_id)) DEFAULT CHARSET=utf8mb4");
            load(st);
        } catch (SQLException e) {
            logger.error("Playlist rooms could not be loaded and will not be saved", e);
            return;
        }
        rooms.setPlaylistScorePersister(this::saveScore);
        scheduler.scheduleWithFixedDelay(this::save, SAVE_EVERY_SECONDS, SAVE_EVERY_SECONDS, TimeUnit.SECONDS);
    }

    public void shutdown() {
        scheduler.shutdown();
        try {
            scheduler.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        save();
    }

    @SuppressWarnings("unchecked")
    private void load(Statement st) throws SQLException {
        try (ResultSet rs = st.executeQuery("SELECT id, body FROM lazer_rooms")) {
            while (rs.next()) {
                try {
                    Saved room = fromJson(rs.getString("body"));
                    rooms.restoreRoom(room);
                    saved.put(room.id(), room.lastActivity());
                } catch (Exception e) {
                    logger.warn("Room {} could not be restored: {}", rs.getLong("id"), e.getMessage());
                }
            }
        }
        try (ResultSet rs = st.executeQuery("SELECT room_id, item_id, user_id, body FROM lazer_room_scores ORDER BY id")) {
            while (rs.next()) {
                if (!saved.containsKey(rs.getLong("room_id"))) continue;
                try {
                    Map<String, Object> score = MAPPER.readValue(rs.getString("body"), Map.class);
                    rooms.restoreScore(rs.getLong("room_id"), rs.getLong("item_id"), score, rs.getInt("user_id"));
                } catch (Exception e) {
                    logger.warn("A score of room {} could not be restored: {}", rs.getLong("room_id"), e.getMessage());
                }
            }
        }
        if (!saved.isEmpty()) logger.info("Restored {} playlist room(s)", saved.size());
    }

    /** Writes what changed since last time and forgets the rooms the server has forgotten. */
    private synchronized void save() {
        rooms.pruneExpired();
        try (Connection conn = db.getConnection()) {
            for (Room room : rooms.getRooms(null, null, null)) {
                long activity = room.lastActivity;
                if (!MultiplayerManager.isPlaylist(room) || Long.valueOf(activity).equals(saved.get(room.roomId))) continue;
                try (PreparedStatement st = conn.prepareStatement("REPLACE INTO lazer_rooms (id, host_id, body) VALUES (?, ?, ?)")) {
                    st.setLong(1, room.roomId);
                    st.setInt(2, room.hostUserId);
                    st.setString(3, toJson(room, rooms.getRoomEvents(room.roomId)));
                    st.executeUpdate();
                }
                saved.put(room.roomId, activity);
            }
            for (Long id : List.copyOf(saved.keySet())) {
                if (rooms.getRoom(id) != null) continue;
                try (Statement st = conn.createStatement()) {
                    st.executeUpdate("DELETE FROM lazer_room_scores WHERE room_id = " + id);
                    st.executeUpdate("DELETE FROM lazer_rooms WHERE id = " + id);
                }
                saved.remove(id);
            }
        } catch (Exception e) {
            logger.warn("Playlist rooms could not be saved: {}", e.getMessage());
        }
    }

    private void saveScore(Room room, long itemId, Map<String, Object> score, int userId) throws Exception {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("INSERT INTO lazer_room_scores (room_id, item_id, user_id, body) VALUES (?, ?, ?, ?)")) {
            st.setLong(1, room.roomId);
            st.setLong(2, itemId);
            st.setInt(3, userId);
            st.setString(4, MAPPER.writeValueAsString(score));
            st.executeUpdate();
        }
    }
}
