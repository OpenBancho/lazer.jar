package com.osuserverlist.lazer.config;

import io.github.cdimascio.dotenv.Dotenv;

public class ServerConfig {
    public final int port;
    public final String level;
    public final String domain;
    public final String serverName;
    public final String serverVersion;

    /** Where .osr replays are kept; empty = next to a sibling bancho.jar, else ./data/replays */
    public final String replaysDir;

    public final String dbHost;
    public final int dbPort;
    public final String dbUser;
    public final String dbPass;
    public final String dbName;
    public final String dbTimezone;

    public final String redisHost;
    public final int redisPort;
    public final String redisPass;
    public final int redisDb;

    public ServerConfig(Dotenv dotenv) {
        this.port = Integer.parseInt(dotenv.get("PORT", "8000"));
        this.level = dotenv.get("LEVEL", "DEV");
        this.domain = dotenv.get("DOMAIN", "localhost:8000");
        this.serverName = dotenv.get("SERVER_NAME", "lazer.jar");
        this.serverVersion = dotenv.get("SERVER_VERSION", "1.0.0");

        this.dbHost = dotenv.get("DB_HOST", "localhost");
        this.dbPort = Integer.parseInt(dotenv.get("DB_PORT", "3306"));
        this.dbUser = dotenv.get("DB_USER", "bancho");
        this.dbPass = dotenv.get("DB_PASS", "changeme");
        this.dbName = dotenv.get("DB_NAME", "bancho");
        this.dbTimezone = dotenv.get("DB_TIMEZONE", "UTC");

        this.redisHost = dotenv.get("REDIS_HOST", "localhost");
        this.redisPort = Integer.parseInt(dotenv.get("REDIS_PORT", "6379"));
        this.redisPass = dotenv.get("REDIS_PASS", "");
        this.redisDb = Integer.parseInt(dotenv.get("REDIS_DB", "0"));

        this.replaysDir = dotenv.get("REPLAYS_DIR", "");
        this.osuApiKey = dotenv.get("OSU_API_KEY", "");
        this.directSearch = dotenv.get("DIRECT_SEARCH", "https://osu.direct/api/search");
        this.directSearchV2 = dotenv.get("DIRECT_SEARCH_V2", "https://catboy.best/api/v2/search");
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

    public final String osuApiKey;
    public final String directSearch;
    public final String directSearchV2;
    public final String directDownload;

    /** Keys (comma separated, 24+ characters each) that let another of our services, e.g. the website, act as staff. */
    public final String staffApiKeys;
    /** true: only clients an anti-cheat plugin vouches for may log in, see PluginHost.clientProblem */
    public final boolean strictClient;
}
