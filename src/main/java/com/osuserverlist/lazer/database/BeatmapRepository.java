package com.osuserverlist.lazer.database;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.models.BeatmapRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public class BeatmapRepository {
    private static final Logger logger = LoggerFactory.getLogger(BeatmapRepository.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DatabaseManager db;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(1500))
            .build();

    private final Map<Integer, BeatmapRecord> beatmapIdCache = new ConcurrentHashMap<>();
    private final Map<String, BeatmapRecord> beatmapMd5Cache = new ConcurrentHashMap<>();
    private final Map<Integer, List<BeatmapRecord>> beatmapSetCache = new ConcurrentHashMap<>();

    public BeatmapRepository(DatabaseManager db) {
        this.db = db;
    }

    public BeatmapRecord findBeatmapById(int id) {
        if (id <= 0) return null;
        BeatmapRecord cached = beatmapIdCache.get(id);
        if (cached != null) return cached;

        String sql = "SELECT * FROM maps WHERE id = ? LIMIT 1";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    if (bm != null) {
                        beatmapIdCache.put(bm.id, bm);
                        if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
                    }
                    return bm;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmap by id {}: {}", id, e.getMessage());
        }
        return fetchAndSaveBeatmap(id, null);
    }

    public BeatmapRecord findBeatmapByMd5(String md5) {
        if (md5 == null || md5.isBlank()) return null;
        BeatmapRecord cached = beatmapMd5Cache.get(md5);
        if (cached != null) return cached;

        String sql = "SELECT * FROM maps WHERE md5 = ? LIMIT 1";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, md5);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    if (bm != null) {
                        beatmapMd5Cache.put(bm.md5, bm);
                        if (bm.id > 0) beatmapIdCache.put(bm.id, bm);
                    }
                    return bm;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmap by md5 {}: {}", md5, e.getMessage());
        }
        return fetchAndSaveBeatmap(0, md5);
    }

    public List<BeatmapRecord> findBeatmapsBySetId(int setId) {
        if (setId <= 0) return Collections.emptyList();
        List<BeatmapRecord> cached = beatmapSetCache.get(setId);
        if (cached != null && !cached.isEmpty()) return cached;

        String sql = "SELECT * FROM maps WHERE set_id = ? ORDER BY diff ASC";
        List<BeatmapRecord> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, setId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    list.add(bm);
                    beatmapIdCache.put(bm.id, bm);
                    if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmaps for set id {}: {}", setId, e.getMessage());
        }
        if (list.isEmpty()) {
            fetchAndSaveBeatmapSet(setId);
            try (Connection conn = db.getConnection();
                 PreparedStatement stmt = conn.prepareStatement(sql)) {
                stmt.setInt(1, setId);
                try (ResultSet rs = stmt.executeQuery()) {
                    while (rs.next()) {
                        BeatmapRecord bm = mapBeatmapRecord(rs);
                        list.add(bm);
                        beatmapIdCache.put(bm.id, bm);
                        if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
                    }
                }
            } catch (SQLException ignored) {}
        }
        if (!list.isEmpty()) {
            beatmapSetCache.put(setId, list);
        }
        return list;
    }

    public BeatmapRecord fetchAndSaveBeatmap(int id, String md5) {
        ServerConfig config = db.getConfig();
        String apiKey = (config != null && config.osuApiKey != null && !config.osuApiKey.isBlank())
                ? config.osuApiKey : "";
        if (apiKey.isEmpty()) {
            return null;
        }

        String url = (id > 0)
                ? "https://osu.ppy.sh/api/get_beatmaps?k=" + apiKey + "&b=" + id
                : "https://osu.ppy.sh/api/get_beatmaps?k=" + apiKey + "&h=" + md5;

        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMillis(1500))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                JsonNode arr = JSON.readTree(resp.body());
                if (arr.isArray() && arr.size() > 0) {
                    return saveBeatmapJsonNode(arr.get(0));
                }
            }
        } catch (Exception e) {
            logger.debug("Beatmap fetch timeout or unavailable (id={}, md5={}): {}", id, md5, e.getMessage());
        }
        return null;
    }

    public void fetchAndSaveBeatmapSet(int setId) {
        ServerConfig config = db.getConfig();
        String apiKey = (config != null && config.osuApiKey != null && !config.osuApiKey.isBlank())
                ? config.osuApiKey : "";
        if (apiKey.isEmpty()) {
            return;
        }

        String url = "https://osu.ppy.sh/api/get_beatmaps?k=" + apiKey + "&s=" + setId;
        try {
            HttpRequest req = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofMillis(2000))
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                JsonNode arr = JSON.readTree(resp.body());
                if (arr.isArray()) {
                    for (JsonNode m : arr) {
                        saveBeatmapJsonNode(m);
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("Beatmapset fetch timeout or unavailable (setId={}): {}", setId, e.getMessage());
        }
    }

    public List<Integer> findBeatmapsetIdsLocal(String query, int mode, int status, int limit, int offset) {
        StringBuilder sql = new StringBuilder("""
                SELECT set_id
                FROM maps
                WHERE set_id > 0
                """);
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" AND (artist LIKE ? OR title LIKE ? OR creator LIKE ? OR version LIKE ?) ");
        }
        if (mode >= 0) {
            sql.append(" AND mode = ? ");
        }
        if (status != Integer.MIN_VALUE && status != -999) {
            sql.append(" AND status = ? ");
        }
        sql.append(" GROUP BY set_id ORDER BY MAX(last_update) DESC LIMIT ? OFFSET ? ");

        List<Integer> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            if (hasQuery) {
                String pattern = "%" + query.trim() + "%";
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
            }
            if (mode >= 0) {
                stmt.setInt(p++, mode);
            }
            if (status != Integer.MIN_VALUE && status != -999) {
                stmt.setInt(p++, status);
            }
            stmt.setInt(p++, Math.min(Math.max(limit, 1), 100));
            stmt.setInt(p++, Math.max(offset, 0));

            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    list.add(rs.getInt("set_id"));
                }
            }
        } catch (SQLException e) {
            logger.error("Error searching local beatmapsets: {}", e.getMessage());
        }
        return list;
    }

    public int countBeatmapsetsLocal(String query, int mode, int status) {
        StringBuilder sql = new StringBuilder("""
                SELECT COUNT(DISTINCT set_id)
                FROM maps
                WHERE set_id > 0
                """);
        boolean hasQuery = query != null && !query.isBlank();
        if (hasQuery) {
            sql.append(" AND (artist LIKE ? OR title LIKE ? OR creator LIKE ? OR version LIKE ?) ");
        }
        if (mode >= 0) {
            sql.append(" AND mode = ? ");
        }
        if (status != Integer.MIN_VALUE && status != -999) {
            sql.append(" AND status = ? ");
        }

        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql.toString())) {
            int p = 1;
            if (hasQuery) {
                String pattern = "%" + query.trim() + "%";
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
                stmt.setString(p++, pattern);
            }
            if (mode >= 0) {
                stmt.setInt(p++, mode);
            }
            if (status != Integer.MIN_VALUE && status != -999) {
                stmt.setInt(p++, status);
            }
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getInt(1);
                }
            }
        } catch (SQLException e) {
            logger.error("Error counting local beatmapsets: {}", e.getMessage());
        }
        return 0;
    }

    public int countBeatmapsets() {
        String sql = "SELECT COUNT(DISTINCT set_id) FROM maps WHERE set_id > 0";
        try (Connection conn = db.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            if (rs.next()) return rs.getInt(1);
        } catch (SQLException e) {
            logger.error("Error counting beatmapsets: {}", e.getMessage());
        }
        return 0;
    }

    private BeatmapRecord saveBeatmapJsonNode(JsonNode m) {
        try {
            int bId = m.path("beatmap_id").asInt();
            long setId = m.path("beatmapset_id").asLong();
            int status = m.path("approved").asInt();
            String fileMd5 = m.path("file_md5").asText("");
            String artist = DatabaseManager.sanitizeUtf8mb3(m.path("artist").asText(""), 128);
            String title = DatabaseManager.sanitizeUtf8mb3(m.path("title").asText(""), 128);
            String version = DatabaseManager.sanitizeUtf8mb3(m.path("version").asText(""), 128);
            String creator = DatabaseManager.sanitizeUtf8mb3(m.path("creator").asText(""), 19);
            String filename = DatabaseManager.sanitizeUtf8mb3(artist + " - " + title + " [" + version + "].osu", 256);
            int totalLength = m.path("total_length").asInt();
            int maxCombo = m.path("max_combo").asInt(0);
            int mode = m.path("mode").asInt(0);
            float bpm = (float) m.path("bpm").asDouble(0.0);
            float cs = (float) m.path("diff_size").asDouble(0.0);
            float od = (float) m.path("diff_overall").asDouble(0.0);
            float ar = (float) m.path("diff_approach").asDouble(0.0);
            float hp = (float) m.path("diff_drain").asDouble(0.0);
            float diff = (float) m.path("difficultyrating").asDouble(0.0);

            String insertMap = """
                    INSERT INTO maps (
                        id, server, set_id, status, md5, artist, title, version, creator,
                        filename, last_update, total_length, max_combo, frozen, plays, passes,
                        mode, bpm, cs, ar, od, hp, diff
                    ) VALUES (
                        ?, 'osu!', ?, ?, ?, ?, ?, ?, ?,
                        ?, NOW(), ?, ?, 0, 0, 0,
                        ?, ?, ?, ?, ?, ?, ?
                    ) ON DUPLICATE KEY UPDATE md5 = VALUES(md5), set_id = VALUES(set_id), status = VALUES(status)
                    """;
            try (Connection conn = db.getConnection();
                 PreparedStatement stmt = conn.prepareStatement(insertMap)) {
                stmt.setInt(1, bId);
                stmt.setLong(2, setId);
                stmt.setInt(3, status);
                stmt.setString(4, fileMd5);
                stmt.setString(5, artist);
                stmt.setString(6, title);
                stmt.setString(7, version);
                stmt.setString(8, creator);
                stmt.setString(9, filename);
                stmt.setInt(10, totalLength);
                stmt.setInt(11, maxCombo);
                stmt.setInt(12, mode);
                stmt.setFloat(13, bpm);
                stmt.setFloat(14, cs);
                stmt.setFloat(15, ar);
                stmt.setFloat(16, od);
                stmt.setFloat(17, hp);
                stmt.setFloat(18, diff);
                stmt.executeUpdate();
            }

            BeatmapRecord bm = new BeatmapRecord();
            bm.id = bId;
            bm.setId = (int) setId;
            bm.status = status;
            bm.md5 = fileMd5;
            bm.artist = artist;
            bm.title = title;
            bm.version = version;
            bm.creator = creator;
            bm.totalLength = totalLength;
            bm.maxCombo = maxCombo;
            bm.mode = mode;
            bm.bpm = bpm;
            bm.cs = cs;
            bm.od = od;
            bm.ar = ar;
            bm.hp = hp;
            bm.diff = diff;

            beatmapIdCache.put(bm.id, bm);
            if (bm.md5 != null) beatmapMd5Cache.put(bm.md5, bm);
            return bm;
        } catch (Exception e) {
            logger.warn("Failed to parse and save beatmap JSON: {}", e.getMessage());
            return null;
        }
    }

    private BeatmapRecord mapBeatmapRecord(ResultSet rs) throws SQLException {
        BeatmapRecord bm = new BeatmapRecord();
        bm.id = rs.getInt("id");
        bm.setId = rs.getInt("set_id");
        bm.status = rs.getInt("status");
        bm.md5 = rs.getString("md5");
        bm.artist = rs.getString("artist");
        bm.title = rs.getString("title");
        bm.version = rs.getString("version");
        bm.creator = rs.getString("creator");
        bm.totalLength = rs.getInt("total_length");
        bm.maxCombo = rs.getInt("max_combo");
        bm.mode = rs.getInt("mode");
        bm.bpm = rs.getFloat("bpm");
        bm.cs = rs.getFloat("cs");
        bm.ar = rs.getFloat("ar");
        bm.od = rs.getFloat("od");
        bm.hp = rs.getFloat("hp");
        bm.diff = rs.getFloat("diff");
        return bm;
    }
}
