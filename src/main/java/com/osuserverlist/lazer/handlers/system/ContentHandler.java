package com.osuserverlist.lazer.handlers.system;

import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.RateLimiter;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.*;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.Year;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Platform content (comments live in lazer_comments: bancho.jar's own `comments` table is the stable in-game one): news (/news), changelog (/changelog), wiki (/wiki/{locale}/{path}) and comments (/comments).
 * Reading is public; writing news/changelog/wiki is staff-only, comments need a player who is neither restricted nor silenced.
 */
public class ContentHandler {
    private static final Logger logger = LoggerFactory.getLogger(ContentHandler.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** What can be commented on, and a query that finds it. A beatmap set need not be in our database. */
    private static final Map<String, String> COMMENTABLE = Map.of(
            "beatmapset", "SELECT 1 FROM DUAL WHERE ? > 0",
            "build", "SELECT 1 FROM changelog_builds WHERE id = ?",
            "news_post", "SELECT 1 FROM news_posts WHERE id = ?",
            "score", "SELECT 1 FROM scores WHERE id = ?");
    private static final Pattern NOT_IN_PATH = Pattern.compile("[\\p{Cntrl}?#%\\\\<>\"]");
    /** An id in a request, short enough for a long. */
    private static final String ID = "\\d{1,18}";
    private static final int MAX_COMMENT_LENGTH = 10000;
    private static final int COMMENTS_PER_PAGE = 50;
    /** For everything that becomes a part of an address: news slugs, changelog streams and versions. */
    private static final Pattern PATH_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]*");

    private final AuthService authService;
    private final DatabaseManager db;
    private final ServerConfig config;
    /** Comments per player; it only counts what was posted. */
    private final RateLimiter posted = new RateLimiter(5, 60_000);
    private volatile com.osuserverlist.lazer.handlers.chat.NotificationsHandler notificationsHandler;

    public ContentHandler(AuthService authService, DatabaseManager db, ServerConfig config) {
        this.authService = authService;
        this.db = db;
        this.config = config;
        createTables();
    }

    public void setNotificationsHandler(com.osuserverlist.lazer.handlers.chat.NotificationsHandler handler) {
        this.notificationsHandler = handler;
    }

    private void createTables() {
        String[] ddl = {
                "CREATE TABLE IF NOT EXISTS news_posts (id INT AUTO_INCREMENT PRIMARY KEY, slug VARCHAR(190) NOT NULL UNIQUE, "
                        + "title VARCHAR(255) NOT NULL, author VARCHAR(64) NOT NULL DEFAULT '', preview TEXT NULL, content MEDIUMTEXT NULL, "
                        + "first_image VARCHAR(512) NULL, published_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS changelog_builds (id INT AUTO_INCREMENT PRIMARY KEY, version VARCHAR(64) NOT NULL, "
                        + "stream VARCHAR(64) NOT NULL DEFAULT 'stable', entries MEDIUMTEXT NULL, "
                        + "created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP) DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS wiki_pages (locale VARCHAR(8) NOT NULL, path VARCHAR(190) NOT NULL, title VARCHAR(255) NOT NULL, "
                        + "markdown MEDIUMTEXT NOT NULL, updated_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP, "
                        + "PRIMARY KEY (locale, path)) DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS lazer_comments (id BIGINT AUTO_INCREMENT PRIMARY KEY, parent_id BIGINT NULL, user_id INT NOT NULL, "
                        + "commentable_type VARCHAR(32) NOT NULL, commentable_id BIGINT NOT NULL, message TEXT NOT NULL, "
                        + "pinned TINYINT(1) NOT NULL DEFAULT 0, created_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP, "
                        + "edited_at TIMESTAMP NULL, deleted_at TIMESTAMP NULL, INDEX idx_comment_target (commentable_type, commentable_id), "
                        + "INDEX idx_comment_parent (parent_id)) DEFAULT CHARSET=utf8mb4",
                "CREATE TABLE IF NOT EXISTS lazer_comment_votes (comment_id BIGINT NOT NULL, user_id INT NOT NULL, "
                        + "PRIMARY KEY (comment_id, user_id)) DEFAULT CHARSET=utf8mb4"
        };
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            for (String sql : ddl) st.executeUpdate(sql);
        } catch (SQLException e) {
            logger.warn("Could not create content tables: {}", e.getMessage());
        }
    }

    // ---- helpers ----

    private static String iso(Timestamp ts) {
        return ts == null ? null : DateTimeFormatter.ISO_INSTANT.format(ts.toInstant());
    }

    private static int intParam(Context ctx, String name, int def, int max) {
        try {
            String v = ctx.queryParam(name);
            if (v != null) return Math.max(1, Math.min(Integer.parseInt(v), max));
        } catch (NumberFormatException ignored) {}
        return def;
    }

    private JsonNode body(Context ctx) {
        try {
            return MAPPER.readTree(ctx.body());
        } catch (Exception e) {
            return MAPPER.createObjectNode();
        }
    }

    // ---- news ----

    private Map<String, Object> newsRow(ResultSet rs, boolean full) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getInt("id"));
        m.put("author", rs.getString("author"));
        m.put("edit_url", null);
        m.put("first_image", rs.getString("first_image"));
        m.put("published_at", iso(rs.getTimestamp("published_at")));
        m.put("updated_at", iso(rs.getTimestamp("published_at")));
        m.put("slug", rs.getString("slug"));
        m.put("title", rs.getString("title"));
        m.put("preview", rs.getString("preview"));
        if (full) m.put("content", rs.getString("content"));
        return m;
    }

    private List<Map<String, Object>> newsRows(Connection conn, String rest, Object... args) throws SQLException {
        List<Map<String, Object>> posts = new ArrayList<>();
        try (PreparedStatement st = conn.prepareStatement("SELECT * FROM news_posts " + rest)) {
            for (int i = 0; i < args.length; i++) st.setObject(i + 1, args[i]);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) posts.add(newsRow(rs, false));
            }
        }
        return posts;
    }

    /** GET /news?year=&page=&limit= -- the game asks for the next page with cursor[page] */
    public void handleNewsList(@NotNull Context ctx) {
        int limit = intParam(ctx, "limit", 12, 50);
        int page = intParam(ctx, "page", intParam(ctx, "cursor[page]", 1, 1_000_000), 1_000_000);
        int year = intParam(ctx, "year", 0, 9999);

        List<Integer> years = new ArrayList<>();
        int total = 0;
        List<Map<String, Object>> posts;
        List<Map<String, Object>> sidebarPosts;
        int sidebarYear;
        try (Connection conn = db.getConnection()) {
            try (PreparedStatement st = conn.prepareStatement("SELECT YEAR(published_at), COUNT(*) FROM news_posts GROUP BY 1 ORDER BY 1 DESC");
                 ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    years.add(rs.getInt(1));
                    if (year == 0 || year == rs.getInt(1)) total += rs.getInt(2);
                }
            }
            posts = newsRows(conn, "WHERE ? = 0 OR YEAR(published_at) = ? ORDER BY published_at DESC, id DESC LIMIT ? OFFSET ?",
                    year, year, limit, (page - 1L) * limit);
            sidebarYear = year > 0 ? year : years.isEmpty() ? Year.now(ZoneOffset.UTC).getValue() : years.getFirst();
            sidebarPosts = newsRows(conn, "WHERE YEAR(published_at) = ? ORDER BY published_at DESC, id DESC", sidebarYear);
        } catch (SQLException e) {
            logger.error("News list failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
            return;
        }

        Map<String, Object> sidebar = new LinkedHashMap<>();
        sidebar.put("current_year", sidebarYear);
        sidebar.put("news_posts", sidebarPosts);
        sidebar.put("years", years);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("news_posts", posts);
        out.put("news_sidebar", sidebar);
        out.put("search", Map.of("limit", limit, "sort", "published_desc"));
        out.put("cursor", (long) page * limit < total ? Map.of("page", page + 1) : null);
        out.put("cursor_string", null);
        out.put("total", total);
        ctx.json(out);
    }

    /** GET /news/{news} -- by slug or numeric id */
    public void handleNewsGet(@NotNull Context ctx) {
        String key = ctx.pathParam("news");
        boolean byId = key.matches("\\d{1,9}") && !"slug".equalsIgnoreCase(ctx.queryParam("key"));
        String sql = "SELECT * FROM news_posts WHERE " + (byId ? "id = ?" : "slug = ?") + " LIMIT 1";
        try (Connection conn = db.getConnection()) {
            Map<String, Object> post;
            try (PreparedStatement st = conn.prepareStatement(sql)) {
                if (byId) st.setInt(1, Integer.parseInt(key)); else st.setString(1, key);
                try (ResultSet rs = st.executeQuery()) {
                    if (!rs.next()) {
                        ctx.status(404).json(Map.of("error", "News post not found"));
                        return;
                    }
                    post = newsRow(rs, true);
                }
            }
            Map<String, Object> navigation = new LinkedHashMap<>();
            String here = " (SELECT published_at, id FROM news_posts WHERE id = ?) ORDER BY published_at ";
            navigation.put("newer", newsRows(conn, "WHERE (published_at, id) >" + here + "ASC, id ASC LIMIT 1", post.get("id"))
                    .stream().findFirst().orElse(null));
            navigation.put("older", newsRows(conn, "WHERE (published_at, id) <" + here + "DESC, id DESC LIMIT 1", post.get("id"))
                    .stream().findFirst().orElse(null));
            post.put("navigation", navigation);
            ctx.json(post);
        } catch (SQLException e) {
            logger.error("News get failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** The time in a request body, or null when it is not a time between 1970 and now. */
    static Timestamp pastTime(String value) {
        try {
            Instant at = OffsetDateTime.parse(value).toInstant();
            // Five minutes for clocks that do not agree.
            return at.isAfter(Instant.EPOCH) && at.isBefore(Instant.now().plusSeconds(300)) ? Timestamp.from(at) : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static boolean isPathName(String value, int maxLength) {
        return value.length() <= maxLength && PATH_NAME.matcher(value).matches();
    }

    /** PUT /news (staff): {slug,title,author,preview,content,first_image,published_at?}; without published_at a new post is from now and an old one keeps its time. */
    public void handleNewsPut(@NotNull Context ctx) {
        User staff = authService.requireStaff(ctx);
        if (staff == null) return;
        JsonNode b = body(ctx);
        String slug = b.path("slug").asText("");
        String title = b.path("title").asText("");
        String author = b.path("author").asText(staff.name);
        String image = b.hasNonNull("first_image") ? b.get("first_image").asText() : null;
        if (slug.isBlank() || title.isBlank()) {
            ctx.status(422).json(Map.of("error", "slug and title are required"));
            return;
        }
        // Digits alone would be read as an id.
        if (!isPathName(slug, 190) || slug.matches("\\d+")) {
            ctx.status(422).json(Map.of("error", "slug may only contain letters, digits, dots, - and _, and not only digits"));
            return;
        }
        if (title.length() > 255 || author.length() > 64 || (image != null && image.length() > 512)) {
            ctx.status(422).json(Map.of("error", "title, author or first_image is too long"));
            return;
        }
        Timestamp publishedAt = null;
        if (b.hasNonNull("published_at")) {
            publishedAt = pastTime(b.get("published_at").asText());
            if (publishedAt == null) {
                ctx.status(422).json(Map.of("error", "published_at must be a time in the past, like 2026-12-26T18:00:00Z"));
                return;
            }
        }
        String sql = "INSERT INTO news_posts (slug, title, author, preview, content, first_image, published_at) VALUES (?,?,?,?,?,?,COALESCE(?, NOW())) "
                + "ON DUPLICATE KEY UPDATE title = VALUES(title), author = VALUES(author), preview = VALUES(preview), "
                + "content = VALUES(content), first_image = VALUES(first_image), published_at = COALESCE(?, published_at)";
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
            st.setString(1, slug);
            st.setString(2, title);
            st.setString(3, author);
            st.setString(4, b.path("preview").asText(""));
            st.setString(5, b.path("content").asText(""));
            st.setString(6, image);
            st.setTimestamp(7, publishedAt);
            st.setTimestamp(8, publishedAt);
            st.executeUpdate();
            ctx.json(Map.of("slug", slug));
        } catch (SQLException e) {
            logger.error("News save failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** Runs a DELETE for staff and answers 404 when it found nothing. */
    /** Deletes from {@code table} together with everything written under it. */
    private static String deleteWithComments(String table, String type, String where) {
        return "DELETE t, c, v FROM " + table + " t"
                + " LEFT JOIN lazer_comments c ON c.commentable_type = '" + type + "' AND c.commentable_id = t.id"
                + " LEFT JOIN lazer_comment_votes v ON v.comment_id = c.id WHERE " + where;
    }

    private void delete(Context ctx, String what, String sql, String... args) {
        if (authService.requireStaff(ctx) == null) return;
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) st.setString(i + 1, args[i]);
            if (st.executeUpdate() == 0) {
                ctx.status(404).json(Map.of("error", what + " not found"));
                return;
            }
            ctx.json(Map.of("removed", true));
        } catch (SQLException e) {
            logger.error("{} delete failed: {}", what, e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** DELETE /news/{slug} (staff) */
    public void handleNewsDelete(@NotNull Context ctx) {
        delete(ctx, "News post", deleteWithComments("news_posts", "news_post", "t.slug = ?"), ctx.pathParam("news"));
    }

    // ---- changelog ----

    private Map<String, Object> buildRow(ResultSet rs) throws SQLException {
        String stream = rs.getString("stream");
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("id", rs.getInt("id"));
        m.put("version", rs.getString("version"));
        m.put("display_version", rs.getString("version"));
        m.put("users", 0);
        m.put("created_at", iso(rs.getTimestamp("created_at")));
        m.put("update_stream", streamOf(stream));
        List<Object> entries = new ArrayList<>();
        try {
            String raw = rs.getString("entries");
            if (raw != null && !raw.isBlank()) entries = MAPPER.readValue(raw, List.class);
        } catch (Exception ignored) {}
        m.put("changelog_entries", entries);
        return m;
    }

    private static Map<String, Object> streamOf(String name) {
        return Map.of("id", Math.abs(name.hashCode()), "name", name, "display_name", name, "is_featured", true);
    }

    /** GET /changelog?stream=&limit= -- the streams are always all of them, each with its newest build */
    public void handleChangelogList(@NotNull Context ctx) {
        int limit = intParam(ctx, "limit", 21, 100);
        String stream = ctx.queryParam("stream") == null ? "" : ctx.queryParam("stream");
        List<Map<String, Object>> builds = new ArrayList<>();
        List<Map<String, Object>> streams = new ArrayList<>();
        String newest = "SELECT * FROM (SELECT b.*, ROW_NUMBER() OVER (PARTITION BY stream ORDER BY created_at DESC, id DESC) AS place "
                + "FROM changelog_builds b) t WHERE place = 1 ORDER BY created_at DESC, id DESC";
        try (Connection conn = db.getConnection()) {
            try (PreparedStatement st = conn.prepareStatement(
                    "SELECT * FROM changelog_builds WHERE ? = '' OR stream = ? ORDER BY created_at DESC, id DESC LIMIT ?")) {
                st.setString(1, stream);
                st.setString(2, stream);
                st.setInt(3, limit);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) builds.add(buildRow(rs));
                }
            }
            try (PreparedStatement st = conn.prepareStatement(newest); ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    // The game reads latest_build of every stream without checking that it is there.
                    Map<String, Object> row = new LinkedHashMap<>(streamOf(rs.getString("stream")));
                    row.put("latest_build", buildRow(rs));
                    streams.add(row);
                }
            }
        } catch (SQLException e) {
            logger.error("Changelog failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
            return;
        }
        ctx.json(Map.of("builds", builds, "streams", streams, "search", Map.of("limit", limit, "stream", stream)));
    }

    /** GET /changelog/{stream}/{version} */
    public void handleChangelogBuild(@NotNull Context ctx) {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT * FROM changelog_builds WHERE stream = ? AND version = ? LIMIT 1")) {
            st.setString(1, ctx.pathParam("stream"));
            st.setString(2, ctx.pathParam("version"));
            try (ResultSet rs = st.executeQuery()) {
                if (!rs.next()) {
                    ctx.status(404).json(Map.of("error", "Build not found"));
                    return;
                }
                ctx.json(buildRow(rs));
            }
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** The entries as they are stored, or null when they are not a list the game can read. */
    static List<Map<String, Object>> changelogEntries(JsonNode raw) {
        List<Map<String, Object>> entries = new ArrayList<>();
        if (raw.isMissingNode() || raw.isNull()) return entries;
        if (!raw.isArray()) return null;
        for (JsonNode node : raw) {
            if (!node.isObject() || node.path("title").asText("").isBlank()) return null;
            Map<String, Object> entry = MAPPER.convertValue(node, new TypeReference<LinkedHashMap<String, Object>>() {});
            if (!Set.of("add", "fix", "misc").contains(String.valueOf(entry.computeIfAbsent("type", k -> "misc")))) return null;
            entries.add(entry);
        }
        return entries;
    }

    /** PUT /changelog (staff): {version, stream, entries:[{title,type,category,major}]}; replaces the entries of a build that exists */
    public void handleChangelogPut(@NotNull Context ctx) {
        if (authService.requireStaff(ctx) == null) return;
        JsonNode b = body(ctx);
        String version = b.path("version").asText("");
        String stream = b.path("stream").asText("stable");
        List<Map<String, Object>> entries = changelogEntries(b.path("entries"));
        if (!isPathName(version, 64) || !isPathName(stream, 64)) {
            ctx.status(422).json(Map.of("error", "version and stream may only contain letters, digits, dots, +, - and _"));
            return;
        }
        if (entries == null) {
            ctx.status(422).json(Map.of("error", "every entry needs a title, and a type of add, fix or misc"));
            return;
        }
        try (Connection conn = db.getConnection()) {
            String json = MAPPER.writeValueAsString(entries);
            for (String sql : List.of("UPDATE changelog_builds SET entries = ? WHERE stream = ? AND version = ?",
                    "INSERT INTO changelog_builds (entries, stream, version) VALUES (?,?,?)")) {
                try (PreparedStatement st = conn.prepareStatement(sql)) {
                    st.setString(1, json);
                    st.setString(2, stream);
                    st.setString(3, version);
                    if (st.executeUpdate() > 0) break;
                }
            }
            ctx.json(Map.of("version", version, "stream", stream));
        } catch (Exception e) {
            logger.error("Changelog save failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** DELETE /changelog/{stream}/{version} (staff) */
    public void handleChangelogDelete(@NotNull Context ctx) {
        delete(ctx, "Build", deleteWithComments("changelog_builds", "build", "t.stream = ? AND t.version = ?"), ctx.pathParam("stream"), ctx.pathParam("version"));
    }

    // ---- wiki ----

    /** GET /wiki/{locale} -- every page a reader of that language gets: English fills in for what is not translated */
    public void handleWikiList(@NotNull Context ctx) {
        Map<String, Map<String, Object>> pages = new LinkedHashMap<>();
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT locale, path, title, updated_at FROM wiki_pages WHERE locale IN (?, 'en') "
                     + "ORDER BY path, locale = ? DESC")) {
            st.setString(1, ctx.pathParam("locale"));
            st.setString(2, ctx.pathParam("locale"));
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> page = new LinkedHashMap<>();
                    page.put("path", rs.getString("path"));
                    page.put("title", rs.getString("title"));
                    page.put("locale", rs.getString("locale"));
                    page.put("updated_at", iso(rs.getTimestamp("updated_at")));
                    pages.putIfAbsent(rs.getString("path").toLowerCase(Locale.ROOT), page);
                }
            }
        } catch (SQLException e) {
            logger.error("Wiki list failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
            return;
        }
        for (String path : BuiltInWiki.PATHS) {
            // Only the game can draw the panels of the main page.
            if (path.equals(BuiltInWiki.MAIN_PAGE) || pages.containsKey(path.toLowerCase(Locale.ROOT))) continue;
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("path", path);
            page.put("title", BuiltInWiki.find(path, db.getConfig()).title());
            page.put("locale", "en");
            page.put("updated_at", null);
            page.put("built_in", true);
            pages.put(path.toLowerCase(Locale.ROOT), page);
        }
        ctx.json(pages.values());
    }

    /** GET /wiki/{locale}/{path...} */
    public void handleWikiGet(@NotNull Context ctx) {
        String locale = ctx.pathParam("locale");
        String path = ctx.pathParam("path");
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT * FROM wiki_pages WHERE path = ? ORDER BY locale = ? DESC, locale = 'en' DESC LIMIT 1")) {
            st.setString(1, path);
            st.setString(2, locale);
            try (ResultSet rs = st.executeQuery()) {
                if (rs.next()) {
                    ctx.json(wikiPage("markdown_page", rs.getString("locale"), path, rs.getString("title"), rs.getString("markdown"), iso(rs.getTimestamp("updated_at"))));
                    return;
                }
                BuiltInWiki.Page page = BuiltInWiki.find(path, db.getConfig());
                if (page == null) {
                    ctx.status(404).json(Map.of("error", "Wiki page not found"));
                    return;
                }
                String layout = page.path().equals(BuiltInWiki.MAIN_PAGE) ? "main_page" : "markdown_page";
                ctx.json(wikiPage(layout, "en", page.path(), page.title(), page.markdown(), null));
            }
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    private static Map<String, Object> wikiPage(String layout, String locale, String path, String title, String markdown, String updatedAt) {
        Map<String, Object> page = new LinkedHashMap<>();
        page.put("available_locales", List.of(locale));
        page.put("layout", layout);
        page.put("locale", locale);
        page.put("markdown", markdown);
        page.put("path", path);
        page.put("subtitle", path.contains("/") ? path.substring(0, path.lastIndexOf('/')).replace('_', ' ') : null);
        page.put("tags", List.of());
        page.put("title", title);
        page.put("updated_at", updatedAt);
        return page;
    }

    /** Names separated by slashes, such as Rules/Multi_accounts, that survive being put into an address. */
    static boolean isWikiPath(String path) {
        if (path.length() > 190) return false;
        for (String part : path.split("/", -1)) {
            if (part.isBlank() || part.startsWith(".") || NOT_IN_PATH.matcher(part).find()) return false;
        }
        return true;
    }

    /** DELETE /wiki?locale=en&path= (staff) */
    public void handleWikiDelete(@NotNull Context ctx) {
        delete(ctx, "Wiki page", "DELETE FROM wiki_pages WHERE locale = ? AND path = ?",
                Objects.requireNonNullElse(ctx.queryParam("locale"), "en"), Objects.requireNonNullElse(ctx.queryParam("path"), ""));
    }

    /** PUT /wiki (staff): {locale, path, title, markdown} */
    public void handleWikiPut(@NotNull Context ctx) {
        if (authService.requireStaff(ctx) == null) return;
        JsonNode b = body(ctx);
        String locale = b.path("locale").asText("en");
        String path = b.path("path").asText("");
        String title = b.path("title").asText(path);
        if (path.isBlank() || !b.hasNonNull("markdown")) {
            ctx.status(422).json(Map.of("error", "path and markdown are required"));
            return;
        }
        if (!isWikiPath(path) || !locale.matches("[A-Za-z]{2}(-[A-Za-z]{2,5})?") || title.length() > 255) {
            ctx.status(422).json(Map.of("error", "path, locale or title is not valid"));
            return;
        }
        String sql = "INSERT INTO wiki_pages (locale, path, title, markdown) VALUES (?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE title = VALUES(title), markdown = VALUES(markdown)";
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
            st.setString(1, locale);
            st.setString(2, path);
            st.setString(3, title);
            st.setString(4, b.get("markdown").asText());
            st.executeUpdate();
            ctx.json(Map.of("path", path));
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    // ---- comments ----

    private Map<String, Object> commentRow(ResultSet rs) throws SQLException {
        Map<String, Object> m = new LinkedHashMap<>();
        boolean deleted = rs.getTimestamp("deleted_at") != null;
        m.put("id", rs.getLong("id"));
        m.put("parent_id", rs.getObject("parent_id"));
        m.put("user_id", rs.getInt("user_id"));
        m.put("pinned", rs.getBoolean("pinned"));
        m.put("replies_count", rs.getInt("replies_count"));
        m.put("votes_count", rs.getInt("votes_count"));
        m.put("commentable_type", rs.getString("commentable_type"));
        m.put("commentable_id", rs.getLong("commentable_id"));
        m.put("legacy_name", null);
        m.put("created_at", iso(rs.getTimestamp("created_at")));
        m.put("updated_at", iso(rs.getTimestamp("edited_at") != null ? rs.getTimestamp("edited_at") : rs.getTimestamp("created_at")));
        m.put("deleted_at", iso(rs.getTimestamp("deleted_at")));
        m.put("edited_at", iso(rs.getTimestamp("edited_at")));
        m.put("edited_by_id", null);
        m.put("message", deleted ? null : rs.getString("message"));
        m.put("message_html", deleted ? null : "<p>" + escapeHtml(rs.getString("message")) + "</p>");
        return m;
    }

    private static String escapeHtml(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>");
    }

    private static final int MAX_PINNED = 5;

    /** Comments of restricted players are not shown, and neither are they counted. */
    private static final String PUBLIC_AUTHOR = " JOIN users a ON a.id = c.user_id AND (a.priv & 3) = 3 ";
    private static final String COMMENT_SELECT = "SELECT c.*, (SELECT COUNT(*) FROM lazer_comments r JOIN users ra ON ra.id = r.user_id AND (ra.priv & 3) = 3 "
            + "WHERE r.parent_id = c.id AND r.deleted_at IS NULL) AS replies_count, "
            + "(SELECT COUNT(*) FROM lazer_comment_votes v JOIN users va ON va.id = v.user_id AND (va.priv & 3) = 3 WHERE v.comment_id = c.id) AS votes_count "
            + "FROM lazer_comments c" + PUBLIC_AUTHOR;

    private Map<String, Object> bundle(Connection conn, long commentId, int viewerId) throws SQLException {
        return bundle(conn, "WHERE c.id = ?", List.of(commentId), viewerId, 1, 1, "new");
    }

    private Map<String, Object> bundle(Connection conn, String where, List<Object> args, int viewerId, int limit, int page, String sort) throws SQLException {
        String order = switch (sort) {
            case "old" -> "c.id ASC";
            case "top" -> "votes_count DESC, c.id DESC";
            default -> "c.id DESC";
        };
        List<Map<String, Object>> comments = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        Set<Integer> userIds = new LinkedHashSet<>();
        try (PreparedStatement st = conn.prepareStatement(COMMENT_SELECT + where + " ORDER BY " + order + " LIMIT ? OFFSET ?")) {
            int i = 1;
            for (Object a : args) st.setObject(i++, a);
            st.setInt(i++, limit + 1);
            st.setLong(i, (page - 1L) * limit);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    comments.add(commentRow(rs));
                    ids.add(rs.getLong("id"));
                    userIds.add(rs.getInt("user_id"));
                }
            }
        }
        boolean hasMore = comments.size() > limit;
        if (hasMore) {
            comments = comments.subList(0, limit);
            ids = ids.subList(0, limit);
        }
        List<Long> votes = new ArrayList<>();
        if (viewerId > 0 && !ids.isEmpty()) {
            String in = String.join(",", Collections.nCopies(ids.size(), "?"));
            try (PreparedStatement st = conn.prepareStatement("SELECT comment_id FROM lazer_comment_votes WHERE user_id = ? AND comment_id IN (" + in + ")")) {
                st.setInt(1, viewerId);
                for (int i = 0; i < ids.size(); i++) st.setLong(i + 2, ids.get(i));
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) votes.add(rs.getLong(1));
                }
            }
        }
        List<Map<String, Object>> users = db.users().findUsersByIds(conn, userIds).values().stream()
                .map(user -> UserResponseBuilder.formatCompactUser(user, config)).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("comments", comments);
        out.put("included_comments", List.of());
        out.put("pinned_comments", List.of());
        out.put("user_votes", votes);
        out.put("users", users);
        out.put("has_more", hasMore);
        out.put("has_more_id", null);
        out.put("cursor", hasMore ? Map.of("page", page + 1) : null);
        out.put("cursor_string", null);
        out.put("sort", sort);
        out.put("top_level_count", comments.size());
        out.put("total", comments.size());
        return out;
    }

    /** GET /comments?commentable_type=&commentable_id=&parent_id=&sort=new|old|top&page= */
    public void handleCommentsList(@NotNull Context ctx) {
        User viewer = authService.caller(ctx);
        String type = ctx.queryParam("commentable_type");
        String idStr = ctx.queryParam("commentable_id");
        String parent = ctx.queryParam("parent_id");
        String sort = ctx.queryParam("sort");
        if (sort == null || !Set.of("new", "old", "top").contains(sort)) sort = "new";
        if ((idStr != null && !idStr.matches(ID)) || (parent != null && !parent.matches(ID))) {
            ctx.status(422).json(Map.of("error", "Invalid commentable_id or parent_id"));
            return;
        }
        StringBuilder target = new StringBuilder("WHERE 1=1");
        List<Object> args = new ArrayList<>();
        if (type != null && !type.isBlank()) {
            target.append(" AND c.commentable_type = ?");
            args.add(type);
        }
        if (idStr != null) {
            target.append(" AND c.commentable_id = ?");
            args.add(Long.parseLong(idStr));
        }
        String level = " AND c.parent_id IS NULL";
        List<Object> levelArgs = new ArrayList<>(args);
        if (parent != null) {
            level = " AND c.parent_id = ?";
            levelArgs.add(Long.parseLong(parent));
        }
        try (Connection conn = db.getConnection()) {
            Map<String, Object> out = bundle(conn, target + level, levelArgs, viewer == null ? 0 : viewer.id, COMMENTS_PER_PAGE,
                    intParam(ctx, "page", 1, 1_000_000), sort);
            // The game takes the comments it has from top_level_count to know how many more there are, deleted ones included.
            try (PreparedStatement st = conn.prepareStatement(
                    "SELECT COALESCE(SUM(c.deleted_at IS NULL), 0), COALESCE(SUM(c.parent_id IS NULL), 0) FROM lazer_comments c" + PUBLIC_AUTHOR + target)) {
                for (int i = 0; i < args.size(); i++) st.setObject(i + 1, args.get(i));
                try (ResultSet rs = st.executeQuery()) {
                    rs.next();
                    out.put("total", rs.getInt(1));
                    out.put("top_level_count", rs.getInt(2));
                }
            }
            // The game puts these on top and leaves out the second copy further down.
            if (parent == null && !args.isEmpty() && intParam(ctx, "page", 1, 1_000_000) == 1) {
                Map<String, Object> pinned = bundle(conn, target + level + " AND c.pinned = 1 AND c.deleted_at IS NULL", levelArgs,
                        viewer == null ? 0 : viewer.id, MAX_PINNED, 1, "new");
                out.put("pinned_comments", pinned.get("comments"));
                for (String list : List.of("users", "user_votes")) {
                    Set<Object> both = new LinkedHashSet<>((List<?>) out.get(list));
                    both.addAll((List<?>) pinned.get(list));
                    out.put(list, new ArrayList<>(both));
                }
            }
            ctx.json(out);
        } catch (SQLException e) {
            logger.error("Comments list failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    private String field(Context ctx, JsonNode json, String name) {
        String v = ctx.formParam("comment[" + name + "]");
        if (v == null) v = ctx.queryParam("comment[" + name + "]");
        if (v == null && json.path("comment").has(name)) v = json.path("comment").get(name).asText();
        if (v == null && json.has(name)) v = json.get(name).asText();
        return v;
    }

    /** POST /comments */
    public void handleCommentPost(@NotNull Context ctx) {
        User user = authService.requireSpeaker(ctx);
        if (user == null) return;
        JsonNode json = ctx.contentType() != null && ctx.contentType().contains("json") ? body(ctx) : MAPPER.createObjectNode();
        String type = field(ctx, json, "commentable_type");
        String idStr = field(ctx, json, "commentable_id");
        String message = field(ctx, json, "message");
        String parentStr = field(ctx, json, "parent_id");
        boolean isReply = parentStr != null && !parentStr.isBlank();
        if (type == null || !COMMENTABLE.containsKey(type) || idStr == null || !idStr.matches(ID) || (isReply && !parentStr.matches(ID))
                || message == null || message.isBlank() || message.length() > MAX_COMMENT_LENGTH) {
            ctx.status(422).json(Map.of("error", "Invalid comment"));
            return;
        }
        String limitKey = "user:" + user.id;
        if (posted.isBlocked(limitKey)) {
            ctx.status(429).json(Map.of("error", "You are commenting too fast, wait a minute"));
            return;
        }
        int parentAuthorId = -1;
        long newId;
        Map<String, Object> response;
        try (Connection conn = db.getConnection()) {
            if (!exists(conn, COMMENTABLE.get(type), Long.parseLong(idStr))) {
                ctx.status(404).json(Map.of("error", "There is nothing here to comment on"));
                return;
            }
            if (isReply) {
                try (PreparedStatement pst = conn.prepareStatement(
                        "SELECT user_id FROM lazer_comments WHERE id = ? AND commentable_type = ? AND commentable_id = ? AND deleted_at IS NULL")) {
                    pst.setLong(1, Long.parseLong(parentStr));
                    pst.setString(2, type);
                    pst.setLong(3, Long.parseLong(idStr));
                    try (ResultSet prs = pst.executeQuery()) {
                        if (!prs.next()) {
                            ctx.status(404).json(Map.of("error", "The comment you reply to is gone"));
                            return;
                        }
                        parentAuthorId = prs.getInt(1);
                    }
                }
            }
            posted.recordFailure(limitKey);
            try (PreparedStatement st = conn.prepareStatement(
                    "INSERT INTO lazer_comments (parent_id, user_id, commentable_type, commentable_id, message) VALUES (?,?,?,?,?)",
                    Statement.RETURN_GENERATED_KEYS)) {
                if (isReply) st.setLong(1, Long.parseLong(parentStr)); else st.setNull(1, Types.BIGINT);
                st.setInt(2, user.id);
                st.setString(3, type);
                st.setLong(4, Long.parseLong(idStr));
                st.setString(5, message.trim());
                st.executeUpdate();
                try (ResultSet keys = st.getGeneratedKeys()) {
                    keys.next();
                    newId = keys.getLong(1);
                }
            }
            response = bundle(conn, newId, user.id);
        } catch (SQLException e) {
            logger.error("Comment post failed: {}", e.getMessage());
            ctx.status(500).json(Map.of("error", "Database error"));
            return;
        }
        // Push notification outside the open DB connection block (no nested HikariCP connections).
        var nh = this.notificationsHandler;
        if (nh != null && isReply && parentAuthorId > 0 && parentAuthorId != user.id) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("comment_id", newId);
            details.put("parent_id", Long.parseLong(parentStr));
            details.put("user_id", user.id);
            details.put("username", user.name);
            details.put("commentable_type", type);
            details.put("commentable_id", Long.parseLong(idStr));
            String trimmed = message.trim();
            details.put("message", trimmed.length() > 140 ? trimmed.substring(0, 140) : trimmed);
            nh.createAndPush(parentAuthorId, "comment_reply", "comment", details);
        }
        ctx.json(response);
    }

    private static boolean exists(Connection conn, String sql, Object... args) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) st.setObject(i + 1, args[i]);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next();
            }
        }
    }

    private long commentId(Context ctx) {
        try {
            return Long.parseLong(ctx.pathParam("comment"));
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** GET /comments/{comment} */
    public void handleCommentGet(@NotNull Context ctx) {
        User viewer = authService.caller(ctx);
        try (Connection conn = db.getConnection()) {
            Map<String, Object> b = bundle(conn, commentId(ctx), viewer == null ? 0 : viewer.id);
            if (((List<?>) b.get("comments")).isEmpty()) {
                ctx.status(404).json(Map.of("error", "Comment not found"));
                return;
            }
            ctx.json(b);
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    private boolean ownsOrStaff(Connection conn, User user, long commentId) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT user_id FROM lazer_comments WHERE id = ? AND deleted_at IS NULL")) {
            st.setLong(1, commentId);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() && (rs.getInt(1) == user.id || (user.privileges & AuthService.STAFF_MASK) != 0);
            }
        }
    }

    /** PUT /comments/{comment} (edit own comment) */
    public void handleCommentEdit(@NotNull Context ctx) {
        User user = authService.requireSpeaker(ctx);
        if (user == null) return;
        long id = commentId(ctx);
        JsonNode json = ctx.contentType() != null && ctx.contentType().contains("json") ? body(ctx) : MAPPER.createObjectNode();
        String message = field(ctx, json, "message");
        if (message == null || message.isBlank() || message.length() > MAX_COMMENT_LENGTH) {
            ctx.status(422).json(Map.of("error", "Invalid message"));
            return;
        }
        try (Connection conn = db.getConnection()) {
            if (!ownsOrStaff(conn, user, id)) {
                ctx.status(404).json(Map.of("error", "Comment not found"));
                return;
            }
            try (PreparedStatement st = conn.prepareStatement("UPDATE lazer_comments SET message = ?, edited_at = NOW() WHERE id = ?")) {
                st.setString(1, message.trim());
                st.setLong(2, id);
                st.executeUpdate();
            }
            ctx.json(bundle(conn, id, user.id));
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** DELETE /comments/{comment} (soft delete) */
    public void handleCommentDelete(@NotNull Context ctx) {
        User user = authService.requireSpeaker(ctx);
        if (user == null) return;
        long id = commentId(ctx);
        try (Connection conn = db.getConnection()) {
            if (!ownsOrStaff(conn, user, id)) {
                ctx.status(404).json(Map.of("error", "Comment not found"));
                return;
            }
            try (PreparedStatement st = conn.prepareStatement("UPDATE lazer_comments SET deleted_at = NOW() WHERE id = ?")) {
                st.setLong(1, id);
                st.executeUpdate();
            }
            ctx.json(bundle(conn, id, user.id));
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** POST /comments/{comment}/pin and DELETE (staff): puts it above the others */
    public void handleCommentPin(@NotNull Context ctx) {
        User user = authService.requireSpeaker(ctx);
        if (user == null) return;
        if ((user.privileges & AuthService.STAFF_MASK) == 0) {
            ctx.status(403).json(Map.of("error", "Only staff can pin a comment"));
            return;
        }
        boolean pin = "POST".equalsIgnoreCase(ctx.method().name());
        long id = commentId(ctx);
        try (Connection conn = db.getConnection()) {
            // Replies stay below what they answer.
            try (PreparedStatement st = conn.prepareStatement("UPDATE lazer_comments c JOIN (SELECT COUNT(*) AS n FROM lazer_comments o JOIN lazer_comments t "
                    + "ON t.id = ? AND o.commentable_type = t.commentable_type AND o.commentable_id = t.commentable_id WHERE o.pinned = 1) p "
                    + "SET c.pinned = ? WHERE c.id = ? AND c.parent_id IS NULL AND c.deleted_at IS NULL AND (? = 0 OR p.n < ?)")) {
                st.setLong(1, id);
                st.setBoolean(2, pin);
                st.setLong(3, id);
                st.setBoolean(4, pin);
                st.setInt(5, MAX_PINNED);
                if (st.executeUpdate() == 0) {
                    ctx.status(422).json(Map.of("error", "Only " + MAX_PINNED + " comments can be pinned, and no replies"));
                    return;
                }
            }
            ctx.json(bundle(conn, id, user.id));
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }

    /** POST /comments/{comment}/vote and DELETE (upvote / remove vote) */
    public void handleCommentVote(@NotNull Context ctx) {
        User user = authService.requireSpeaker(ctx);
        if (user == null) return;
        long id = commentId(ctx);
        boolean add = "POST".equalsIgnoreCase(ctx.method().name());
        try (Connection conn = db.getConnection()) {
            try (PreparedStatement st = conn.prepareStatement(add
                    ? "INSERT IGNORE INTO lazer_comment_votes (comment_id, user_id) SELECT id, ? FROM lazer_comments WHERE id = ? AND deleted_at IS NULL"
                    : "DELETE FROM lazer_comment_votes WHERE user_id = ? AND comment_id = ?")) {
                st.setInt(1, user.id);
                st.setLong(2, id);
                st.executeUpdate();
            }
            Map<String, Object> b = bundle(conn, id, user.id);
            if (((List<?>) b.get("comments")).isEmpty()) {
                ctx.status(404).json(Map.of("error", "Comment not found"));
                return;
            }
            ctx.json(b);
        } catch (SQLException e) {
            ctx.status(500).json(Map.of("error", "Database error"));
        }
    }
}
