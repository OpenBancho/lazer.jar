package com.osuserverlist.lazer.handlers.beatmaps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.RateLimiter;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.handlers.chat.NotificationsHandler;
import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;
import com.osuserverlist.lazer.models.User;
import io.javalin.http.Context;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What players say about a beatmap to make it better: suggestions, problems, praise and notes, each with replies. Suggestions and
 * problems are open until somebody resolves them. For a helpful one the mapper or the staff give one kudosu, which jarsu shows
 * on the profile and in a ranking of its own.
 */
public class DiscussionHandler {
    private static final Logger logger = LoggerFactory.getLogger(DiscussionHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> KINDS = Set.of("suggestion", "problem", "praise", "note");
    private static final int MAX_LENGTH = 5000;
    private static final int MAX_OPEN = 500;
    /** What the editor copies: 01:23:456 (1,2,3) - */
    private static final Pattern MOMENT = Pattern.compile("^\\s*(\\d{2,3}):(\\d{2})[:.](\\d{3})");
    private static final String PUBLIC = " JOIN users u ON u.id = d.user_id AND (u.priv & 3) = 3";
    private static final String KUDOSU = " FROM beatmap_discussions d WHERE d.kudosu_by IS NOT NULL AND d.deleted_at IS NULL";

    private final AuthService auth;
    private final DatabaseManager db;
    private final ServerConfig config;
    private final NotificationsHandler notifications;
    private final RateLimiter posted = new RateLimiter(10, 60_000);

    private record Post(long id, int setId, Long parentId, int userId, String kind, boolean kudosu) {}

    public DiscussionHandler(AuthService auth, DatabaseManager db, ServerConfig config, NotificationsHandler notifications) {
        this.auth = auth;
        this.db = db;
        this.config = config;
        this.notifications = notifications;
    }

    public static void tables(Statement st) throws SQLException {
        st.executeUpdate("CREATE TABLE IF NOT EXISTS beatmap_discussions (id BIGINT AUTO_INCREMENT PRIMARY KEY, set_id INT NOT NULL, beatmap_id INT NULL, "
                + "parent_id BIGINT NULL, user_id INT NOT NULL, kind VARCHAR(16) NOT NULL, moment INT NULL, message TEXT NOT NULL, "
                + "resolved TINYINT(1) NOT NULL DEFAULT 0, kudosu_by INT NULL, kudosu_at TIMESTAMP NULL, "
                + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, edited_at TIMESTAMP NULL, deleted_at TIMESTAMP NULL, "
                + "INDEX idx_discussion_set (set_id, parent_id), INDEX idx_discussion_user (user_id, kudosu_by)) DEFAULT CHARSET=utf8mb4");
    }

    /** The place in the song a message starts with, in milliseconds, or null. */
    static Integer moment(String message) {
        Matcher found = MOMENT.matcher(message);
        return found.find() ? Integer.parseInt(found.group(1)) * 60_000 + Integer.parseInt(found.group(2)) * 1000 + Integer.parseInt(found.group(3)) : null;
    }

    private static boolean isStaff(User user) {
        return (user.privileges & AuthService.STAFF_MASK) != 0;
    }

    /** Who uploaded the map here, or 0. Maps of osu! belong to nobody on this server. */
    private static int mapper(Connection conn, int setId) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT creator_id FROM bss_mapsets WHERE set_id = ?")) {
            st.setInt(1, setId);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        }
    }

    private static Map<String, Object> row(ResultSet rs) throws SQLException {
        boolean deleted = rs.getTimestamp("deleted_at") != null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", rs.getLong("id"));
        out.put("beatmapset_id", rs.getInt("set_id"));
        out.put("beatmap_id", rs.getObject("beatmap_id"));
        out.put("parent_id", rs.getObject("parent_id"));
        out.put("user_id", rs.getInt("user_id"));
        out.put("message_type", rs.getString("kind"));
        out.put("timestamp", rs.getObject("moment"));
        out.put("message", deleted ? null : rs.getString("message"));
        out.put("resolved", rs.getBoolean("resolved"));
        out.put("can_be_resolved", canBeResolved(rs.getString("kind")));
        out.put("kudosu", rs.getObject("kudosu_by") != null);
        out.put("created_at", iso(rs.getTimestamp("created_at")));
        out.put("edited_at", iso(rs.getTimestamp("edited_at")));
        out.put("deleted_at", iso(rs.getTimestamp("deleted_at")));
        return out;
    }

    private static boolean canBeResolved(String kind) {
        return kind.equals("suggestion") || kind.equals("problem");
    }

    private static String iso(Timestamp at) {
        return at == null ? null : at.toInstant().toString();
    }

    /** Everything about a set. A post that was deleted stays only as long as others answered it. */
    private Map<String, Object> all(Connection conn, int setId) throws SQLException {
        Map<Long, Map<String, Object>> posts = new LinkedHashMap<>();
        Set<Integer> authors = new LinkedHashSet<>();
        int open = 0;
        try (PreparedStatement st = conn.prepareStatement("SELECT d.* FROM beatmap_discussions d" + PUBLIC
                + " WHERE d.set_id = ? AND d.parent_id IS NULL ORDER BY d.moment IS NOT NULL, d.moment, d.id LIMIT " + MAX_OPEN)) {
            st.setInt(1, setId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> post = row(rs);
                    post.put("replies", new ArrayList<>());
                    posts.put(rs.getLong("id"), post);
                }
            }
        }
        try (PreparedStatement st = conn.prepareStatement("SELECT d.* FROM beatmap_discussions d" + PUBLIC
                + " WHERE d.set_id = ? AND d.parent_id IS NOT NULL AND d.deleted_at IS NULL ORDER BY d.id")) {
            st.setInt(1, setId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> above = posts.get(rs.getLong("parent_id"));
                    if (above == null) continue;
                    @SuppressWarnings("unchecked") List<Object> replies = (List<Object>) above.get("replies");
                    replies.add(row(rs));
                    authors.add(rs.getInt("user_id"));
                }
            }
        }
        posts.values().removeIf(post -> post.get("deleted_at") != null && ((List<?>) post.get("replies")).isEmpty());
        for (Map<String, Object> post : posts.values()) {
            authors.add((Integer) post.get("user_id"));
            if (post.get("deleted_at") == null && (boolean) post.get("can_be_resolved") && !(boolean) post.get("resolved")) open++;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("discussions", posts.values());
        out.put("users", db.users().findUsersByIds(conn, authors).values().stream().map(user -> UserResponseBuilder.formatCompactUser(user, config)).toList());
        out.put("open", open);
        out.put("mapper_id", mapper(conn, setId));
        return out;
    }

    private static Post find(Connection conn, long id) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT * FROM beatmap_discussions WHERE id = ? AND deleted_at IS NULL")) {
            st.setLong(1, id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? new Post(id, rs.getInt("set_id"), rs.getObject("parent_id", Long.class), rs.getInt("user_id"), rs.getString("kind"),
                        rs.getObject("kudosu_by") != null) : null;
            }
        }
    }

    private static long number(String text) {
        return text != null && text.matches("\\d{1,18}") ? Long.parseLong(text) : 0;
    }

    private static void refuse(Context ctx, int status, String why) {
        ctx.status(status).json(Map.of("error", why));
    }

    private static JsonNode body(Context ctx) {
        try {
            JsonNode body = MAPPER.readTree(ctx.body());
            return body == null ? MAPPER.createObjectNode() : body;
        } catch (Exception e) {
            return MAPPER.createObjectNode();
        }
    }

    /** @return the text, or null after refusing it */
    private static String message(Context ctx, JsonNode body) {
        String message = body.path("message").asText("").strip();
        if (message.isEmpty() || message.length() > MAX_LENGTH) {
            refuse(ctx, 422, "A message has 1 to " + MAX_LENGTH + " characters");
            return null;
        }
        return message;
    }

    /** GET /beatmapsets/discussions?beatmapset_id= */
    public void handleList(Context ctx) {
        int setId = (int) Math.min(number(ctx.queryParam("beatmapset_id")), Integer.MAX_VALUE);
        if (setId == 0) {
            refuse(ctx, 422, "beatmapset_id is missing");
            return;
        }
        try (Connection conn = db.getConnection()) {
            ctx.json(all(conn, setId));
        } catch (SQLException e) {
            failed(ctx, e);
        }
    }

    /** POST /beatmapsets/discussions {beatmapset_id, message_type, message, beatmap_id?} or {parent_id, message} */
    public void handlePost(Context ctx) {
        User user = auth.requireSpeaker(ctx);
        if (user == null) return;
        JsonNode body = body(ctx);
        String message = message(ctx, body);
        if (message == null) return;
        String key = "user:" + user.id;
        if (posted.isBlocked(key)) {
            refuse(ctx, 429, "You are writing too fast, wait a minute");
            return;
        }
        long parentId = body.path("parent_id").asLong(0);
        int setId = body.path("beatmapset_id").asInt(0);
        int beatmapId = body.path("beatmap_id").asInt(0);
        String kind = body.path("message_type").asText("");
        int answered = 0;
        Map<String, Object> out;
        try (Connection conn = db.getConnection()) {
            if (parentId > 0) {
                Post parent = find(conn, parentId);
                if (parent == null || parent.parentId != null) {
                    refuse(ctx, 404, "What you reply to is gone");
                    return;
                }
                setId = parent.setId;
                kind = "reply";
                beatmapId = 0;
                answered = parent.userId;
            } else {
                if (!KINDS.contains(kind)) {
                    refuse(ctx, 422, "message_type is suggestion, problem, praise or note");
                    return;
                }
                if (!known(conn, setId, beatmapId)) {
                    refuse(ctx, 404, "This beatmap does not exist");
                    return;
                }
                answered = mapper(conn, setId);
            }
            posted.recordFailure(key);
            try (PreparedStatement st = conn.prepareStatement(
                    "INSERT INTO beatmap_discussions (set_id, beatmap_id, parent_id, user_id, kind, moment, message) VALUES (?,?,?,?,?,?,?)")) {
                st.setInt(1, setId);
                st.setObject(2, beatmapId > 0 ? beatmapId : null);
                st.setObject(3, parentId > 0 ? parentId : null);
                st.setInt(4, user.id);
                st.setString(5, kind);
                st.setObject(6, parentId > 0 ? null : moment(message));
                st.setString(7, message);
                st.executeUpdate();
            }
            out = all(conn, setId);
        } catch (SQLException e) {
            failed(ctx, e);
            return;
        }
        if (answered > 0 && answered != user.id) {
            // The game knows no notification of its own for this, but shows those of comments.
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("user_id", user.id);
            details.put("username", user.name);
            details.put("commentable_type", "beatmapset");
            details.put("commentable_id", setId);
            details.put("message", message.length() > 140 ? message.substring(0, 140) : message);
            notifications.createAndPush(answered, "comment_reply", "comment", details);
        }
        ctx.json(out);
    }

    private static boolean known(Connection conn, int setId, int beatmapId) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT 1 FROM maps WHERE set_id = ? AND (? = 0 OR id = ?) LIMIT 1")) {
            st.setInt(1, setId);
            st.setInt(2, beatmapId);
            st.setInt(3, beatmapId);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next();
            }
        }
    }

    /** Changes one post when the player may, and answers with the whole discussion. */
    private void change(Context ctx, Change change) {
        User user = auth.requireSpeaker(ctx);
        if (user == null) return;
        try (Connection conn = db.getConnection()) {
            Post post = find(conn, number(ctx.pathParam("discussion")));
            if (post == null) {
                refuse(ctx, 404, "This post does not exist");
                return;
            }
            if (change.run(conn, user, post)) ctx.json(all(conn, post.setId));
        } catch (SQLException e) {
            failed(ctx, e);
        }
    }

    private interface Change {
        /** @return false after refusing it */
        boolean run(Connection conn, User user, Post post) throws SQLException;
    }

    private static void update(Connection conn, String set, Object value, long id) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("UPDATE beatmap_discussions SET " + set + " WHERE id = ?")) {
            int next = 1;
            if (value != null) st.setObject(next++, value);
            st.setLong(next, id);
            st.executeUpdate();
        }
    }

    /** PUT /beatmapsets/discussions/{discussion} {message} and/or {resolved} */
    public void handleEdit(Context ctx) {
        JsonNode body = body(ctx);
        change(ctx, (conn, user, post) -> {
            if (body.has("resolved")) {
                boolean allowed = isStaff(user) || user.id == post.userId || user.id == mapper(conn, post.setId);
                if (!allowed || post.parentId != null || !canBeResolved(post.kind)) {
                    refuse(ctx, 403, "Only its author, the mapper and staff can resolve a suggestion or a problem");
                    return false;
                }
                update(conn, "resolved = ?", body.path("resolved").asBoolean(), post.id);
            }
            if (body.has("message")) {
                if (user.id != post.userId) {
                    refuse(ctx, 403, "This is not your post");
                    return false;
                }
                String message = message(ctx, body);
                if (message == null) return false;
                update(conn, "edited_at = NOW(), message = ?", message, post.id);
                Integer moment = post.parentId == null ? moment(message) : null;
                update(conn, moment == null ? "moment = NULL" : "moment = ?", moment, post.id);
            }
            return true;
        });
    }

    /** DELETE /beatmapsets/discussions/{discussion} */
    public void handleDelete(Context ctx) {
        change(ctx, (conn, user, post) -> {
            if (user.id != post.userId && !isStaff(user)) {
                refuse(ctx, 403, "This is not your post");
                return false;
            }
            update(conn, "deleted_at = NOW()", null, post.id);
            return true;
        });
    }

    /** POST /beatmapsets/discussions/{discussion}/kudosu and DELETE */
    public void handleKudosu(Context ctx) {
        boolean give = "POST".equalsIgnoreCase(ctx.method().name());
        change(ctx, (conn, user, post) -> {
            if (user.id == post.userId || !(isStaff(user) || user.id == mapper(conn, post.setId))) {
                refuse(ctx, 403, "Only the mapper and staff give kudosu, and not to themselves");
                return false;
            }
            if (post.kind.equals("praise") || post.kind.equals("note")) {
                refuse(ctx, 422, "Kudosu is for suggestions, problems and replies that helped");
                return false;
            }
            if (give && !post.kudosu) update(conn, "kudosu_at = NOW(), kudosu_by = ?", user.id, post.id);
            if (!give) update(conn, "kudosu_at = NULL, kudosu_by = NULL", null, post.id);
            return true;
        });
    }

    public static int kudosuOf(Connection conn, int userId) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT COUNT(*)" + KUDOSU + " AND d.user_id = ?")) {
            st.setInt(1, userId);
            try (ResultSet rs = st.executeQuery()) {
                rs.next();
                return rs.getInt(1);
            }
        }
    }

    /** GET /users/{user_id}/kudosu?limit=&offset= -- where the kudosu of a player came from */
    public void handleKudosuHistory(Context ctx) {
        List<Map<String, Object>> out = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(
                "SELECT d.id, d.set_id, d.kudosu_at, g.id AS giver, g.name, (SELECT CONCAT(m.artist, ' - ', m.title) FROM maps m WHERE m.set_id = d.set_id LIMIT 1) AS title"
                        + " FROM beatmap_discussions d JOIN users g ON g.id = d.kudosu_by WHERE d.deleted_at IS NULL AND d.user_id = ?"
                        + " ORDER BY d.kudosu_at DESC, d.id DESC LIMIT ? OFFSET ?")) {
            st.setLong(1, number(ctx.pathParam("user_id")));
            st.setLong(2, Math.clamp(ctx.queryParam("limit") == null ? 5 : number(ctx.queryParam("limit")), 1, 50));
            st.setLong(3, number(ctx.queryParam("offset")));
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("id", rs.getLong("id"));
                    one.put("action", "give");
                    one.put("amount", 1);
                    one.put("model", "beatmap_discussion");
                    one.put("created_at", iso(rs.getTimestamp("kudosu_at")));
                    one.put("giver", Map.of("url", website() + "/u/" + rs.getInt("giver"), "username", rs.getString("name")));
                    one.put("post", Map.of("url", website() + "/beatmapsets/" + rs.getInt("set_id"),
                            "title", rs.getString("title") == null ? "a beatmap" : rs.getString("title")));
                    out.add(one);
                }
            }
            ctx.json(out);
        } catch (SQLException e) {
            failed(ctx, e);
        }
    }

    /** GET /rankings/kudosu */
    public void handleKudosuRanking(Context ctx) {
        try (Connection conn = db.getConnection()) {
            Map<Integer, Integer> totals = new LinkedHashMap<>();
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT d.user_id, COUNT(*) AS total FROM beatmap_discussions d" + PUBLIC
                    + " WHERE d.kudosu_by IS NOT NULL AND d.deleted_at IS NULL GROUP BY d.user_id ORDER BY total DESC, d.user_id LIMIT 50")) {
                while (rs.next()) totals.put(rs.getInt(1), rs.getInt(2));
            }
            Map<Integer, User> users = db.users().findUsersByIds(conn, totals.keySet());
            List<Object> ranking = new ArrayList<>();
            totals.forEach((id, total) -> {
                Map<String, Object> user = new LinkedHashMap<>(UserResponseBuilder.formatCompactUser(users.get(id), config));
                user.put("kudosu", Map.of("total", total, "available", total));
                ranking.add(user);
            });
            ctx.json(Map.of("ranking", ranking));
        } catch (SQLException e) {
            failed(ctx, e);
        }
    }

    private String website() {
        return config.websiteUrl() == null ? config.baseUrl() : config.websiteUrl();
    }

    private static void failed(Context ctx, SQLException e) {
        logger.error("Discussions failed: {}", e.getMessage());
        refuse(ctx, 500, "Database error");
    }
}
