package com.osuserverlist.lazer;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.calculators.PerformanceCalculator;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.database.SettingsRepository;
import com.osuserverlist.lazer.handlers.auth.*;
import com.osuserverlist.lazer.handlers.users.*;
import com.osuserverlist.lazer.handlers.scores.*;
import com.osuserverlist.lazer.handlers.beatmaps.*;
import com.osuserverlist.lazer.handlers.rooms.*;
import com.osuserverlist.lazer.handlers.chat.*;
import com.osuserverlist.lazer.handlers.rankings.*;
import com.osuserverlist.lazer.handlers.system.*;
import com.osuserverlist.lazer.online.CrossServerBridge;
import com.osuserverlist.lazer.online.OnlineManager;
import com.osuserverlist.lazer.plugin.PluginHost;
import io.github.cdimascio.dotenv.Dotenv;
import io.javalin.Javalin;
import io.javalin.plugin.bundled.CorsPluginConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public class App {
    /** Which websites a browser lets call this API: CORS_ORIGINS=a,b, else our own. */
    static void allowOrigins(CorsPluginConfig.CorsRule rule, String custom, String level, String domain) {
        List<String> origins = Arrays.stream(custom.split(",")).map(String::trim).filter(o -> !o.isEmpty()).toList();
        if (!origins.isEmpty()) {
            origins.forEach(rule::allowHost);
        } else if ("DEV".equalsIgnoreCase(level) || domain.startsWith("localhost") || domain.startsWith("127.0.0.1")) {
            // Javalin has no wildcard for ports. No cookies are involved: whoever calls has to bring a token.
            rule.anyHost();
        } else {
            rule.allowHost("https://" + domain, "https://*." + domain);
        }
    }

    private static final Logger logger = LoggerFactory.getLogger(App.class);

    public static void main(String[] args) {
        System.out.println("""
                 __                                  _            \s
                |  |   ___  ___  ___  ___        _|_|___  ___    \s
                |  |__| .'||_ -|| -_||  _|   _  | | | .'||  _|   \s
                |_____|__,||___||___||_|    |_| |_|_|__,||_|     \s
                osu!(lazer) Server backend for bancho.jar ecosystem
                """);

        Dotenv dotenv = Dotenv.configure().ignoreIfMissing().load();
        ServerConfig config = new ServerConfig(dotenv);
        com.osuserverlist.lazer.replay.ReplayStore.configure(config.replaysDir);

        PluginHost plugins = new PluginHost(config.strictClient);
        DatabaseManager databaseManager = new DatabaseManager(plugins);
        databaseManager.init(config);

        // Changed in the website's staff panel at any time, so read again while running.
        SettingsRepository settings = new SettingsRepository(databaseManager);
        config.customization = settings.load(config.customization);
        PerformanceCalculator.use(settings.ppSystem());
        config.settleClientMode();
        plugins.setStrictClient(config.strictClient);
        ScheduledExecutorService settingsReader = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("settings").daemon().factory());
        settingsReader.scheduleWithFixedDelay(() -> {
            config.customization = settings.load(config.customization);
            PerformanceCalculator.use(settings.ppSystem());
        }, 30, 30, TimeUnit.SECONDS);

        TokenStore tokenStore = new TokenStore();
        tokenStore.init(config);
        databaseManager.setJedisPool(tokenStore.getJedisPool());

        OnlineManager onlineManager = new OnlineManager(tokenStore, databaseManager);

        AuthService authService = new AuthService(databaseManager, tokenStore, config.staffApiKeys);

        // Before Javalin is created: it only takes routes while it is being created.
        plugins.start(Path.of(dotenv.get("PLUGINS_DIR", "plugins")), dotenv::get, Map.of(
                DatabaseManager.class, databaseManager,
                TokenStore.class, tokenStore,
                AuthService.class, authService,
                ServerConfig.class, config));

        OAuthHandler oauthHandler = new OAuthHandler(authService, plugins);
        SessionVerificationHandler sessionVerification = new SessionVerificationHandler(authService, tokenStore, databaseManager);
        MeHandler meHandler = new MeHandler(authService, databaseManager, config);
        UserHandler userHandler = new UserHandler(authService, databaseManager, onlineManager, config);
        UserScoresHandler userScoresHandler = new UserScoresHandler(authService, databaseManager, config);
        RelationshipsHandler relationshipsHandler = new RelationshipsHandler(authService, databaseManager, onlineManager, config);
        databaseManager.beatmaps().startFetchingDetails();
        com.osuserverlist.lazer.signalr.NotificationHub notificationHub = new com.osuserverlist.lazer.signalr.NotificationHub(authService, databaseManager, onlineManager);
        NotificationsHandler notificationsHandler = new NotificationsHandler(authService, databaseManager, notificationHub, config);
        relationshipsHandler.setNotificationsHandler(notificationsHandler);
        com.osuserverlist.lazer.handlers.auth.RegistrationHandler registrationHandler = new com.osuserverlist.lazer.handlers.auth.RegistrationHandler(config);
        MiscHandler miscHandler = new MiscHandler(config);
        com.osuserverlist.lazer.signalr.SpectatorHub spectatorHub = new com.osuserverlist.lazer.signalr.SpectatorHub(authService, databaseManager, onlineManager);
        ChatHandler chatHandler = new ChatHandler(authService, databaseManager, onlineManager, config, notificationHub);
        chatHandler.setNotificationsHandler(notificationsHandler);
        databaseManager.scores().setMedalListener((userId, medal) -> notificationsHandler.createAndPush(userId, "user_achievement_unlock", "achievement", medal.details(userId)));
        SoloScoreHandler soloScoreHandler = new SoloScoreHandler(authService, databaseManager, config, spectatorHub);
        ProfileExtras profileExtras = new ProfileExtras(databaseManager, authService);
        BeatmapSocialHandler beatmapSocialHandler = new BeatmapSocialHandler(authService, databaseManager);
        DiscussionHandler discussionHandler = new DiscussionHandler(authService, databaseManager, config, notificationsHandler);
        ContentHandler contentHandler = new ContentHandler(authService, databaseManager, config);
        contentHandler.setNotificationsHandler(notificationsHandler);
        ScoreHandler scoreHandler = new ScoreHandler(authService, databaseManager, config);
        BeatmapHandler beatmapHandler = new BeatmapHandler(databaseManager, config);
        beatmapHandler.setAuthService(authService);
        BeatmapSubmissionHandler beatmapSubmissionHandler = new BeatmapSubmissionHandler(authService, tokenStore, config);
        beatmapHandler.setSubmissions(beatmapSubmissionHandler);
        BeatmapPackHandler beatmapPackHandler = new BeatmapPackHandler(authService, databaseManager, beatmapHandler);
        UserExtrasHandler userExtrasHandler = new UserExtrasHandler(authService, databaseManager, beatmapHandler, beatmapSocialHandler, config);
        RankingsHandler rankingsHandler = new RankingsHandler(databaseManager, config, authService);
        rankingsHandler.setPacks(beatmapPackHandler);
        SearchHandler searchHandler = new SearchHandler(databaseManager, onlineManager, config);
        com.osuserverlist.lazer.multiplayer.MultiplayerManager multiplayerManager = new com.osuserverlist.lazer.multiplayer.MultiplayerManager(databaseManager);
        chatHandler.setMultiplayerManager(multiplayerManager);
        // Before anything can open a room, so that no id is given out twice
        com.osuserverlist.lazer.multiplayer.RoomStore roomStore = new com.osuserverlist.lazer.multiplayer.RoomStore(databaseManager, multiplayerManager);
        roomStore.start();
        multiplayerManager.setMatchScorePersister(new com.osuserverlist.lazer.multiplayer.MatchHistory(databaseManager)::save);
        com.osuserverlist.lazer.multiplayer.DailyChallengeService dailyChallengeService = new com.osuserverlist.lazer.multiplayer.DailyChallengeService(databaseManager, multiplayerManager, authService, beatmapHandler, config);
        RoomHandler roomHandler = new RoomHandler(authService, databaseManager, multiplayerManager, onlineManager, config, spectatorHub);
        com.osuserverlist.lazer.signalr.MetadataHub metadataHub = new com.osuserverlist.lazer.signalr.MetadataHub(authService, databaseManager, onlineManager);
        com.osuserverlist.lazer.signalr.MultiplayerHub multiplayerHub = new com.osuserverlist.lazer.signalr.MultiplayerHub(authService, databaseManager, multiplayerManager, onlineManager);
        CrossServerBridge crossServerBridge = new CrossServerBridge(
                tokenStore,
                databaseManager,
                userId -> {
                    notificationHub.disconnectUser(userId, true);
                    metadataHub.disconnectUser(userId);
                    spectatorHub.disconnectUser(userId);
                    multiplayerHub.disconnectUser(userId);
                },
                notificationHub::sendSilence,
                msg -> {
                    notificationHub.broadcastAnnouncement(msg);
                    for (int uid : notificationHub.getConnectedUserIds()) {
                        notificationsHandler.createAndPush(uid, "server_alert", "system", Map.of("message", msg));
                    }
                },
                chatHandler::receiveBridgedMessage
        );
        ReportHandler reportHandler = new ReportHandler(authService, databaseManager, chatHandler, crossServerBridge);
        ScreenshotHandler screenshotHandler = new ScreenshotHandler(authService, config);
        chatHandler.setBridgePublisher(crossServerBridge::publishChatMessage, crossServerBridge::publishPrivateMessage);
        crossServerBridge.setPrivateMessageListener(chatHandler::receiveBridgedPrivateMessage);

        Javalin app = Javalin.create(javalinConfig -> {
            javalinConfig.jetty.threadPool = new org.eclipse.jetty.util.thread.QueuedThreadPool(250, 10, 60000);
            javalinConfig.bundledPlugins.enableCors(cors -> {
                // Browsers may only call the API from our own site (override with CORS_ORIGINS=a,b).
                cors.addRule(rule -> allowOrigins(rule, dotenv.get("CORS_ORIGINS", ""), config.level, config.domain));
            });
            javalinConfig.requestLogger.http((ctx, ms) -> {
                // Docker asks this every ten seconds.
                if (ctx.path().equals("/health") && ctx.statusCode() == 200) return;
                logger.info("{} {} -> {} ({} ms)", ctx.method(), ctx.path(), ctx.status(), ms);
            });

            // Activity tracker for authenticated requests
            javalinConfig.routes.before(ctx -> {
                String authHeader = ctx.header("Authorization");
                if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
                    TokenStore.TokenData tokenData = authService.resolveToken(authHeader.substring(7).trim());
                    if (tokenData != null && tokenData.userId > 0) {
                        onlineManager.markUserActive(tokenData.userId);
                    }
                }
            });

            // 200 when the server can work, 503 when the database or Redis does not answer.
            javalinConfig.routes.get("/health", ctx -> {
                Map<String, Boolean> parts = databaseManager.health();
                ctx.header("Cache-Control", "no-store");
                ctx.status(parts.containsValue(false) ? 503 : 200).json(parts);
            });

            // Health & Info
            javalinConfig.routes.get("/", ctx -> {
                ctx.contentType("application/json");
                ctx.json(Map.of(
                        "server", config.serverName(),
                        "status", "online",
                        "version", config.serverVersion,
                        "online_players", onlineManager.getCombinedOnlineCount()
                ));
            });

            // The game knows one address only and opens pages of the website there.
            for (String page : List.of("/users/<path>", "/beatmapsets/<path>", "/beatmaps/<path>", "/b/<path>", "/s/<path>", "/scores/<path>")) {
                javalinConfig.routes.get(page, ctx -> {
                    if (config.websiteUrl() == null) {
                        ctx.status(404).result("Not Found");
                        return;
                    }
                    String query = ctx.queryString();
                    ctx.redirect(config.websiteUrl() + ctx.req().getRequestURI() + (query == null ? "" : "?" + query));
                });
            }

            // For the staff panel of the website.
            javalinConfig.routes.get("/api/v2/admin/system", ctx -> {
                if (authService.requireStaff(ctx) == null) return;
                Map<String, Object> stats = SystemStats.read();
                stats.put("version", config.serverVersion);
                stats.put("online_players", onlineManager.getCombinedOnlineCount());
                stats.put("lazer_players", onlineManager.getLazerCount());
                stats.put("rooms", multiplayerManager.getRooms(null, "open", null).size());
                stats.put("client_mode", config.strictClient ? "strict" : "nonstrict");
                ctx.header("Cache-Control", "private, no-store");
                ctx.json(stats);
            });

            javalinConfig.routes.get("/api/v2", ctx -> {
                ctx.contentType("application/json");
                ctx.json(Map.of(
                        "api_version", 2,
                        "status", "ok",
                        // Tells clients whether the anti-cheat is used at all (strict) or must stay out of the way (nonstrict).
                        "client_mode", config.strictClient ? "strict" : "nonstrict"
                ));
            });

            // OAuth2 token endpoints
            javalinConfig.routes.post("/oauth/token", oauthHandler);
            javalinConfig.routes.post("/api/v2/oauth/token", oauthHandler);
            javalinConfig.routes.post("/oauth/revoke", oauthHandler::handleRevoke);
            javalinConfig.routes.delete("/api/v2/oauth/tokens/current", oauthHandler::handleRevokeCurrent);
            javalinConfig.routes.post("/api/v2/session/verify", sessionVerification::handleVerify);
            javalinConfig.routes.post("/api/v2/session/verify/reissue", sessionVerification::handleNoMail);
            javalinConfig.routes.post("/api/v2/session/verify/mail-fallback", sessionVerification::handleNoMail);

            // API v2 Me endpoints
            javalinConfig.routes.get("/api/v2/me/beatmapset-favourites", beatmapSocialHandler::handleMyFavourites);
            javalinConfig.routes.get("/api/v2/me", meHandler);
            javalinConfig.routes.put("/api/v2/me/options", meHandler::handleOptions);
            javalinConfig.routes.post("/users", registrationHandler::handle);
            javalinConfig.routes.post("/api/v2/reports", reportHandler::handleReport);
            javalinConfig.routes.post("/api/v2/screenshots", screenshotHandler::handleUpload);
            javalinConfig.routes.get("/ss/{file}", screenshotHandler::handleGet);
            javalinConfig.routes.get("/api/v2/me/", meHandler);
            javalinConfig.routes.get("/api/v2/me/{ruleset}", meHandler);

            // Dashboard & User Search & Batch Lookup
            javalinConfig.routes.get("/api/v2/search", searchHandler);
            javalinConfig.routes.get("/api/v2/search/", searchHandler);
            javalinConfig.routes.get("/api/v2/users/search", searchHandler);
            javalinConfig.routes.get("/api/v2/users/search/", searchHandler);
            javalinConfig.routes.get("/api/v2/users", userHandler::handleLookup);
            javalinConfig.routes.get("/api/v2/users/", userHandler::handleLookup);
            javalinConfig.routes.get("/api/v2/users/lookup", userHandler::handleLookup);
            javalinConfig.routes.get("/api/v2/users/lookup/", userHandler::handleLookup);

            // Users info & stats
            javalinConfig.routes.get("/api/v2/users/{user_id}", userHandler);
            javalinConfig.routes.get("/api/v2/users/{user_id}/", userHandler);
            javalinConfig.routes.put("/api/v2/users/{user_id}/page", profileExtras::handlePutPage);
            javalinConfig.routes.get("/api/v2/users/{user_id}/recent_activity", userExtrasHandler::handleRecentActivity);
            javalinConfig.routes.get("/api/v2/users/{user_id}/beatmaps-passed", userExtrasHandler::handleBeatmapsPassed);
            javalinConfig.routes.get("/api/v2/users/{user_id}/scores/{type}", userScoresHandler);
            javalinConfig.routes.get("/api/v2/users/{user_id}/beatmapsets/{type}", userExtrasHandler::handleBeatmapsets);
            javalinConfig.routes.get("/api/v2/users/{user_id}/kudosu", discussionHandler::handleKudosuHistory);
            javalinConfig.routes.get("/api/v2/users/{user_id}/{ruleset}", userHandler);

            // Rankings & Leaderboards
            javalinConfig.routes.get("/api/v2/rankings/{ruleset}/{type}", rankingsHandler::handleGetRankings);
            javalinConfig.routes.get("/api/v2/rankings/{ruleset}/country", rankingsHandler::handleGetCountryRankings);
            javalinConfig.routes.get("/api/v2/rankings/kudosu", discussionHandler::handleKudosuRanking);
            javalinConfig.routes.get("/api/v2/rankings/{ruleset}/spotlight", rankingsHandler::handleGetRankings);
            javalinConfig.routes.get("/api/v2/rankings/{ruleset}/spotlights", rankingsHandler::handleGetRankings);
            javalinConfig.routes.get("/api/v2/spotlights", rankingsHandler::handleGetSpotlights);

            javalinConfig.routes.get("/api/v2/teams/{team}", rankingsHandler::handleGetTeam);
            javalinConfig.routes.get("/api/v2/teams/{team}/{ruleset}", rankingsHandler::handleGetTeam);

            // Beatmaps, Search & Downloads
            javalinConfig.routes.put("/beatmap-submission/beatmapsets", beatmapSubmissionHandler::handleStart);
            javalinConfig.routes.put("/beatmap-submission/beatmapsets/{id}", beatmapSubmissionHandler::handleUpload);
            javalinConfig.routes.patch("/beatmap-submission/beatmapsets/{id}", beatmapSubmissionHandler::handleUpload);
            javalinConfig.routes.get("/api/v2/beatmapsets/discussions", discussionHandler::handleList);
            javalinConfig.routes.post("/api/v2/beatmapsets/discussions", discussionHandler::handlePost);
            javalinConfig.routes.put("/api/v2/beatmapsets/discussions/{discussion}", discussionHandler::handleEdit);
            javalinConfig.routes.delete("/api/v2/beatmapsets/discussions/{discussion}", discussionHandler::handleDelete);
            javalinConfig.routes.post("/api/v2/beatmapsets/discussions/{discussion}/kudosu", discussionHandler::handleKudosu);
            javalinConfig.routes.delete("/api/v2/beatmapsets/discussions/{discussion}/kudosu", discussionHandler::handleKudosu);
            javalinConfig.routes.get("/api/v2/beatmapsets/search", beatmapHandler::handleSearchBeatmapsets);
            javalinConfig.routes.get("/api/v2/beatmapsets/{beatmapset_id}/download", beatmapHandler::handleDownloadBeatmapset);
            javalinConfig.routes.get("/d/{id}", beatmapHandler::handleLegacyDownload);
            javalinConfig.routes.get("/web/osu-search.php", beatmapHandler::handleLegacySearch);
            javalinConfig.routes.get("/web/osu-search-set.php", beatmapHandler::handleLegacySearchSet);
            javalinConfig.routes.post("/api/v2/beatmaps/{beatmap_id}/solo/scores", soloScoreHandler::handleCreateScoreToken);
            javalinConfig.routes.put("/api/v2/beatmaps/{beatmap_id}/solo/scores/{token}", soloScoreHandler::handleSubmitScore);
            javalinConfig.routes.post("/api/v2/beatmaps/{beatmap_id}/solo/scores/{token}", soloScoreHandler::handleSubmitScore);
            javalinConfig.routes.get("/api/v2/beatmaps/{beatmap_id}/scores", soloScoreHandler::handleGetBeatmapScores);
            javalinConfig.routes.get("/api/v2/beatmaps/{beatmap_id}/scores/users/{user_id}", scoreHandler::handleUserBeatmapScore);
            javalinConfig.routes.get("/api/v2/beatmaps/{beatmap_id}/scores/users/{user_id}/all", scoreHandler::handleUserBeatmapScoresAll);
            // Score lookup & replay download (the download route must be registered before /scores/{ruleset}/{score})
            javalinConfig.routes.get("/api/v2/scores/{score_id}/download", scoreHandler::handleDownloadReplay);
            javalinConfig.routes.put("/api/v2/score-pins/{score_id}", scoreHandler::handlePin);
            javalinConfig.routes.delete("/api/v2/score-pins/{score_id}", scoreHandler::handleUnpin);
            javalinConfig.routes.post("/api/v2/score-pins/{score_id}/reorder", scoreHandler::handleReorderPin);
            javalinConfig.routes.get("/api/v2/scores/{score}", scoreHandler::handleGetScore);
            javalinConfig.routes.get("/api/v2/scores/{ruleset}/{score}", scoreHandler::handleGetScore);
            javalinConfig.routes.get("/api/v2/beatmapsets/lookup", beatmapHandler::handleLookupBeatmapset);
            javalinConfig.routes.get("/api/v2/beatmapsets/{beatmapset_id}", beatmapHandler::handleGetBeatmapset);
            javalinConfig.routes.get("/api/v2/beatmaps", beatmapHandler::handleGetBeatmaps);
            javalinConfig.routes.get("/api/v2/beatmaps/", beatmapHandler::handleGetBeatmaps);
            javalinConfig.routes.get("/api/v2/beatmaps/lookup", beatmapHandler::handleLookupBeatmap);
            javalinConfig.routes.get("/api/v2/beatmaps/packs", beatmapPackHandler::handleList);
            javalinConfig.routes.put("/api/v2/beatmaps/packs", beatmapPackHandler::handlePut);
            javalinConfig.routes.get("/api/v2/beatmaps/packs/{tag}/download", beatmapPackHandler::handleDownload);
            javalinConfig.routes.get("/api/v2/beatmaps/packs/{tag}", beatmapPackHandler::handleGet);
            javalinConfig.routes.delete("/api/v2/beatmaps/packs/{tag}", beatmapPackHandler::handleDelete);
            javalinConfig.routes.get("/api/v2/beatmaps/{beatmap_id}", beatmapHandler::handleGetBeatmap);
            javalinConfig.routes.post("/api/v2/beatmaps/{beatmap_id}/attributes", beatmapHandler::handleBeatmapAttributes);
            javalinConfig.routes.post("/api/v2/beatmapsets/{beatmapset_id}/favourites", beatmapSocialHandler::handleFavourite);
            javalinConfig.routes.post("/api/v2/beatmapsets/{beatmapset_id}/ratings", beatmapSocialHandler::handleRate);
            javalinConfig.routes.get("/api/v2/tags", beatmapSocialHandler::handleAllTags);
            javalinConfig.routes.put("/api/v2/beatmaps/{beatmap_id}/tags/{tag_id}", beatmapSocialHandler::handleTagVote);
            javalinConfig.routes.delete("/api/v2/beatmaps/{beatmap_id}/tags/{tag_id}", beatmapSocialHandler::handleTagVote);

            // Friends & Blocks
            javalinConfig.routes.get("/api/v2/friends", relationshipsHandler);
            javalinConfig.routes.post("/api/v2/friends", relationshipsHandler::handleAddFriend);
            javalinConfig.routes.delete("/api/v2/friends/{target}", relationshipsHandler::handleRemoveFriend);
            javalinConfig.routes.get("/api/v2/blocks", relationshipsHandler);
            javalinConfig.routes.post("/api/v2/blocks", relationshipsHandler::handleAddBlock);
            javalinConfig.routes.delete("/api/v2/blocks/{target}", relationshipsHandler::handleRemoveBlock);

            // Notifications
            javalinConfig.routes.get("/api/v2/notifications", notificationsHandler);
            javalinConfig.routes.post("/api/v2/notifications/mark-read", notificationsHandler);

            // Chat
            javalinConfig.routes.post("/api/v2/chat/ack", chatHandler::handleAck);
            javalinConfig.routes.post("/api/v2/chat/new", chatHandler::handleNewPrivateMessage);
            javalinConfig.routes.get("/api/v2/chat/channels", chatHandler::handleGetChannels);
            javalinConfig.routes.get("/api/v2/chat/channels/", chatHandler::handleGetChannels);
            javalinConfig.routes.post("/api/v2/chat/channels", chatHandler::handleCreateChannel);
            javalinConfig.routes.get("/api/v2/chat/channels/{channel_id}", chatHandler::handleGetChannel);
            javalinConfig.routes.get("/api/v2/chat/channels/{channel_id}/messages", chatHandler::handleGetChannelMessages);
            javalinConfig.routes.post("/api/v2/chat/channels/{channel_id}/messages", chatHandler::handlePostChannelMessage);
            javalinConfig.routes.put("/api/v2/chat/channels/{channel_id}/users/{user_id}", chatHandler::handleJoinChannel);
            javalinConfig.routes.delete("/api/v2/chat/channels/{channel_id}/users/{user_id}", chatHandler::handleLeaveChannel);
            javalinConfig.routes.put("/api/v2/chat/channels/{channel_id}/mark-as-read/{message_id}", chatHandler::handleMarkAsRead);
            javalinConfig.routes.get("/api/v2/chat/updates", chatHandler::handleGetUpdates);

            // Legacy non-v2 chat paths
            javalinConfig.routes.post("/chat/ack", chatHandler::handleAck);
            javalinConfig.routes.get("/chat/channels", chatHandler::handleGetChannels);
            javalinConfig.routes.get("/chat/channels/", chatHandler::handleGetChannels);
            javalinConfig.routes.get("/chat/channels/{channel_id}", chatHandler::handleGetChannel);
            javalinConfig.routes.get("/chat/channels/{channel_id}/messages", chatHandler::handleGetChannelMessages);
            javalinConfig.routes.post("/chat/channels/{channel_id}/messages", chatHandler::handlePostChannelMessage);
            javalinConfig.routes.put("/chat/channels/{channel_id}/users/{user_id}", chatHandler::handleJoinChannel);
            javalinConfig.routes.delete("/chat/channels/{channel_id}/users/{user_id}", chatHandler::handleLeaveChannel);
            javalinConfig.routes.put("/chat/channels/{channel_id}/mark-as-read/{message_id}", chatHandler::handleMarkAsRead);
            javalinConfig.routes.get("/chat/updates", chatHandler::handleGetUpdates);

            // Synchronized Server stats and Online players
            javalinConfig.routes.get("/api/v1/get_server_stats", ctx -> {
                Map<String, Object> stats = new LinkedHashMap<>();
                stats.put("online_players", onlineManager.getCombinedOnlineCount());
                stats.put("total_players", databaseManager.users().countUsers());
                stats.put("maps", databaseManager.beatmaps().countBeatmapsets());
                stats.put("scores", databaseManager.scores().countScores());
                ctx.json(stats);
            });

            javalinConfig.routes.get("/api/v1/online", ctx -> {
                Set<Integer> onlineIds = onlineManager.getCombinedOnlineUserIds();
                List<Map<String, Object>> list = new ArrayList<>();
                for (int uid : onlineIds) {
                    com.osuserverlist.lazer.models.User u = databaseManager.users().findUserById(uid);
                    if (u != null) {
                        list.add(Map.of("id", u.id, "name", u.name));
                    }
                }
                ctx.json(Map.of(
                        "offset", 0,
                        "limit", list.size(),
                        "count", list.size(),
                        "data", list
                ));
            });

            javalinConfig.routes.get("/api/v2/stats", ctx -> {
                ctx.json(Map.of(
                        "online_players", onlineManager.getCombinedOnlineCount(),
                        "total_players", databaseManager.users().countUsers(),
                        "maps", databaseManager.beatmaps().countBeatmapsets(),
                        "scores", databaseManager.scores().countScores()
                ));
            });

            javalinConfig.routes.get("/api/v2/daily-challenge", dailyChallengeService::handleGet);
            javalinConfig.routes.put("/api/v2/daily-challenge", dailyChallengeService::handleSet);
            javalinConfig.routes.delete("/api/v2/daily-challenge", dailyChallengeService::handleDelete);
            javalinConfig.routes.get("/api/v2/daily-challenge/schedule", dailyChallengeService::handleSchedule);
            javalinConfig.routes.get("/api/v2/daily-challenge/days", dailyChallengeService::handleDays);
            javalinConfig.routes.get("/api/v2/daily-challenge/{date}/scores", dailyChallengeService::handleDayScores);

            // Multiplayer Rooms (REST API)
            javalinConfig.routes.get("/api/v2/rooms", roomHandler::handleGetRooms);
            javalinConfig.routes.get("/api/v2/rooms/", roomHandler::handleGetRooms);
            javalinConfig.routes.post("/api/v2/rooms", roomHandler::handleCreateRoom);
            javalinConfig.routes.post("/api/v2/rooms/", roomHandler::handleCreateRoom);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}", roomHandler::handleGetRoom);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}/", roomHandler::handleGetRoom);
            javalinConfig.routes.delete("/api/v2/rooms/{room_id}", roomHandler::handleDeleteRoom);
            javalinConfig.routes.delete("/api/v2/rooms/{room_id}/", roomHandler::handleDeleteRoom);
            javalinConfig.routes.put("/api/v2/rooms/{room_id}/users/{user_id}", roomHandler::handleJoinRoom);
            javalinConfig.routes.post("/api/v2/rooms/{room_id}/users/{user_id}", roomHandler::handleJoinRoom);
            javalinConfig.routes.delete("/api/v2/rooms/{room_id}/users/{user_id}", roomHandler::handleLeaveRoom);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}/leaderboard", roomHandler::handleGetLeaderboard);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}/events", roomHandler::handleGetRoomEvents);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}/playlist/{playlist_id}/scores", roomHandler::handleGetPlaylistScores);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/users/{user_id}", roomHandler::handleGetUserPlaylistScore);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/{score_id}", roomHandler::handleGetPlaylistScore);
            javalinConfig.routes.get("/api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/{score_id}/around", roomHandler::handleGetPlaylistScoresAround);
            javalinConfig.routes.post("/api/v2/rooms/{room_id}/playlist/{playlist_id}/scores", roomHandler::handleCreateScoreToken);
            javalinConfig.routes.put("/api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/{token}", roomHandler::handleSubmitScore);
            javalinConfig.routes.post("/api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/{token}", roomHandler::handleSubmitScore);

            // Legacy non-v2 paths for rooms
            javalinConfig.routes.get("/rooms", roomHandler::handleGetRooms);
            javalinConfig.routes.get("/rooms/", roomHandler::handleGetRooms);
            javalinConfig.routes.post("/rooms", roomHandler::handleCreateRoom);
            javalinConfig.routes.post("/rooms/", roomHandler::handleCreateRoom);
            javalinConfig.routes.get("/rooms/{room_id}", roomHandler::handleGetRoom);
            javalinConfig.routes.get("/rooms/{room_id}/", roomHandler::handleGetRoom);
            javalinConfig.routes.delete("/rooms/{room_id}", roomHandler::handleDeleteRoom);
            javalinConfig.routes.delete("/rooms/{room_id}/", roomHandler::handleDeleteRoom);
            javalinConfig.routes.put("/rooms/{room_id}/users/{user_id}", roomHandler::handleJoinRoom);
            javalinConfig.routes.post("/rooms/{room_id}/users/{user_id}", roomHandler::handleJoinRoom);
            javalinConfig.routes.delete("/rooms/{room_id}/users/{user_id}", roomHandler::handleLeaveRoom);
            javalinConfig.routes.get("/rooms/{room_id}/leaderboard", roomHandler::handleGetLeaderboard);
            javalinConfig.routes.get("/rooms/{room_id}/events", roomHandler::handleGetRoomEvents);
            javalinConfig.routes.get("/rooms/{room_id}/playlist/{playlist_id}/scores", roomHandler::handleGetPlaylistScores);
            javalinConfig.routes.get("/rooms/{room_id}/playlist/{playlist_id}/scores/users/{user_id}", roomHandler::handleGetUserPlaylistScore);
            javalinConfig.routes.get("/rooms/{room_id}/playlist/{playlist_id}/scores/{score_id}", roomHandler::handleGetPlaylistScore);
            javalinConfig.routes.get("/rooms/{room_id}/playlist/{playlist_id}/scores/{score_id}/around", roomHandler::handleGetPlaylistScoresAround);
            javalinConfig.routes.post("/rooms/{room_id}/playlist/{playlist_id}/scores", roomHandler::handleCreateScoreToken);
            javalinConfig.routes.put("/rooms/{room_id}/playlist/{playlist_id}/scores/{token}", roomHandler::handleSubmitScore);
            javalinConfig.routes.post("/rooms/{room_id}/playlist/{playlist_id}/scores/{token}", roomHandler::handleSubmitScore);

            // SignalR Real-time Hubs (Metadata, Spectator, Multiplayer)
            // Route both /signalr/* and direct /* paths for maximum compatibility
            javalinConfig.routes.post("/signalr/metadata/negotiate", metadataHub::handleNegotiate);
            javalinConfig.routes.post("/signalr/spectator/negotiate", spectatorHub::handleNegotiate);
            javalinConfig.routes.post("/signalr/multiplayer/negotiate", multiplayerHub::handleNegotiate);
            javalinConfig.routes.ws("/signalr/metadata", metadataHub::configureWs);
            javalinConfig.routes.ws("/signalr/spectator", spectatorHub::configureWs);
            javalinConfig.routes.ws("/signalr/multiplayer", multiplayerHub::configureWs);

            javalinConfig.routes.post("/metadata/negotiate", metadataHub::handleNegotiate);
            javalinConfig.routes.post("/spectator/negotiate", spectatorHub::handleNegotiate);
            javalinConfig.routes.post("/multiplayer/negotiate", multiplayerHub::handleNegotiate);
            javalinConfig.routes.ws("/metadata", metadataHub::configureWs);
            javalinConfig.routes.ws("/spectator", spectatorHub::configureWs);

            // Live spectating from the website (koneko-web): status and server-sent frames, see WebSpectate
            javalinConfig.routes.get("/api/v1/spectate/status", spectatorHub.web::handleStatus);
            javalinConfig.routes.sse("/api/v1/spectate/stream", spectatorHub.web::stream);
            javalinConfig.routes.ws("/multiplayer", multiplayerHub::configureWs);

            // Notification / Chat WebSocket
            javalinConfig.routes.ws("/notification-server", notificationHub::configureWs);
            javalinConfig.routes.ws("/api/v2/notification-server", notificationHub::configureWs);

            // Misc & Assets
            javalinConfig.routes.get("/api/v2/comments", contentHandler::handleCommentsList);
            javalinConfig.routes.post("/api/v2/comments", contentHandler::handleCommentPost);
            javalinConfig.routes.get("/api/v2/comments/{comment}", contentHandler::handleCommentGet);
            javalinConfig.routes.put("/api/v2/comments/{comment}", contentHandler::handleCommentEdit);
            javalinConfig.routes.delete("/api/v2/comments/{comment}", contentHandler::handleCommentDelete);
            javalinConfig.routes.post("/api/v2/comments/{comment}/vote", contentHandler::handleCommentVote);
            javalinConfig.routes.delete("/api/v2/comments/{comment}/vote", contentHandler::handleCommentVote);
            javalinConfig.routes.post("/api/v2/comments/{comment}/pin", contentHandler::handleCommentPin);
            javalinConfig.routes.delete("/api/v2/comments/{comment}/pin", contentHandler::handleCommentPin);
            javalinConfig.routes.get("/api/v2/news", contentHandler::handleNewsList);
            javalinConfig.routes.put("/api/v2/news", contentHandler::handleNewsPut);
            javalinConfig.routes.get("/api/v2/news/{news}", contentHandler::handleNewsGet);
            javalinConfig.routes.delete("/api/v2/news/{news}", contentHandler::handleNewsDelete);
            javalinConfig.routes.get("/api/v2/changelog", contentHandler::handleChangelogList);
            javalinConfig.routes.put("/api/v2/changelog", contentHandler::handleChangelogPut);
            javalinConfig.routes.get("/api/v2/changelog/{stream}/{version}", contentHandler::handleChangelogBuild);
            javalinConfig.routes.delete("/api/v2/changelog/{stream}/{version}", contentHandler::handleChangelogDelete);
            javalinConfig.routes.put("/api/v2/wiki", contentHandler::handleWikiPut);
            javalinConfig.routes.delete("/api/v2/wiki", contentHandler::handleWikiDelete);
            javalinConfig.routes.get("/api/v2/wiki/{locale}", contentHandler::handleWikiList);
            javalinConfig.routes.get("/api/v2/wiki/{locale}/<path>", contentHandler::handleWikiGet);
            javalinConfig.routes.get("/api/v2/seasonal-backgrounds", miscHandler);
            javalinConfig.routes.get("/api/v1/banner/{file}", miscHandler);
            javalinConfig.routes.get("/a/{id}", miscHandler);
            javalinConfig.routes.get("/avatar/{id}", miscHandler);

            // Last, so that a plugin can never take over a route of the server
            plugins.registerRoutes(javalinConfig);
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            logger.info("Shutting down lazer.jar...");
            crossServerBridge.shutdown();
            dailyChallengeService.shutdown();
            settingsReader.shutdownNow();
            databaseManager.beatmaps().stopFetchingDetails();
            notificationHub.shutdown();
            spectatorHub.shutdown();
            metadataHub.shutdown();
            multiplayerHub.shutdown();
            app.stop();
            roomStore.shutdown();
            plugins.stop();
            tokenStore.close();
            databaseManager.close();
        }));

        // The game client learns about the daily challenge from the metadata hub, not from the room list
        dailyChallengeService.setListener(metadataHub::setDailyChallenge);
        metadataHub.setMultiplayerManager(multiplayerManager);
        multiplayerManager.setScoreSetListener(metadataHub::onRoomScoreSet);
        meHandler.setLocationReporter(crossServerBridge::publishLocation);
        crossServerBridge.start();
        dailyChallengeService.start();
        app.start(config.port);
        plugins.scheduleJobs();
        logger.info("lazer.jar started successfully on port {}", config.port);
    }
}
