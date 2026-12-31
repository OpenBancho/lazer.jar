package com.osuserverlist.lazer.handlers.beatmaps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.shared.database.DatabaseChanges;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Beatmap packs: GET /beatmaps/packs[?type=], GET /beatmaps/packs/{tag}, GET /beatmaps/packs/{tag}/download
 * and, for staff, PUT /beatmaps/packs to create or replace a pack and DELETE /beatmaps/packs/{tag}.
 * Categories follow osu-web: standard, featured_artist, tournament, loved, chart, theme, artist.
 */
public class BeatmapPackHandler {
    private static final Logger logger = LoggerFactory.getLogger(BeatmapPackHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> TYPES = Set.of("standard", "featured_artist", "tournament", "loved", "chart", "theme", "artist");

    private final AuthService authService;
    private final DatabaseManager db;
    private final BeatmapHandler beatmapHandler;

    public BeatmapPackHandler(AuthService authService, DatabaseManager db, BeatmapHandler beatmapHandler) {
        this.authService = authService;
        this.db = db;
        this.beatmapHandler = beatmapHandler;
        createTables();
    }

    private void createTables() {
        String[] ddl = {
                "CREATE TABLE IF NOT EXISTS beatmap_packs (tag VARCHAR(64) NOT NULL PRIMARY KEY, name VARCHAR(255) NOT NULL, "
                        + "author VARCHAR(64) NOT NULL DEFAULT '', url VARCHAR(512) NOT NULL DEFAULT '', type VARCHAR(32) NOT NULL DEFAULT 'standard', "
                        + "ruleset_id TINYINT NULL, no_diff_reduction TINYINT(1) NOT NULL DEFAULT 0, "
                        + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS beatmap_pack_sets (tag VARCHAR(64) NOT NULL, set_id INT NOT NULL, "
                        + "PRIMARY KEY (tag, set_id)) DEFAULT CHARSET=utf8mb4"
        };
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            for (String sql : ddl) st.executeUpdate(sql);
            DatabaseChanges.addColumn(conn, st, "beatmap_packs", "starts_at", "DATE NULL");
            DatabaseChanges.addColumn(conn, st, "beatmap_packs", "ends_at", "DATE NULL");
        } catch (SQLException e) {
            logger.warn("Could not create beatmap pack tables: {}", e.getMessage());
        }
    }

    private Map<String, Object> packRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("author", rs.getString("author"));
        m.put("date", DateTimeFormatter.ISO_INSTANT.format(rs.getTimestamp("created_at").toInstant()));
        m.put("name", rs.getString("name"));
        m.put("no_diff_reduction", rs.getBoolean("no_diff_reduction"));
        m.put("ruleset_id", rs.getObject("ruleset_id"));
        m.put("tag", rs.getString("tag"));
        m.put("url", rs.getString("url"));
        m.put("type", rs.getString("type"));
        // Only a chart has these: what is played on its maps in between counts.
        m.put("starts_at", rs.getString("starts_at"));
        m.put("ends_at", rs.getString("ends_at"));
        return m;
    }

