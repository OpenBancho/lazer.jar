package com.osuserverlist.lazer.handlers.users;

import com.osuserverlist.lazer.database.UserRepository;

import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import com.osuserverlist.lazer.online.OnlineManager;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class UserHandler implements Handler {
    private final DatabaseManager databaseManager;
    private final OnlineManager onlineManager;
    private final ServerConfig config;

    public UserHandler(DatabaseManager databaseManager, OnlineManager onlineManager, ServerConfig config) {
        this.databaseManager = databaseManager;
        this.onlineManager = onlineManager;
        this.config = config;
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        String userIdParam = ctx.pathParamMap().get("user_id");
        if (userIdParam == null || userIdParam.isBlank()) {
            ctx.status(404).json(Map.of("error", "user_not_found"));
            return;
        }

        User user = null;
        if (userIdParam.matches("^\\d+$")) {
            try {
                user = databaseManager.users().findUserById(Integer.parseInt(userIdParam));
            } catch (NumberFormatException ignored) {}
        } else {
            user = databaseManager.users().findUserByName(userIdParam.replaceFirst("^@", ""));
        }

        if (user == null) {
            ctx.status(404).json(Map.of("error", "user_not_found"));
            return;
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

        boolean isOnline = onlineManager.isUserOnline(user.id);
        int followerCount = databaseManager.users().findFollowerCount(user.id);
        UserRepository.ScoreCounts scoreCounts = databaseManager.users().findScoreCounts(user.id, mode);
        Map<String, Object> resp = UserResponseBuilder.buildUserResponse(user, stats, mode, config, followerCount, scoreCounts, isOnline);
        ProfileExtras.enrich(resp, user, stats, mode);
        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    public void handleLookup(@NotNull Context ctx) {
        List<String> idsParam = ctx.queryParams("ids[]");
        if (idsParam.isEmpty()) {
            idsParam = ctx.queryParams("ids");
        }
        if (idsParam.isEmpty() && ctx.queryParam("ids") != null) {
            idsParam = List.of(ctx.queryParam("ids").split(","));
        }

        int mode = -1;
        String rulesetParam = ctx.queryParam("ruleset_id");
        if (rulesetParam != null && !rulesetParam.isBlank()) {
            try {
                mode = Integer.parseInt(rulesetParam);
            } catch (NumberFormatException ignored) {}
        }

        List<Map<String, Object>> usersList = new ArrayList<>();
        int count = 0;
        for (String idStr : idsParam) {
            if (count >= 50) break;
            count++;
            try {
                int id = Integer.parseInt(idStr.trim());
                User user = databaseManager.users().findUserById(id);
                if (user != null) {
                    int userMode = (mode >= 0) ? mode : user.preferredMode;
                    UserStatistics stats = databaseManager.users().findUserStats(user.id, userMode);
                    if (stats == null) {
                        stats = new UserStatistics();
                        stats.id = user.id;
                        stats.mode = userMode;
                    }
                    boolean isOnline = onlineManager.isUserOnline(user.id);
                    int followers = databaseManager.users().findFollowerCount(user.id);
                    UserRepository.ScoreCounts sc = databaseManager.users().findScoreCounts(user.id, userMode);
                    usersList.add(UserResponseBuilder.buildUserResponse(user, stats, userMode, config, followers, sc, isOnline));
                }
            } catch (NumberFormatException ignored) {}
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("users", usersList);
        ctx.status(200).json(resp);
    }
}
