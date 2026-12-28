package com.osuserverlist.lazer.handlers.users;

import com.osuserverlist.lazer.database.UserRepository;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import com.osuserverlist.lazer.online.OnlineManager;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class RelationshipsHandler implements Handler {
    private final AuthService authService;
    private final DatabaseManager databaseManager;
    private final OnlineManager onlineManager;
    private final ServerConfig config;
    private volatile com.osuserverlist.lazer.handlers.chat.NotificationsHandler notificationsHandler;

    public RelationshipsHandler(AuthService authService, DatabaseManager databaseManager, OnlineManager onlineManager, ServerConfig config) {
        this.authService = authService;
        this.databaseManager = databaseManager;
        this.onlineManager = onlineManager;
        this.config = config;
    }

    public void setNotificationsHandler(com.osuserverlist.lazer.handlers.chat.NotificationsHandler handler) {
        this.notificationsHandler = handler;
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        TokenStore.TokenData tokenData = resolveToken(ctx);
        if (tokenData == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        onlineManager.markUserActive(tokenData.userId);

        if (ctx.path().endsWith("/friends")) {
            List<Integer> friends = databaseManager.users().findFriendUserIds(tokenData.userId);
            java.util.Set<Integer> reverseFriends = new java.util.HashSet<>(databaseManager.users().findReverseFriendUserIds(tokenData.userId));
            List<Map<String, Object>> result = new ArrayList<>();
            for (int id : friends) {
                User user = databaseManager.users().findUserById(id);
                if (user != null && AuthService.isRestricted(user)) continue;
                Map<String, Object> targetMap = buildTarget(user);

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("target_id", id);
                item.put("relation_type", "friend");
                item.put("mutual", reverseFriends.contains(id));
                item.put("target", targetMap);
                result.add(item);
            }
            ctx.status(200).json(result);
            return;
        }

        if (ctx.path().endsWith("/blocks")) {
            List<Integer> blocks = databaseManager.users().findBlockedUserIds(tokenData.userId);
            List<Map<String, Object>> result = new ArrayList<>();
            for (int id : blocks) {
                User user = databaseManager.users().findUserById(id);
                Map<String, Object> targetMap = buildTarget(user);

                Map<String, Object> item = new LinkedHashMap<>();
                item.put("target_id", id);
                item.put("relation_type", "block");
                item.put("mutual", false);
                item.put("target", targetMap);
                result.add(item);
            }
            ctx.status(200).json(result);
            return;
        }

        ctx.status(200).json(Collections.emptyList());
    }

    public void handleAddFriend(@NotNull Context ctx) {
        modifyRelation(ctx, "friend", true);
    }

    public void handleRemoveFriend(@NotNull Context ctx) {
        modifyRelation(ctx, "friend", false);
    }

    public void handleAddBlock(@NotNull Context ctx) {
        modifyRelation(ctx, "block", true);
    }

    public void handleRemoveBlock(@NotNull Context ctx) {
        modifyRelation(ctx, "block", false);
    }

    private void modifyRelation(Context ctx, String type, boolean add) {
        TokenStore.TokenData tokenData = resolveToken(ctx);
        if (tokenData == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }
        int targetId = add ? parseTargetId(ctx) : parsePathTargetId(ctx);
        if (targetId <= 0 || targetId == tokenData.userId) {
            ctx.status(422).json(Map.of("error", "Invalid target"));
            return;
        }
        User target = databaseManager.users().findUserById(targetId);
        if (add && target == null) {
            ctx.status(404).json(Map.of("error", "User not found"));
            return;
        }
        if (add) {
            if (!databaseManager.users().setRelationship(tokenData.userId, targetId, type)) {
                ctx.status(500).json(Map.of("error", "Database error"));
                return;
            }
            var nh = this.notificationsHandler;
            if (nh != null && "friend".equals(type)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("user_id", tokenData.userId);
                details.put("username", tokenData.username);
                nh.createAndPush(targetId, "user_follow", "social", details);
            }
            boolean mutual = "friend".equals(type) && databaseManager.users().findReverseFriendUserIds(tokenData.userId).contains(targetId);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("target_id", targetId);
            item.put("relation_type", type);
            item.put("mutual", mutual);
            item.put("target", buildTarget(target));
            Map<String, Object> answer = new LinkedHashMap<>(item);
            answer.put("user_relation", item); // where the game looks for it
            ctx.status(200).json(answer);
        } else {
            databaseManager.users().removeRelationship(tokenData.userId, targetId, type);
            ctx.status(204);
        }
    }

    private TokenStore.TokenData resolveToken(Context ctx) {
        String authHeader = ctx.header("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return authService.resolveToken(authHeader.substring(7).trim());
        }
        return null;
    }

    private Map<String, Object> buildTarget(User user) {
        if (user == null) return null;
        UserStatistics stats = databaseManager.users().findUserStats(user.id, user.preferredMode);
        if (stats == null) {
            stats = new UserStatistics();
            stats.id = user.id;
            stats.mode = user.preferredMode;
        }
        boolean isOnline = onlineManager.isUserOnline(user.id);
        int followers = databaseManager.users().findFollowerCount(user.id);
        UserRepository.ScoreCounts sc = databaseManager.users().findScoreCounts(user.id, user.preferredMode);
        return UserResponseBuilder.buildUserResponse(user, stats, user.preferredMode, config, followers, sc, isOnline);
    }

    private static int parsePathTargetId(Context ctx) {
        try {
            return Integer.parseInt(ctx.pathParam("target").trim());
        } catch (Exception e) {
            return -1;
        }
    }

    private static int parseTargetId(Context ctx) {
        String raw = ctx.formParam("target");
        if (raw == null || raw.isBlank()) raw = ctx.queryParam("target");
        if (raw == null || raw.isBlank()) {
            try {
                com.fasterxml.jackson.databind.JsonNode body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(ctx.body());
                if (body != null && body.has("target")) raw = body.get("target").asText();
            } catch (Exception ignored) {}
        }
        try {
            return raw == null ? -1 : Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
