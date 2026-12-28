package com.osuserverlist.lazer.handlers.chat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.signalr.NotificationHub;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class NotificationsHandler implements Handler {
    private static final Logger logger = LoggerFactory.getLogger(NotificationsHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int PAGE_SIZE = 50;

    private final AuthService authService;
    private final DatabaseManager db;
    private final NotificationHub notificationHub;
    private final ServerConfig config;

    public NotificationsHandler(ServerConfig config) {
        this(null, null, null, config);
    }

    public NotificationsHandler(AuthService authService, DatabaseManager db, NotificationHub notificationHub, ServerConfig config) {
        this.authService = authService;
        this.db = db;
        this.notificationHub = notificationHub;
        this.config = config;
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        if ("POST".equalsIgnoreCase(ctx.method().name()) || ctx.path().endsWith("/mark-read")) {
            handleMarkRead(ctx);
            return;
        }
        handleList(ctx);
    }

    public void handleList(@NotNull Context ctx) {
        User user = authService != null ? authService.caller(ctx) : null;
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        Long maxId = null;
        String maxIdParam = ctx.queryParam("max_id");
        if (maxIdParam != null && !maxIdParam.isBlank()) {
            try { maxId = Long.parseLong(maxIdParam.trim()); } catch (NumberFormatException ignored) {}
        }

        List<Map<String, Object>> notifications = new ArrayList<>();
        int unreadCount = 0;
        boolean hasMore = false;

        if (db != null) {
            String sql = maxId != null
                    ? "SELECT id, name, category, details_json, is_read, created_at FROM lazer_notifications WHERE user_id = ? AND id < ? ORDER BY id DESC LIMIT ?"
                    : "SELECT id, name, category, details_json, is_read, created_at FROM lazer_notifications WHERE user_id = ? ORDER BY id DESC LIMIT ?";
            try (Connection conn = db.getConnection()) {
                try (PreparedStatement st = conn.prepareStatement(sql)) {
                    st.setInt(1, user.id);
                    if (maxId != null) {
                        st.setLong(2, maxId);
                        st.setInt(3, PAGE_SIZE + 1);
                    } else {
                        st.setInt(2, PAGE_SIZE + 1);
                    }
                    try (ResultSet rs = st.executeQuery()) {
                        while (rs.next()) {
                            Map<String, Object> details = parseDetails(rs.getString("details_json"));
                            Timestamp ts = rs.getTimestamp("created_at");
                            notifications.add(formatNotification(
                                    rs.getLong("id"),
                                    rs.getString("name"),
                                    rs.getString("category"),
                                    rs.getInt("is_read") != 0,
                                    ts != null ? ts.toInstant() : Instant.now(),
                                    details
                            ));
                        }
                    }
                }
                if (notifications.size() > PAGE_SIZE) {
                    hasMore = true;
                    notifications = new ArrayList<>(notifications.subList(0, PAGE_SIZE));
                }
                try (PreparedStatement st = conn.prepareStatement(
                        "SELECT COUNT(*) FROM lazer_notifications WHERE user_id = ? AND is_read = 0")) {
                    st.setInt(1, user.id);
                    try (ResultSet rs = st.executeQuery()) {
                        if (rs.next()) unreadCount = rs.getInt(1);
                    }
                }
            } catch (SQLException e) {
                logger.error("Failed to list notifications for user {}: {}", user.id, e.getMessage());
                ctx.status(500).json(Map.of("error", "Database error"));
                return;
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("has_more", hasMore);
        resp.put("notifications", notifications);
        resp.put("unread_count", unreadCount);

        String proto = ctx.header("X-Forwarded-Proto");
        String effectiveScheme = (proto != null && !proto.isBlank()) ? proto.split(",")[0].trim() : ctx.scheme();
        String scheme = effectiveScheme.equalsIgnoreCase("https") ? "wss" : "ws";
        resp.put("notification_endpoint", scheme + "://" + ctx.host() + "/notification-server");

        ctx.status(200).json(resp);
    }

    public void handleMarkRead(@NotNull Context ctx) {
        User user = authService != null ? authService.caller(ctx) : null;
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        List<Long> ids = parseIds(ctx);
        if (db != null) {
            try (Connection conn = db.getConnection()) {
                if (ids.isEmpty()) {
                    try (PreparedStatement st = conn.prepareStatement(
                            "UPDATE lazer_notifications SET is_read = 1 WHERE user_id = ? AND is_read = 0")) {
                        st.setInt(1, user.id);
                        st.executeUpdate();
                    }
                } else {
                    String placeholders = String.join(",", Collections.nCopies(ids.size(), "?"));
                    try (PreparedStatement st = conn.prepareStatement(
                            "UPDATE lazer_notifications SET is_read = 1 WHERE user_id = ? AND id IN (" + placeholders + ")")) {
                        st.setInt(1, user.id);
                        for (int i = 0; i < ids.size(); i++) st.setLong(i + 2, ids.get(i));
                        st.executeUpdate();
                    }
                }
            } catch (SQLException e) {
                logger.error("Failed to mark notifications read for user {}: {}", user.id, e.getMessage());
                ctx.status(500).json(Map.of("error", "Database error"));
                return;
            }
        }
        ctx.status(200).json(Map.of());
    }

    /** One entry per talk: as long as it is unread, a further message replaces the last one. */
    public void pushPrivateMessage(int userId, Map<String, Object> details) {
        if (db == null) return;
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("DELETE FROM lazer_notifications WHERE user_id = ? AND name = 'channel_message'"
                     + " AND is_read = 0 AND JSON_EXTRACT(details_json, '$.channel_id') = ?")) {
            st.setInt(1, userId);
            st.setInt(2, (int) details.get("channel_id"));
            st.executeUpdate();
        } catch (SQLException e) {
            logger.warn("Could not replace the notification of a private message for user {}: {}", userId, e.getMessage());
        }
        createAndPush(userId, "channel_message", "channel", details);
    }

    public void markPrivateMessageRead(int userId, int channelId) {
        if (db == null) return;
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("UPDATE lazer_notifications SET is_read = 1 WHERE user_id = ? AND name = 'channel_message'"
                     + " AND is_read = 0 AND JSON_EXTRACT(details_json, '$.channel_id') = ?")) {
            st.setInt(1, userId);
            st.setInt(2, channelId);
            st.executeUpdate();
        } catch (SQLException e) {
            logger.warn("Could not mark the private messages of user {} as read: {}", userId, e.getMessage());
        }
    }

    /** Persists a notification row and pushes it live, as the event {@code new}, if the user is connected. */
    public Map<String, Object> createAndPush(int userId, String name, String category, Map<String, Object> details) {
        if (db == null || userId <= 0 || name == null || name.isBlank()) return null;
        String safeCategory = (category == null || category.isBlank()) ? "system" : category;
        Map<String, Object> safeDetails = details != null ? details : Collections.emptyMap();
        String detailsJson;
        try {
            detailsJson = MAPPER.writeValueAsString(safeDetails);
        } catch (Exception e) {
            detailsJson = "{}";
        }

        long id = -1;
        Instant createdAt = Instant.now();
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement(
                     "INSERT INTO lazer_notifications (user_id, name, category, details_json) VALUES (?, ?, ?, ?)",
                     Statement.RETURN_GENERATED_KEYS)) {
            st.setInt(1, userId);
            st.setString(2, name.length() > 64 ? name.substring(0, 64) : name);
            st.setString(3, safeCategory.length() > 32 ? safeCategory.substring(0, 32) : safeCategory);
            st.setString(4, detailsJson);
            st.executeUpdate();
            try (ResultSet keys = st.getGeneratedKeys()) {
                if (keys.next()) id = keys.getLong(1);
            }
        } catch (SQLException e) {
            logger.warn("Could not persist notification '{}' for user {}: {}", name, userId, e.getMessage());
            return null;
        }

        Map<String, Object> formatted = formatNotification(id, name, safeCategory, false, createdAt, safeDetails);
        if (notificationHub != null) {
            notificationHub.sendNotification(userId, formatted);
        }
        return formatted;
    }

    public static Map<String, Object> formatNotification(long id, String name, String category,
                                                         boolean isRead, Instant createdAt,
                                                         Map<String, Object> details) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", id);
        m.put("name", name);
        m.put("category", category != null ? category : "system");
        m.put("is_read", isRead);
        m.put("created_at", DateTimeFormatter.ISO_INSTANT.format(createdAt != null ? createdAt : Instant.now()));
        Map<String, Object> known = details != null ? details : Collections.emptyMap();
        // What the notification is about, for the game: a talk, a player, a medal, or nothing in particular.
        String about = known.containsKey("channel_id") ? "channel" : known.containsKey("achievement_id") ? "achievement"
                : known.containsKey("user_id") ? "user" : "system";
        Object number = known.get(about.equals("system") ? "id" : about + "_id");
        m.put("object_type", about);
        m.put("object_id", number instanceof Number n ? n.longValue() : 0L);
        m.put("source_user_id", known.get("user_id") instanceof Number n ? n.longValue() : 0L);
        m.put("details", known);
        return m;
    }

    private static Map<String, Object> parseDetails(String json) {
        if (json == null || json.isBlank()) return Collections.emptyMap();
        try {
            return MAPPER.readValue(json, new TypeReference<LinkedHashMap<String, Object>>() {});
        } catch (Exception e) {
            return Collections.emptyMap();
        }
    }

    private static List<Long> parseIds(Context ctx) {
        List<Long> ids = new ArrayList<>();
        for (String v : ctx.formParams("ids[]")) addLong(ids, v);
        for (String v : ctx.formParams("ids")) addLong(ids, v);
        if (ids.isEmpty()) {
            String body = ctx.body();
            if (body != null && body.trim().startsWith("{")) {
                try {
                    JsonNode root = MAPPER.readTree(body);
                    JsonNode arr = root.path("ids");
                    if (arr.isArray()) {
                        for (JsonNode n : arr) {
                            if (n.isNumber()) ids.add(n.asLong());
                            else addLong(ids, n.asText());
                        }
                    }
                } catch (Exception ignored) {}
            }
        }
        return ids;
    }

    private static void addLong(List<Long> ids, String raw) {
        if (raw == null || raw.isBlank()) return;
        try {
            ids.add(Long.parseLong(raw.trim()));
        } catch (NumberFormatException ignored) {}
    }
}
