package com.osuserverlist.lazer.config;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.github.cdimascio.dotenv.Dotenv;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class ServerConfig {
    public final int port;
    public final String level;
    public final String domain;
    /** The domain of the website and of bancho.jar, which keeps the pictures of players. Empty when everything runs on localhost. */
    public final String siteDomain;
    /** Until the staff panel sets one it is SERVER_NAME. */
    private final String defaultName;
    public final String serverVersion;

    /** Where .osr replays are kept; empty = next to a sibling bancho.jar, else ./data/replays */
    public final String replaysDir;

    /** Shared with bancho.jar like the replays; empty in .env = next to a sibling bancho.jar, else ./data/ss */
    public final Path screenshotsDir;

    public final String dbHost;
    public final int dbPort;
    public final String dbUser;
    public final String dbPass;
    public final String dbName;
    public final String dbTimezone;

    /** Where this server reaches bancho.jar, which keeps the beatmaps players submit. */
    public final String banchoUrl;

    public final String redisHost;
    public final int redisPort;
    public final String redisPass;
    public final int redisDb;

    public ServerConfig(Dotenv dotenv) {
        this.port = Integer.parseInt(dotenv.get("PORT", "8000"));
        this.level = dotenv.get("LEVEL", "DEV");
        this.domain = dotenv.get("DOMAIN", "localhost:8000");
        this.siteDomain = siteDomainOf(domain, dotenv.get("SITE_DOMAIN", ""));
        this.defaultName = dotenv.get("SERVER_NAME", "lazer.jar");
        this.serverVersion = dotenv.get("SERVER_VERSION", "1.0.0");

        this.dbHost = dotenv.get("DB_HOST", "localhost");
        this.dbPort = Integer.parseInt(dotenv.get("DB_PORT", "3306"));
        this.dbUser = dotenv.get("DB_USER", "bancho");
        this.dbPass = dotenv.get("DB_PASS", "changeme");
        this.dbName = dotenv.get("DB_NAME", "bancho");
        this.dbTimezone = dotenv.get("DB_TIMEZONE", "UTC");

        this.banchoUrl = dotenv.get("BANCHO_URL", "http://localhost:8200").replaceAll("/+$", "");

        this.redisHost = dotenv.get("REDIS_HOST", "localhost");
        this.redisPort = Integer.parseInt(dotenv.get("REDIS_PORT", "6379"));
        this.redisPass = dotenv.get("REDIS_PASS", "");
        this.redisDb = Integer.parseInt(dotenv.get("REDIS_DB", "0"));

        this.replaysDir = dotenv.get("REPLAYS_DIR", "");
        String screenshots = dotenv.get("SCREENSHOTS_DIR", "");
        this.screenshotsDir = Path.of(!screenshots.isBlank() ? screenshots
                : Files.isDirectory(Path.of("../bancho.jar/data")) ? "../bancho.jar/data/ss" : "data/ss").toAbsolutePath().normalize();
        this.osuApiKey = dotenv.get("OSU_API_KEY", "");
        this.directSearch = dotenv.get("DIRECT_SEARCH", "https://osu.direct/api/search");
        this.directSearchV2 = dotenv.get("DIRECT_SEARCH_V2", "https://osu.direct/api/v2/search");
        this.directDownload = dotenv.get("DIRECT_DOWNLOAD", "https://catboy.best/d");

        this.staffApiKeys = dotenv.get("STAFF_API_KEYS", "");
        // CLIENT_MODE decides which client this server supports:
        //   strict    - only clients an anti-cheat plugin vouches for; without such a plugin nobody can log in
        //   nonstrict - plain client
        String clientMode = dotenv.get("CLIENT_MODE", "nonstrict").trim().toLowerCase();
        if (!clientMode.equals("strict") && !clientMode.equals("nonstrict")) {
            throw new IllegalStateException("CLIENT_MODE must be 'strict' or 'nonstrict', got '" + clientMode + "'");
        }
        this.strictClient = clientMode.equals("strict");
    }

    /** The address players reach this server at, without a slash at the end. */
    public String baseUrl() {
        return (isLocal(domain) ? "http://" : "https://") + domain;
    }

    /** This server usually runs at lazer.&lt;domain of the website&gt;; anything else is said in SITE_DOMAIN. */
    static String siteDomainOf(String domain, String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured.trim();
        }
        if (isLocal(domain)) {
            return "";
        }
        return domain.startsWith("lazer.") ? domain.substring("lazer.".length()) : domain;
    }

    private static boolean isLocal(String domain) {
        return domain.startsWith("localhost") || domain.startsWith("127.0.0.1");
    }

    public String avatarUrl(int userId) {
        return siteDomain.isEmpty() ? baseUrl() + "/a/" + userId : "https://a." + siteDomain + "/" + userId;
    }

    /** Full address of a picture bancho.jar serves, e.g. /api/v1/banner/1.png. */
    public String pictureUrl(String path) {
        return (siteDomain.isEmpty() ? baseUrl() : "https://api." + siteDomain) + (path.startsWith("/") ? "" : "/") + path;
    }

    /** The website, or null when this server does not know it. */
    public String websiteUrl() {
        return siteDomain.isEmpty() ? null : "https://" + siteDomain;
    }

    /** What administrators set in the website's staff panel. bancho.jar stores it, SettingsRepository reads it. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Customization(String serverName, String profileBanner, List<String> seasonalBackgrounds, Shared both, Behaviour lazer) {
        public static final Customization NONE = new Customization(null, null, null, null, null);
    }

    /** What bancho.jar follows too. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Shared(String directDownload, boolean supporterDirect) {
    }

    /** What is empty stays as it is in .env. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Behaviour(String clientMode, String directSearch, String oldestVersion) {
    }

    /**
     * What to tell a client that is older than the staff allows, or null when it may stay.
     *
     * @param sent the x-api-version of the game, 20260818 for version 2026.818. Without one it is not the game that asks
     */
    public String outdated(String sent) {
        String oldest = customization.lazer() == null ? null : customization.lazer().oldestVersion();
        if (oldest == null || !oldest.matches("\\d{4}\\.\\d{3,4}") || sent == null || !sent.matches("\\d{8}")) {
            return null;
        }
        int least = Integer.parseInt(oldest.substring(0, 4)) * 10000 + Integer.parseInt(oldest.substring(5));
        return Integer.parseInt(sent) >= least ? null : "Your game is too old for this server. Please update to version " + oldest + " or newer.";
    }

    /** Replaced as a whole while requests are being answered. */
    public volatile Customization customization = Customization.NONE;

    public String serverName() {
        String name = customization.serverName();
        return name == null || name.isBlank() ? defaultName : name;
    }

    /** The banner of players without one of their own. Null leaves it to the game, which has a plain one. */
    public String profileBanner() {
        String banner = customization.profileBanner();
        return banner == null || banner.isBlank() ? null : banner;
    }

    /** Pictures behind the main menu of the game. */
    public List<String> backgrounds() {
        List<String> urls = customization.seasonalBackgrounds();
        return urls == null ? List.of() : urls;
    }

    /** Where the beatmap search of the game comes from. */
    public String beatmapSearch() {
        return saved(customization.lazer() == null ? null : customization.lazer().directSearch(), directSearchV2);
    }

    public String beatmapDownload() {
        return saved(customization.both() == null ? null : customization.both().directDownload(), directDownload);
    }

    /** Whether only supporters may download beatmaps in the game. */
    public boolean supporterDownloads() {
        return customization.both() != null && customization.both().supporterDirect();
    }

    private static String saved(String value, String otherwise) {
        return value == null || value.isBlank() ? otherwise : value;
    }

    /** Takes the client mode of the staff panel. Only while starting: the plugins decide by it what they do. */
    public void settleClientMode() {
        strictClient = saved(customization.lazer() == null ? null : customization.lazer().clientMode(),
                strictClient ? "strict" : "nonstrict").equals("strict");
    }

    public final String osuApiKey;
    public final String directSearch;
    private final String directSearchV2;
    private final String directDownload;

    /** Keys (comma separated, 24+ characters each) that let another of our services, e.g. the website, act as staff. */
    public final String staffApiKeys;
    /** true: only clients an anti-cheat plugin vouches for may log in, see PluginHost.clientProblem */
    public boolean strictClient;
}
