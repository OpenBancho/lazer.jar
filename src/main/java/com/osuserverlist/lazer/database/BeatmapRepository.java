package com.osuserverlist.lazer.database;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.config.ServerConfig;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.osuserverlist.lazer.calculators.PerformanceCalculator;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.MapDetails;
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
import java.sql.Timestamp;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class BeatmapRepository {
    private static final Logger logger = LoggerFactory.getLogger(BeatmapRepository.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DatabaseManager db;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();

    private static final long CACHE_TTL_MS = 5L * 60 * 1000;
    /** osu! often needs two or three seconds. */
    private static final Duration API_TIMEOUT = Duration.ofSeconds(8);

    private record CacheEntry<T>(T value, long expiresAt) {
        boolean isExpired(long now) { return now >= expiresAt; }
    }

    private final Map<Integer, CacheEntry<BeatmapRecord>> beatmapIdCache = new ConcurrentHashMap<>();
    private final Map<String, CacheEntry<BeatmapRecord>> beatmapMd5Cache = new ConcurrentHashMap<>();
    private final Map<Integer, CacheEntry<List<BeatmapRecord>>> beatmapSetCache = new ConcurrentHashMap<>();
    /** Per set the details of its maps. */
    private final Map<Integer, CacheEntry<Map<Integer, MapDetails>>> detailsCache = new ConcurrentHashMap<>();
    /** Sets whose details somebody looked for, before all others. */
    private final Deque<Integer> wanted = new ConcurrentLinkedDeque<>();
    /** Sets that are being fetched right now: everybody who needs one waits for the same answer. */
    private final Map<Integer, CompletableFuture<Void>> fetching = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService detailsWorker;

    public BeatmapRepository(DatabaseManager db) {
        this.db = db;
    }

    void putCache(BeatmapRecord bm) {
        if (bm == null) return;
        long exp = System.currentTimeMillis() + CACHE_TTL_MS;
        if (bm.id > 0) beatmapIdCache.put(bm.id, new CacheEntry<>(bm, exp));
        if (bm.md5 != null && !bm.md5.isBlank()) beatmapMd5Cache.put(bm.md5, new CacheEntry<>(bm, exp));
    }

    void ensureDetailsTable() throws SQLException {
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS lazer_map_details (set_id INT NOT NULL PRIMARY KEY, data MEDIUMTEXT NOT NULL, "
                    + "fetched_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) DEFAULT CHARSET=utf8mb4");
        }
    }

    /** Asks osu! for the details of the maps that are here already, one set a second: osu! allows 60 questions a minute. */
    public void startFetchingDetails() {
        ServerConfig config = db.getConfig();
        if (config == null || config.osuApiKey == null || config.osuApiKey.isBlank()) return;
        detailsWorker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("map-details").factory());
        detailsWorker.scheduleWithFixedDelay(this::fetchNextDetails, 5_000, 1_100, TimeUnit.MILLISECONDS);
    }

    public void stopFetchingDetails() {
        if (detailsWorker != null) detailsWorker.shutdownNow();
    }

    private final Deque<Integer> older = new ArrayDeque<>();
    private long nextLook;

    private void fetchNextDetails() {
        try {
            Integer set = wanted.poll();
            if (set != null && loadDetails(set).isPresent()) return;
            if (set == null) {
                if (older.isEmpty() && System.currentTimeMillis() > nextLook) {
                    older.addAll(setsWithoutDetails());
                    nextLook = System.currentTimeMillis() + 10 * 60_000;
                }
                set = older.poll();
            }
            if (set != null) fetchAndSaveBeatmapSet(set);
        } catch (Exception e) {
            logger.warn("Could not fetch the details of a map: {}", e.getMessage());
        }
    }

    /** A map was updated after its details were fetched. Or it was ranked since then: that only shows in the status, and staff rank maps too, so it is looked up once a week. Until then the old details are shown. */
    private static final String OUTDATED = "EXISTS (SELECT 1 FROM maps newer WHERE newer.set_id = d.set_id AND (newer.last_update > d.fetched_at "
            + "OR (newer.status > 0 AND d.data NOT LIKE '%approved_date%' AND d.fetched_at < NOW() - INTERVAL 7 DAY)))";

    private List<Integer> setsWithoutDetails() throws SQLException {
        List<Integer> ids = new ArrayList<>();
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT m.set_id FROM maps m LEFT JOIN lazer_map_details d ON d.set_id = m.set_id "
                     + "LEFT JOIN bss_mapsets b ON b.set_id = m.set_id WHERE (d.set_id IS NULL OR " + OUTDATED + ") AND b.set_id IS NULL AND m.server = 'osu!' "
                     + "AND m.set_id > 0 GROUP BY m.set_id ORDER BY SUM(m.plays) DESC LIMIT 600")) {
            while (rs.next()) ids.add(rs.getInt(1));
        }
        return ids;
    }

    /** What is known about a map beyond its row, never null. What is missing is fetched meanwhile. */
    public MapDetails detailsOf(BeatmapRecord map) {
        if (map.setId <= 0) return MapDetails.UNKNOWN;
        CacheEntry<Map<Integer, MapDetails>> cached = detailsCache.get(map.setId);
        if (cached == null || cached.isExpired(System.currentTimeMillis())) {
            Optional<Map<Integer, MapDetails>> stored = loadDetails(map.setId);
            if (stored.isEmpty() && isSubmitted(map.setId)) stored = Optional.of(new ConcurrentHashMap<>());
            if (stored.isEmpty()) {
                if (!wanted.contains(map.setId) && wanted.size() < 500) wanted.add(map.setId);
                return MapDetails.UNKNOWN;
            }
            if (detailsCache.size() > 5_000) detailsCache.clear();
            cached = new CacheEntry<>(stored.get(), System.currentTimeMillis() + CACHE_TTL_MS);
            detailsCache.put(map.setId, cached);
        }
        return cached.value().computeIfAbsent(map.id, id -> {
            byte[] file = isSubmitted(map.setId) ? PerformanceCalculator.storedMap(id) : null;
            return file == null ? MapDetails.UNKNOWN : MapDetails.ofFile(new String(file, StandardCharsets.UTF_8));
        });
    }

    private Optional<Map<Integer, MapDetails>> loadDetails(int setId) {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT data FROM lazer_map_details WHERE set_id = ?")) {
            st.setInt(1, setId);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) return Optional.empty();
                Map<Integer, MapDetails> maps = new ConcurrentHashMap<>();
                for (JsonNode map : JSON.readTree(rs.getString(1))) maps.put(map.path("beatmap_id").asInt(), new MapDetails(map));
                return Optional.of(maps);
            }
        } catch (SQLException | IOException e) {
            logger.error("Could not read the details of set {}: {}", setId, e.getMessage());
            return Optional.empty();
        }
    }

    /** After a failure nobody waits for osu! again for a while. */
    private volatile long osuFailedAt;

    /** Fetches a set that somebody looks at, unless its details are here. Does nothing for one that players submitted here. */
    public void completeSet(int setId) {
        if (setId <= 0 || detailsCache.containsKey(setId) || System.currentTimeMillis() - osuFailedAt < 60_000
                || loadDetails(setId).isPresent() || isSubmitted(setId)) return;
        fetchAndSaveBeatmapSet(setId);
        beatmapSetCache.remove(setId);
    }

    /** Dates and creator of a set that players submitted here: submission_date, last_update and creator_id. Empty for others. */
    public Map<String, Object> submission(int setId) {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT creator_id, UNIX_TIMESTAMP(submission_date) AS submitted, UNIX_TIMESTAMP(last_update) AS updated"
                     + " FROM bss_mapsets WHERE set_id = ? AND active = 1")) {
            st.setInt(1, setId);
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) return Map.of();
                return Map.of("creator_id", rs.getInt(1), "submission_date", rs.getLong(2), "last_update", rs.getLong(3));
            }
        } catch (SQLException e) {
            logger.error("Error looking up submitted set {}: {}", setId, e.getMessage());
            return Map.of();
        }
    }

    /** How often a player played the maps of a set. */
    public Map<Integer, Integer> playCounts(int userId, int setId) {
        Map<Integer, Integer> counts = new HashMap<>();
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT m.id, COUNT(*) FROM scores s JOIN maps m ON m.md5 = s.map_md5 "
                     + "WHERE m.set_id = ? AND s.userid = ? GROUP BY m.id")) {
            st.setInt(1, setId);
            st.setInt(2, userId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) counts.put(rs.getInt(1), rs.getInt(2));
            }
        } catch (SQLException e) {
            logger.error("Error counting the plays of user {} on set {}: {}", userId, setId, e.getMessage());
        }
        return counts;
    }

    /** The tags a player voted for on the maps of a set. */
    public Map<Integer, List<Integer>> tagVotes(int userId, int setId) {
        Map<Integer, List<Integer>> votes = new HashMap<>();
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT v.beatmap_id, v.tag_id FROM beatmap_tag_votes v JOIN maps m ON m.id = v.beatmap_id "
                     + "WHERE m.set_id = ? AND v.user_id = ?")) {
            st.setInt(1, setId);
            st.setInt(2, userId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) votes.computeIfAbsent(rs.getInt(1), k -> new ArrayList<>()).add(rs.getInt(2));
            }
        } catch (SQLException e) {
            logger.error("Error reading the tag votes of user {} on set {}: {}", userId, setId, e.getMessage());
        }
        return votes;
    }

    /** Which of these sets a player played. @param grades only plays with one of these, empty for all */
    public Set<Integer> playedSets(int userId, List<String> grades) {
        return setsOf("SELECT DISTINCT m.set_id FROM scores s JOIN maps m ON m.md5 = s.map_md5 WHERE s.userid = ?"
                + (grades.isEmpty() ? "" : " AND s.grade IN (" + String.join(",", Collections.nCopies(grades.size(), "?")) + ")"), userId, grades);
    }

    /** Those of the sets that have a map with this text and one of these statuses. */
    public Set<Integer> matchingSets(Set<Integer> ids, String text, List<Integer> statuses) {
        if (ids.isEmpty() || statuses.isEmpty()) return Set.of();
        String numbers = String.join(",", ids.stream().map(String::valueOf).toList());
        List<String> words = new ArrayList<>();
        for (String word : text.split("\\s+")) if (!word.isBlank()) words.add("%" + word + "%");
        Set<Integer> found = new LinkedHashSet<>();
        String sql = "SELECT DISTINCT set_id FROM maps WHERE set_id IN (" + numbers + ") AND status IN ("
                + String.join(",", statuses.stream().map(String::valueOf).toList()) + ")"
                + " AND CONCAT_WS(' ', artist, title, creator, version) LIKE ?".repeat(words.size());
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
            for (int i = 0; i < words.size(); i++) st.setString(i + 1, words.get(i));
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) found.add(rs.getInt(1));
            }
        } catch (SQLException e) {
            logger.error("Error searching the sets of a player: {}", e.getMessage());
        }
        return found;
    }

    public Set<Integer> favouriteSets(int userId) {
        return setsOf("SELECT setid FROM favourites WHERE userid = ?", userId, List.of());
    }

    private Set<Integer> setsOf(String sql, int userId, List<String> more) {
        Set<Integer> ids = new LinkedHashSet<>();
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
            st.setInt(1, userId);
            for (int i = 0; i < more.size(); i++) st.setString(i + 2, more.get(i));
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) ids.add(rs.getInt(1));
            }
        } catch (SQLException e) {
            logger.error("Error reading the sets of user {}: {}", userId, e.getMessage());
        }
        return ids;
    }

    /** Invalidates cached beatmap and beatmapset entries (e.g. after a status change on bancho.jar). */
    public void invalidate(String md5, int setId) {
        if (md5 != null && !md5.isBlank()) {
            CacheEntry<BeatmapRecord> entry = beatmapMd5Cache.remove(md5);
            if (entry != null && entry.value() != null) {
                if (entry.value().id > 0) beatmapIdCache.remove(entry.value().id);
                if (entry.value().setId > 0) beatmapSetCache.remove(entry.value().setId);
            }
            beatmapIdCache.entrySet().removeIf(e -> e.getValue().value() != null && md5.equals(e.getValue().value().md5));
        }
        if (setId > 0) {
            detailsCache.remove(setId);
            CacheEntry<List<BeatmapRecord>> setEntry = beatmapSetCache.remove(setId);
            if (setEntry != null && setEntry.value() != null) {
                for (BeatmapRecord bm : setEntry.value()) {
                    if (bm.id > 0) beatmapIdCache.remove(bm.id);
                    if (bm.md5 != null) beatmapMd5Cache.remove(bm.md5);
                }
            }
            beatmapIdCache.entrySet().removeIf(e -> e.getValue().value() != null && e.getValue().value().setId == setId);
            beatmapMd5Cache.entrySet().removeIf(e -> e.getValue().value() != null && e.getValue().value().setId == setId);
        }
    }

    public BeatmapRecord findBeatmapById(int id) {
        if (id <= 0) return null;
        long now = System.currentTimeMillis();
        CacheEntry<BeatmapRecord> cached = beatmapIdCache.get(id);
        if (cached != null) {
            if (!cached.isExpired(now)) return cached.value();
            beatmapIdCache.remove(id, cached);
        }

        String sql = "SELECT * FROM maps WHERE id = ? LIMIT 1";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, id);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    putCache(bm);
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
        long now = System.currentTimeMillis();
        CacheEntry<BeatmapRecord> cached = beatmapMd5Cache.get(md5);
        if (cached != null) {
            if (!cached.isExpired(now)) return cached.value();
            beatmapMd5Cache.remove(md5, cached);
        }

        String sql = "SELECT * FROM maps WHERE md5 = ? LIMIT 1";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, md5);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    putCache(bm);
                    return bm;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmap by md5 {}: {}", md5, e.getMessage());
        }
        return fetchAndSaveBeatmap(0, md5);
    }

    public BeatmapRecord findBeatmapByFilename(String filename) {
        if (filename == null || filename.isBlank()) return null;
        String sql = "SELECT * FROM maps WHERE filename = ? LIMIT 1";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, filename.trim());
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    putCache(bm);
                    return bm;
                }
            }
        } catch (SQLException e) {
            logger.error("Error finding beatmap by filename {}: {}", filename, e.getMessage());
        }
        return null;
    }

    public List<BeatmapRecord> findBeatmapsBySetId(int setId) {
        if (setId <= 0) return Collections.emptyList();
        long now = System.currentTimeMillis();
        CacheEntry<List<BeatmapRecord>> cached = beatmapSetCache.get(setId);
        if (cached != null) {
            if (!cached.isExpired(now) && cached.value() != null && !cached.value().isEmpty()) {
                return cached.value();
            }
            beatmapSetCache.remove(setId, cached);
        }

        String sql = "SELECT * FROM maps WHERE set_id = ? ORDER BY diff ASC";
        List<BeatmapRecord> list = new ArrayList<>();
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, setId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    BeatmapRecord bm = mapBeatmapRecord(rs);
                    list.add(bm);
                    putCache(bm);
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
                        putCache(bm);
                    }
                }
            } catch (SQLException ignored) {}
        }
        if (!list.isEmpty()) {
            beatmapSetCache.put(setId, new CacheEntry<>(list, System.currentTimeMillis() + CACHE_TTL_MS));
        }
        return list;
    }

    public int countFavourites(int setId) {
        if (setId <= 0) return 0;
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM favourites WHERE setid = ?")) {
            stmt.setInt(1, setId);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) return rs.getInt(1);
            }
        } catch (SQLException e) {
            logger.debug("Error counting favourites for set {}: {}", setId, e.getMessage());
        }
        return 0;
    }

    public boolean hasFavourited(int userId, int setId) {
        if (userId <= 0 || setId <= 0) return false;
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT 1 FROM favourites WHERE userid = ? AND setid = ? LIMIT 1")) {
            stmt.setInt(1, userId);
            stmt.setInt(2, setId);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            logger.debug("Error checking favourite for user {} set {}: {}", userId, setId, e.getMessage());
        }
        return false;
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
                    .timeout(API_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                JsonNode arr = JSON.readTree(resp.body());
                if (arr.isArray() && arr.size() > 0) {
                    BeatmapRecord map = saveBeatmapJsonNode(arr.get(0));
                    // The other difficulties and the details follow.
                    if (map != null) wanted.addFirst(map.setId);
                    return map;
                }
            }
        } catch (Exception e) {
            logger.debug("Beatmap fetch timeout or unavailable (id={}, md5={}): {}", id, md5, e.getMessage());
        }
        return null;
    }

    /** Fetches a set with all its difficulties and details. Whoever asks for the same one meanwhile waits for this answer. */
    public void fetchAndSaveBeatmapSet(int setId) {
        CompletableFuture<Void> mine = new CompletableFuture<>();
        CompletableFuture<Void> running = fetching.putIfAbsent(setId, mine);
        if (running != null) {
            running.join();
            return;
        }
        try {
            fetchSet(setId);
        } finally {
            fetching.remove(setId);
            mine.complete(null);
        }
    }

    private void fetchSet(int setId) {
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
                    .timeout(API_TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() == 200 && resp.body() != null && !resp.body().isBlank()) {
                JsonNode arr = JSON.readTree(resp.body());
                if (arr.isArray()) {
                    ArrayNode details = JSON.createArrayNode();
                    Set<Integer> known = knownIds(setId);
                    for (JsonNode m : arr) {
                        // bancho.jar looks after the maps that are here: staff may have ranked one, or it may be out of date.
                        if (!known.contains(m.path("beatmap_id").asInt())) saveBeatmapJsonNode(m);
                        details.add(MapDetails.kept(m));
                    }
                    saveDetails(setId, details);
                }
            }
        } catch (Exception e) {
            osuFailedAt = System.currentTimeMillis();
            logger.debug("Beatmapset fetch timeout or unavailable (setId={}): {}", setId, e.getMessage());
        }
    }

    private Set<Integer> knownIds(int setId) throws SQLException {
        Set<Integer> ids = new HashSet<>();
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement("SELECT id FROM maps WHERE set_id = ?")) {
            st.setInt(1, setId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) ids.add(rs.getInt(1));
            }
        }
        return ids;
    }

    /** Also for a set osu! does not know (any more): an empty list, so that nobody asks again and again. */
    private void saveDetails(int setId, ArrayNode details) throws SQLException, IOException {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("REPLACE INTO lazer_map_details (set_id, data) VALUES (?, ?)")) {
            st.setInt(1, setId);
            st.setString(2, JSON.writeValueAsString(details));
            st.executeUpdate();
        }
        detailsCache.remove(setId);
    }

    /** The maps of a set that comes from osu!, empty for one players submitted here. */
    public List<Integer> findOfficialIds(int setId) {
        List<Integer> ids = new ArrayList<>();
        if (setId <= 0) return ids;
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT id FROM maps WHERE set_id = ? AND server = 'osu!'")) {
            stmt.setInt(1, setId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) ids.add(rs.getInt(1));
            }
        } catch (SQLException e) {
            logger.error("Error finding the maps of set {}: {}", setId, e.getMessage());
        }
        return ids;
    }

    /** Whether players submitted this set to this server. */
    public boolean isSubmitted(int setId) {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("SELECT 1 FROM bss_mapsets WHERE set_id = ? AND active = 1")) {
            stmt.setInt(1, setId);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            logger.error("Error looking up submitted set {}: {}", setId, e.getMessage());
            return false;
        }
    }

    /** The newest sets players submitted to this server. @param creatorId 0 for everybody's */
    public List<Integer> findSubmittedSetIds(String query, int mode, List<Integer> statuses, int creatorId) {
        List<Integer> ids = new ArrayList<>();
        if (statuses.isEmpty()) return ids;
        String sql = "SELECT m.set_id FROM maps m JOIN bss_mapsets s ON s.set_id = m.set_id AND s.active = 1"
                + " WHERE m.status IN (" + String.join(",", Collections.nCopies(statuses.size(), "?")) + ")"
                + " AND (? < 0 OR m.mode = ?) AND (? = 0 OR s.creator_id = ?)"
                + " AND CONCAT_WS(' ', m.artist, m.title, m.creator, m.version) LIKE ?"
                + " GROUP BY m.set_id ORDER BY MAX(m.last_update) DESC LIMIT 20";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            int p = 1;
            for (int status : statuses) stmt.setInt(p++, status);
            stmt.setInt(p++, mode);
            stmt.setInt(p++, mode);
            stmt.setInt(p++, creatorId);
            stmt.setInt(p++, creatorId);
            stmt.setString(p, "%" + (query == null ? "" : query.trim()) + "%");
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) ids.add(rs.getInt(1));
            }
        } catch (SQLException e) {
            logger.error("Error searching submitted beatmapsets: {}", e.getMessage());
        }
        return ids;
    }

    public List<Integer> findBeatmapsetIdsLocal(String query, int mode, List<Integer> statuses, int limit, int offset) {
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
        sql.append(" AND status IN (").append(statuses.isEmpty() ? "NULL" : String.join(",", Collections.nCopies(statuses.size(), "?"))).append(") ");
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
            for (int status : statuses) stmt.setInt(p++, status);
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

    public int countBeatmapsetsLocal(String query, int mode, List<Integer> statuses) {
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
        sql.append(" AND status IN (").append(statuses.isEmpty() ? "NULL" : String.join(",", Collections.nCopies(statuses.size(), "?"))).append(") ");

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
            for (int status : statuses) stmt.setInt(p++, status);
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

            putCache(bm);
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
        try { bm.plays = rs.getInt("plays"); } catch (SQLException ignored) {}
        try {
            Timestamp updated = rs.getTimestamp("last_update");
            if (updated != null) bm.lastUpdate = updated.getTime() / 1000;
        } catch (SQLException ignored) {}
        return bm;
    }
}
