package com.osuserverlist.lazer.handlers.users;

import com.osuserverlist.lazer.database.UserRepository;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;

public class MeHandler implements Handler {
    private final AuthService authService;
    private final DatabaseManager databaseManager;
    private final ServerConfig config;
    /** Gets the player and their address when the country of the player is not known yet. */
    private BiConsumer<Integer, String> locationReporter = (userId, ip) -> { };

    public MeHandler(AuthService authService, DatabaseManager databaseManager, ServerConfig config) {
        this.authService = authService;
        this.databaseManager = databaseManager;
        this.config = config;
    }

    public void setLocationReporter(BiConsumer<Integer, String> locationReporter) {
        this.locationReporter = locationReporter;
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        String authHeader = ctx.header("Authorization");
        if (authHeader == null || !authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            sendUnauthorized(ctx, "Missing or invalid Authorization header.");
            return;
        }

        // The game asks for this first after logging in, and shows the answer in the login window.
        String outdated = config.outdated(ctx.header("x-api-version"));
        if (outdated != null) {
            ctx.status(403).json(Map.of("error", outdated));
            return;
        }

        String token = authHeader.substring(7).trim();
        TokenStore.TokenData tokenData = authService.resolveUnverifiedToken(token);
        if (tokenData == null) {
            sendUnauthorized(ctx, "Invalid or expired access token.");
            return;
        }

        User user = databaseManager.users().findUserById(tokenData.userId);
        if (user == null) {
            sendUnauthorized(ctx, "User not found.");
            return;
        }

        if (user.country == null || user.country.isBlank() || user.country.equalsIgnoreCase("xx")) {
            String ip = ctx.header("X-Real-IP");
            locationReporter.accept(user.id, ip == null || ip.isBlank() ? ctx.ip() : ip.trim());
        }

        String rulesetParam = ctx.pathParamMap().get("ruleset");
        int mode = user.preferredMode;
        if (rulesetParam != null && !rulesetParam.isBlank()) {
            mode = UserResponseBuilder.parseMode(rulesetParam);
        }

        UserStatistics stats = databaseManager.users().findUserStats(user.id, mode);
        if (stats == null) {
            stats = new UserStatistics();
            stats.id = user.id;
            stats.mode = mode;
        }

        int followerCount = databaseManager.users().findFollowerCount(user.id);
        UserRepository.ScoreCounts scoreCounts = databaseManager.users().findScoreCounts(user.id, mode);
        Map<String, Object> resp = UserResponseBuilder.buildUserResponse(user, stats, mode, config, followerCount, scoreCounts, true);
        ProfileExtras.enrich(resp, user, stats, mode);
        if (tokenData.awaitingCode) resp.put("session_verification_method", "totp");
        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    /** PUT /api/v2/me/options: the settings the game keeps on the server. Answers like GET /me. */
    public void handleOptions(@NotNull Context ctx) throws Exception {
        User user = authService.caller(ctx);
        if (user == null) {
            sendUnauthorized(ctx, "Invalid or expired access token.");
            return;
        }
        JsonNode friendsOnly;
        try {
            friendsOnly = new ObjectMapper().readTree(ctx.body()).path("user").path("pm_friends_only");
        } catch (JsonProcessingException e) {
            ctx.status(422).json(Map.of("error", "Invalid JSON"));
            return;
        }
        if (friendsOnly.isBoolean()) databaseManager.users().setPmFriendsOnly(user.id, friendsOnly.asBoolean());
        handle(ctx);
    }

    private void sendUnauthorized(Context ctx, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("error", "unauthorized");
        error.put("message", message);
        ctx.status(401);
        ctx.contentType("application/json");
        ctx.json(error);
    }
}