    /** GET /beatmaps/packs */
    public void handleList(@NotNull Context ctx) {
        String type = ctx.queryParam("type");
        String sql = "SELECT p.*, (SELECT COUNT(*) FROM beatmap_pack_sets s WHERE s.tag = p.tag) AS set_count FROM beatmap_packs p" + (type != null && TYPES.contains(type) ? " WHERE p.type = ?" : "") + " ORDER BY created_at DESC, tag DESC LIMIT 100";
        List<Map<String, Object>> packs = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
            if (sql.contains("p.type")) st.setString(1, type);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> pack = packRow(rs);
                    pack.put("beatmapset_count", rs.getInt("set_count"));
                    packs.add(pack);
                }
            }
        } catch (SQLException e) {
            logger.error("Pack list failed: {}", e.getMessage());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("beatmap_packs", packs);
        out.put("cursor_string", null);
        ctx.json(out);
    }

    private static boolean isDay(String text) {
        try {
            return java.time.LocalDate.parse(text) != null;
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    /** GET /beatmaps/packs/{tag} */
    public void handleGet(@NotNull Context ctx) {
        String tag = ctx.pathParam("tag");
        Map<String, Object> pack;
        List<Integer> setIds = new ArrayList<>();
        try (Connection conn = db.getConnection()) {
            try (PreparedStatement st = conn.prepareStatement("SELECT * FROM beatmap_packs WHERE tag = ?")) {
                st.setString(1, tag);
                try (ResultSet rs = st.executeQuery()) {
                    if (!rs.next()) {
                        ctx.status(404).json(Map.of("error", "Pack not found"));
                        return;
                    }
                    pack = packRow(rs);
                }
            }
            try (PreparedStatement st = conn.prepareStatement("SELECT set_id FROM beatmap_pack_sets WHERE tag = ? ORDER BY set_id")) {
                st.setString(1, tag);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) setIds.add(rs.getInt(1));
                }
            }
        } catch (SQLException e) {
            logger.error("Pack get failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
            return;
        }
        pack.put("beatmapsets", sets(setIds));
        // Every set of the pack, also those this server has no map of: an editor must not lose them.
        pack.put("beatmapset_ids", setIds);
        ctx.json(pack);
    }

    public List<Map<String, Object>> sets(List<Integer> setIds) {
        List<Map<String, Object>> sets = new ArrayList<>();
        for (int setId : setIds) {
            List<BeatmapRecord> maps = db.beatmaps().findBeatmapsBySetId(setId);
            if (!maps.isEmpty()) sets.add(beatmapHandler.formatBeatmapset(setId, maps));
        }
        return sets;
    }

    /** GET /beatmaps/packs/{tag}/download -- redirects to the pack archive */
    public void handleDownload(@NotNull Context ctx) {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT url FROM beatmap_packs WHERE tag = ?")) {
            st.setString(1, ctx.pathParam("tag"));
            try (ResultSet rs = st.executeQuery()) {
                String url = rs.next() ? rs.getString(1) : null;
                if (url == null || url.isBlank()) {
                    ctx.status(404).json(Map.of("error", "Pack archive not available"));
                    return;
                }
                ctx.redirect(url);
            }
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /**
     * PUT /beatmaps/packs (staff): {"tag":"S1","name":"Beatmap Pack #1","author":"x","url":"https://...","type":"standard",
     * "ruleset_id":0,"no_diff_reduction":false,"beatmapset_ids":[1,2,3]}
     */
    public void handlePut(@NotNull Context ctx) {
        if (authService.requireStaff(ctx) == null) return;
        JsonNode b;
        try {
            b = MAPPER.readTree(ctx.body());
        } catch (Exception e) {
            ctx.status(400).json(Map.of("error", "Malformed body"));
            return;
        }
        String tag = b.path("tag").asText("");
        String name = b.path("name").asText("");
        String type = b.path("type").asText("standard");
        String author = b.path("author").asText("");
        String url = b.path("url").asText("");
        if (!tag.matches("[A-Za-z0-9][A-Za-z0-9._-]{0,63}") || name.isBlank() || !TYPES.contains(type)) {
            ctx.status(422).json(Map.of("error", "tag (letters, digits, . _ -), name and a valid type are required"));
            return;
        }
        if (name.length() > 255 || author.length() > 64 || url.length() > 512) {
            ctx.status(422).json(Map.of("error", "name, author or url is too long"));
            return;
        }
        String starts = b.path("starts_at").asText("");
        String ends = b.path("ends_at").asText("");
        if (type.equals("chart") && !(isDay(starts) && isDay(ends) && starts.compareTo(ends) <= 0)) {
            ctx.status(422).json(Map.of("error", "a chart needs a first and a last day"));
            return;
        }
        try (Connection conn = db.getConnection()) {
            conn.setAutoCommit(false);
            try (PreparedStatement st = conn.prepareStatement(
                    "INSERT INTO beatmap_packs (tag, name, author, url, type, ruleset_id, no_diff_reduction, starts_at, ends_at) VALUES (?,?,?,?,?,?,?,?,?) "
                            + "ON DUPLICATE KEY UPDATE name = VALUES(name), author = VALUES(author), url = VALUES(url), type = VALUES(type), "
                            + "ruleset_id = VALUES(ruleset_id), no_diff_reduction = VALUES(no_diff_reduction), "
                            + "starts_at = VALUES(starts_at), ends_at = VALUES(ends_at)")) {
                st.setString(1, tag);
                st.setString(2, name);
                st.setString(3, author);
                st.setString(4, url);
                st.setString(5, type);
                if (b.hasNonNull("ruleset_id")) st.setInt(6, b.get("ruleset_id").asInt()); else st.setNull(6, Types.TINYINT);
                st.setBoolean(7, b.path("no_diff_reduction").asBoolean(false));
                st.setString(8, type.equals("chart") ? starts : null);
                st.setString(9, type.equals("chart") ? ends : null);
                st.executeUpdate();
            }
            if (b.has("beatmapset_ids")) {
                try (PreparedStatement del = conn.prepareStatement("DELETE FROM beatmap_pack_sets WHERE tag = ?");
                     PreparedStatement ins = conn.prepareStatement("INSERT IGNORE INTO beatmap_pack_sets (tag, set_id) VALUES (?, ?)")) {
                    del.setString(1, tag);
                    del.executeUpdate();
                    for (JsonNode id : b.get("beatmapset_ids")) {
                        ins.setString(1, tag);
                        ins.setInt(2, id.asInt());
                        ins.addBatch();
                    }
                    ins.executeBatch();
                }
            }
            conn.commit();
            ctx.json(Map.of("tag", tag));
        } catch (SQLException e) {
            logger.error("Pack save failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** DELETE /beatmaps/packs/{tag} (staff) */
    public void handleDelete(@NotNull Context ctx) {
        if (authService.requireStaff(ctx) == null) return;
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("DELETE p, s FROM beatmap_packs p LEFT JOIN beatmap_pack_sets s ON s.tag = p.tag WHERE p.tag = ?")) {
            st.setString(1, ctx.pathParam("tag"));
            if (st.executeUpdate() == 0) {
                ctx.status(404).json(Map.of("error", "Pack not found"));
                return;
            }
            ctx.json(Map.of("tag", ctx.pathParam("tag")));
        } catch (SQLException e) {
            logger.error("Pack delete failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }
}
