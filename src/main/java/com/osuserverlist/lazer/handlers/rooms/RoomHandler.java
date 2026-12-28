package com.osuserverlist.lazer.handlers.rooms;

import com.osuserverlist.lazer.database.ScoreRepository;

import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.plugin.api.ScoreAttempt;
import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.calculators.ScoreSimulator;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.ScoreDetails;
import com.osuserverlist.lazer.models.MultiplayerRoomData.*;
import com.osuserverlist.lazer.models.ScoreRecord;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import com.osuserverlist.lazer.online.OnlineManager;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.*;

public class RoomHandler implements Handler {
    private static final Logger logger = LoggerFactory.getLogger(RoomHandler.class);
    private static final DateTimeFormatter ISO_FORMATTER = DateTimeFormatter.ISO_INSTANT;
    private static final ObjectMapper mapper = new ObjectMapper();

    private final AuthService authService;
    private final DatabaseManager databaseManager;
    private final MultiplayerManager multiplayerManager;
    private final OnlineManager onlineManager;
    private final ServerConfig config;
    private final com.osuserverlist.lazer.signalr.SpectatorHub spectatorHub;

    private final RoomResponseMapper responseMapper;

    public RoomHandler(AuthService authService, DatabaseManager databaseManager,
                       MultiplayerManager multiplayerManager, OnlineManager onlineManager, ServerConfig config,
                       com.osuserverlist.lazer.signalr.SpectatorHub spectatorHub) {
        this.authService = authService;
        this.databaseManager = databaseManager;
        this.multiplayerManager = multiplayerManager;
        this.onlineManager = onlineManager;
        this.config = config;
        this.spectatorHub = spectatorHub;
        this.responseMapper = new RoomResponseMapper(databaseManager, multiplayerManager, onlineManager, config);
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        handleGetRooms(ctx);
    }

    public void handleGetRooms(@NotNull Context ctx) {
        String mode = ctx.queryParam("mode"); // "open", "ended", "participated", "owned", "all"
        String category = ctx.queryParam("category"); // "realtime", "normal", "daily_challenge", "spotlight"
        String status = ctx.queryParam("status");

        if (mode == null || mode.isBlank()) mode = "open";
        if (category == null || category.isBlank()) category = "normal";

        int userId = resolveUserId(ctx);

        List<Room> rooms = multiplayerManager.getRooms(category, mode, status, userId);
        List<Map<String, Object>> resp = new ArrayList<>();
        for (Room r : rooms) {
            resp.add(formatRoom(r, userId, false));
        }

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    public void handleCreateRoom(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        String name = "Multiplayer Room";
        String password = "";
        int matchType = 0; // 0 = Playlists, 1 = HeadToHead
        int queueMode = 0; // 0 = HostOnly
        Integer duration = 30;
        Integer maxAttempts = null;
        boolean autoSkip = false;
        long autoStartDurationMs = 0;
        String category = "normal";
        List<PlaylistItem> playlistItems = new ArrayList<>();

        try {
            JsonNode body = mapper.readTree(ctx.body());
            if (body != null) {
                if (body.hasNonNull("name")) name = body.get("name").asText();
                if (body.hasNonNull("password")) password = body.get("password").asText();
                if (body.hasNonNull("category")) category = body.get("category").asText();
                if (body.hasNonNull("type")) matchType = RoomResponseMapper.parseMatchType(body.get("type").asText());
                if (body.hasNonNull("queue_mode")) queueMode = RoomResponseMapper.parseQueueMode(body.get("queue_mode").asText());
                if (body.has("duration") && !body.get("duration").isNull()) duration = body.get("duration").asInt();
                if (body.has("max_attempts") && !body.get("max_attempts").isNull()) maxAttempts = body.get("max_attempts").asInt();
                if (body.hasNonNull("auto_skip")) autoSkip = body.get("auto_skip").asBoolean();
                if (body.hasNonNull("auto_start_duration")) autoStartDurationMs = body.get("auto_start_duration").asLong() * 1000L;

                JsonNode playlistNode = body.get("playlist");
                if (playlistNode != null && playlistNode.isArray() && playlistNode.size() > 0) {
                    for (JsonNode itemNode : playlistNode) {
                        PlaylistItem item = new PlaylistItem();
                        if (itemNode.hasNonNull("beatmap_id")) item.beatmapId = itemNode.get("beatmap_id").asInt();
                        if (itemNode.hasNonNull("ruleset_id")) item.rulesetId = itemNode.get("ruleset_id").asInt();
                        if (itemNode.hasNonNull("beatmap_checksum")) item.beatmapChecksum = itemNode.get("beatmap_checksum").asText();
                        if (itemNode.hasNonNull("freestyle")) item.freestyle = itemNode.get("freestyle").asBoolean();
                        if (itemNode.has("required_mods") && itemNode.get("required_mods").isArray()) {
                            for (JsonNode m : itemNode.get("required_mods")) {
                                item.requiredMods.add(mapper.convertValue(m, Map.class));
                            }
                        }
                        if (itemNode.has("allowed_mods") && itemNode.get("allowed_mods").isArray()) {
                            for (JsonNode m : itemNode.get("allowed_mods")) {
                                item.allowedMods.add(mapper.convertValue(m, Map.class));
                            }
                        }
                        playlistItems.add(item);
                    }
                }
            }
        } catch (Exception e) {
            logger.debug("Failed to parse create room body: {}", e.getMessage());
        }

        // Players may only open ordinary rooms (the daily challenge and spotlights belong to the server).
        if (!"normal".equalsIgnoreCase(category) && !"realtime".equalsIgnoreCase(category)) {
            category = "normal";
        }
        // Every playlist has an end: the game offers three months at most
        duration = Math.clamp(duration, 1, 93 * 24 * 60);
        if (name.length() > 100) name = name.substring(0, 100);
        if (password.length() > 64) password = password.substring(0, 64);
        if (playlistItems.size() > 50) playlistItems = new ArrayList<>(playlistItems.subList(0, 50));

        long openOwned = multiplayerManager.getRooms("all", "owned", null, userId).stream().filter(r -> !r.isEnded()).count();
        if (openOwned >= 5) {
            ctx.status(429).json(Map.of("error", "You already host too many open rooms"));
            return;
        }

        Room room = multiplayerManager.createRoom(userId, name, password, matchType, queueMode,
                duration, maxAttempts, playlistItems, category);
        room.settings.autoSkip = autoSkip;
        room.settings.autoStartDurationMs = autoStartDurationMs;

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(formatRoom(room, userId, true));
    }

    public void handleGetRoom(@NotNull Context ctx) {
        String idParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(idParam);
        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }

        int userId = resolveUserId(ctx);
        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(formatRoom(room, userId, true));
    }

    public void handleDeleteRoom(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        String idParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(idParam);
        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }

        if (room.hostUserId != userId) {
            ctx.status(403).json(Map.of("error", "You cannot end this room"));
            return;
        }

        multiplayerManager.closeRoom(roomId, userId);
        ctx.status(200).json(Map.of("success", true));
    }

    public void handleJoinRoom(@NotNull Context ctx) {
        int authUserId = resolveUserId(ctx);
        if (authUserId <= 0) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        String idParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(idParam);

        String password = ctx.queryParam("password");
        if (password == null) {
            try {
                JsonNode body = mapper.readTree(ctx.body());
                if (body != null && body.hasNonNull("password")) password = body.get("password").asText();
            } catch (Exception ignored) {}
        }

        Room room = multiplayerManager.isPartOfMatch(roomId, authUserId) ? null : multiplayerManager.joinRoom(roomId, authUserId, password);
        if (room == null) {
            ctx.status(403).json(Map.of("error", "Cannot join room (incorrect password, room full, or room closed)"));
            return;
        }

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(formatRoom(room, authUserId, true));
    }

    public void handleLeaveRoom(@NotNull Context ctx) {
        int authUserId = resolveUserId(ctx);
        String idParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(idParam);

        if (authUserId > 0 && !multiplayerManager.isPartOfMatch(roomId, authUserId)) {
            multiplayerManager.leaveRoom(roomId, authUserId);
        }
        ctx.status(200).json(Map.of("success", true));
    }

    public void handleGetLeaderboard(@NotNull Context ctx) {
        String idParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(idParam);
        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }

        int currentUserId = resolveUserId(ctx);
        List<RoomUserAttemptStats> list = multiplayerManager.getRoomLeaderboard(roomId);
        List<Map<String, Object>> leaderboardResp = new ArrayList<>();
        Map<String, Object> userScoreResp = null;

        for (int i = 0; i < list.size(); i++) {
            RoomUserAttemptStats stats = list.get(i);
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("id", (long) stats.userId);
            entry.put("user_id", stats.userId);
            entry.put("room_id", roomId);
            entry.put("total_score", stats.totalScore);
            entry.put("completed", stats.completed);
            entry.put("total_attempts", stats.attempts);
            entry.put("attempts", stats.attempts);
            entry.put("accuracy", stats.totalAccuracy);
            entry.put("max_combo", stats.maxCombo);
            entry.put("pp", (double) stats.totalPp);
            entry.put("position", i + 1);

            User u = databaseManager.users().findUserById(stats.userId);
            if (u != null) {
                UserStatistics uStats = databaseManager.users().findUserStats(u.id, u.preferredMode);
                if (uStats == null) {
                    uStats = new UserStatistics();
                    uStats.id = u.id;
                }
                entry.put("user", UserResponseBuilder.buildUserResponse(u, uStats, u.preferredMode, config,
                        databaseManager.users().findFollowerCount(u.id),
                        databaseManager.users().findScoreCounts(u.id, u.preferredMode),
                        onlineManager.isUserOnline(u.id)));
            } else {
                entry.put("user", null);
            }

            leaderboardResp.add(entry);
            if (currentUserId > 0 && stats.userId == currentUserId) {
                userScoreResp = entry;
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("leaderboard", leaderboardResp);
        resp.put("user_score", userScoreResp);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    public void handleGetRoomEvents(@NotNull Context ctx) {
        String idParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(idParam);
        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }

        int limit = 100;
        String limitParam = ctx.queryParam("limit");
        if (limitParam != null) {
            try { limit = Integer.parseInt(limitParam); } catch (NumberFormatException ignored) {}
        }
        Integer after = null;
        if (ctx.queryParam("after") != null) {
            try { after = Integer.parseInt(ctx.queryParam("after")); } catch (NumberFormatException ignored) {}
        }
        Integer before = null;
        if (ctx.queryParam("before") != null) {
            try { before = Integer.parseInt(ctx.queryParam("before")); } catch (NumberFormatException ignored) {}
        }

        List<RoomEvent> events = multiplayerManager.getRoomEvents(roomId, after, before, limit);
        Set<Integer> userIds = new LinkedHashSet<>();
        Set<Integer> beatmapIds = new LinkedHashSet<>();
        Map<Long, PlaylistItem> playlistItemMap = new LinkedHashMap<>();

        List<Map<String, Object>> eventResps = new ArrayList<>();
        long firstEventId = 0;
        long lastEventId = 0;

        for (RoomEvent ev : events) {
            Map<String, Object> evMap = new LinkedHashMap<>();
            evMap.put("id", ev.id);
            evMap.put("room_id", ev.roomId);
            evMap.put("user_id", ev.userId);
            evMap.put("playlist_item_id", ev.playlistItemId);
            evMap.put("type", ev.type);
            evMap.put("created_at", ISO_FORMATTER.format(Instant.ofEpochMilli(ev.createdAt)));
            evMap.put("details", ev.details);
            eventResps.add(evMap);

            if (ev.userId != null && ev.userId > 0) userIds.add(ev.userId);
            if (ev.playlistItemId != null && ev.playlistItemId > 0) {
                for (PlaylistItem pl : room.playlist) {
                    if (pl.id == ev.playlistItemId) {
                        playlistItemMap.put(pl.id, pl);
                        if (pl.beatmapId > 0) beatmapIds.add(pl.beatmapId);
                        break;
                    }
                }
            }

            if (firstEventId == 0 || ev.id < firstEventId) firstEventId = ev.id;
            if (ev.id > lastEventId) lastEventId = ev.id;
        }

        // Add room host and users
        if (room.hostUserId > 0) userIds.add(room.hostUserId);
        for (int uid : room.recentParticipants) userIds.add(uid);

        List<Map<String, Object>> userResps = new ArrayList<>();
        for (int uid : userIds) {
            User u = databaseManager.users().findUserById(uid);
            if (u != null) {
                UserStatistics uStats = databaseManager.users().findUserStats(u.id, u.preferredMode);
                if (uStats == null) {
                    uStats = new UserStatistics();
                    uStats.id = u.id;
                }
                userResps.add(UserResponseBuilder.buildUserResponse(u, uStats, u.preferredMode, config,
                        databaseManager.users().findFollowerCount(u.id),
                        databaseManager.users().findScoreCounts(u.id, u.preferredMode),
                        onlineManager.isUserOnline(u.id)));
            }
        }

        List<Map<String, Object>> beatmapResps = new ArrayList<>();
        List<Map<String, Object>> beatmapsetResps = new ArrayList<>();
        Set<Integer> setIds = new HashSet<>();

        for (int bId : beatmapIds) {
            BeatmapRecord br = databaseManager.beatmaps().findBeatmapById(bId);
            if (br != null) {
                beatmapResps.add(responseMapper.formatBeatmap(br));
                if (!setIds.contains(br.setId)) {
                    setIds.add(br.setId);
                    beatmapsetResps.add(responseMapper.formatBeatmapset(br));
                }
            }
        }

        List<Map<String, Object>> playlistItemResps = new ArrayList<>();
        for (PlaylistItem item : (playlistItemMap.isEmpty() ? room.playlist : playlistItemMap.values())) {
            playlistItemResps.add(responseMapper.formatPlaylistItem(item));
        }

        int currentUserId = resolveUserId(ctx);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("beatmaps", beatmapResps);
        resp.put("beatmapsets", beatmapsetResps);
        resp.put("current_playlist_item_id", room.settings.playlistItemId);
        resp.put("events", eventResps);
        resp.put("first_event_id", firstEventId);
        resp.put("last_event_id", lastEventId);
        resp.put("playlist_items", playlistItemResps);
        resp.put("room", formatRoom(room, currentUserId, true));
        resp.put("user", userResps);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    public void handleGetPlaylistScores(@NotNull Context ctx) {
        String roomIdParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(roomIdParam);
        String playlistIdParam = ctx.pathParam("playlist_id");
        long playlistItemId = RoomResponseMapper.parseLongSafe(playlistIdParam);

        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }

        int currentUserId = resolveUserId(ctx);
        List<Map<String, Object>> scores = new ArrayList<>();
        Map<String, Object> userScore = null;
        for (Map<String, Object> stored : multiplayerManager.getPlaylistScores(roomId, playlistItemId)) {
            Map<String, Object> score = new LinkedHashMap<>(stored);
            score.put("position", scores.size() + 1);
            scores.add(score);
            if (currentUserId > 0 && scoreUserId(score) == currentUserId) userScore = score;
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("scores", scores);
        resp.put("total", scores.size());
        resp.put("cursor", null);
        resp.put("params", Map.of("limit", 50, "sort", "score_desc"));
        resp.put("user_score", userScore);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    /** GET /api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/users/{user_id} */
    public void handleGetUserPlaylistScore(@NotNull Context ctx) {
        long roomId = RoomResponseMapper.parseLongSafe(ctx.pathParam("room_id"));
        long playlistItemId = RoomResponseMapper.parseLongSafe(ctx.pathParam("playlist_id"));
        String userKey = ctx.pathParam("user_id");

        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }
        User target = authService.publicUser(ctx, userKey);
        if (target == null) {
            ctx.status(404).json(Map.of("error", "User not found"));
            return;
        }

        List<Map<String, Object>> scores = multiplayerManager.getPlaylistScores(roomId, playlistItemId);
        for (Map<String, Object> sc : scores) {
            if (scoreUserId(sc) == target.id && sc.get("id") instanceof Number id) {
                ctx.status(200).json(scoreWithNeighbours(scores, id.longValue()));
                return;
            }
        }
        ctx.status(404).json(Map.of("error", "Score not found"));
    }

    /** GET /api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/{score_id} */
    public void handleGetPlaylistScore(@NotNull Context ctx) {
        long roomId = RoomResponseMapper.parseLongSafe(ctx.pathParam("room_id"));
        long playlistItemId = RoomResponseMapper.parseLongSafe(ctx.pathParam("playlist_id"));
        Map<String, Object> score = scoreWithNeighbours(multiplayerManager.getPlaylistScores(roomId, playlistItemId),
                RoomResponseMapper.parseLongSafe(ctx.pathParam("score_id")));
        if (score == null) {
            ctx.status(404).json(Map.of("error", "Score not found"));
            return;
        }
        ctx.status(200).json(score);
    }

    /** A score as the results screen of the game wants it: with its place and the scores next to it. Null when it is not there. */
    static Map<String, Object> scoreWithNeighbours(List<Map<String, Object>> scores, long scoreId) {
        Map<String, Object> around = sliceAround(scores, scoreId, 10);
        if (around == null) return null;
        int position = (int) around.get("position");
        Map<String, Object> score = new LinkedHashMap<>(scores.get(position - 1));
        score.put("position", position);
        score.put("scores_around", Map.of("higher", around.get("higher"), "lower", around.get("lower")));
        return score;
    }

    /** GET /api/v2/rooms/{room_id}/playlist/{playlist_id}/scores/{score_id}/around */
    public void handleGetPlaylistScoresAround(@NotNull Context ctx) {
        long roomId = RoomResponseMapper.parseLongSafe(ctx.pathParam("room_id"));
        long playlistItemId = RoomResponseMapper.parseLongSafe(ctx.pathParam("playlist_id"));
        long scoreId = RoomResponseMapper.parseLongSafe(ctx.pathParam("score_id"));

        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }

        int limit = 2;
        String limitParam = ctx.queryParam("limit");
        if (limitParam != null && !limitParam.isBlank()) {
            try {
                limit = Math.max(1, Math.min(Integer.parseInt(limitParam.trim()), 25));
            } catch (NumberFormatException ignored) {}
        }

        List<Map<String, Object>> scores = multiplayerManager.getPlaylistScores(roomId, playlistItemId);
        Map<String, Object> resp = sliceAround(scores, scoreId, limit);
        if (resp == null) {
            ctx.status(404).json(Map.of("error", "Score not found"));
            return;
        }
        ctx.status(200).json(resp);
    }

    public static Map<String, Object> sliceAround(List<Map<String, Object>> scores, long scoreId, int sideLimit) {
        int idx = -1;
        for (int i = 0; i < scores.size(); i++) {
            Object idObj = scores.get(i).get("id");
            if (idObj instanceof Number n && n.longValue() == scoreId) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return null;

        int side = Math.max(1, sideLimit);
        int higherFrom = Math.max(0, idx - side);
        int lowerTo = Math.min(scores.size(), idx + 1 + side);

        List<Map<String, Object>> higherScores = new ArrayList<>(scores.subList(higherFrom, idx));
        List<Map<String, Object>> lowerScores = new ArrayList<>(scores.subList(idx + 1, lowerTo));

        Map<String, Object> higher = new LinkedHashMap<>();
        higher.put("scores", higherScores);
        higher.put("total", idx);
        higher.put("cursor", null);
        higher.put("params", Map.of("limit", side, "sort", "score_desc"));

        Map<String, Object> lower = new LinkedHashMap<>();
        lower.put("scores", lowerScores);
        lower.put("total", scores.size() - idx - 1);
        lower.put("cursor", null);
        lower.put("params", Map.of("limit", side, "sort", "score_desc"));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("position", idx + 1);
        resp.put("score_id", scoreId);
        resp.put("higher", higher);
        resp.put("lower", lower);
        return resp;
    }

    private static int scoreUserId(Map<String, Object> score) {
        if (score.get("user") instanceof Map<?, ?> uMap && uMap.get("id") instanceof Number n) return n.intValue();
        if (score.get("user_id") instanceof Number n) return n.intValue();
        return -1;
    }

    public void handleCreateScoreToken(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        String roomIdParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(roomIdParam);
        String playlistIdParam = ctx.pathParam("playlist_id");
        long playlistItemId = RoomResponseMapper.parseLongSafe(playlistIdParam);

        Room room = multiplayerManager.getRoom(roomId);
        if (room == null) {
            ctx.status(404).json(Map.of("error", "Room not found"));
            return;
        }

        // A password-protected room is closed to people who have not joined it (joining checks the password).
        boolean hasPassword = room.settings.password != null && !room.settings.password.isBlank();
        if (hasPassword && !room.users.containsKey(userId)) {
            ctx.status(403).json(Map.of("error", "Join the room first"));
            return;
        }

        // Enforce maxAttempts before issuing a score token
        if (room.maxAttempts != null && room.maxAttempts > 0) {
            RoomUserAttemptStats stats = multiplayerManager.getUserRoomAttempts(roomId, userId);
            if (stats != null && stats.attempts >= room.maxAttempts) {
                ctx.status(403).json(Map.of("error", "Maximum attempts reached"));
                return;
            }
        }

        PlaylistItem item = null;
        for (PlaylistItem it : room.playlist) {
            if (it.id == playlistItemId) {
                item = it;
                break;
            }
        }
        if (item == null) {
            item = room.getCurrentPlaylistItem();
        }

        int beatmapId = (item != null && item.beatmapId > 0) ? item.beatmapId : 1;
        int rulesetId = (item != null) ? item.rulesetId : 0;
        String checksum = (item != null && item.beatmapChecksum != null) ? item.beatmapChecksum : "";

        String playedHash = ctx.formParam("beatmap_hash");
        if (item != null && !item.freestyle && playedHash != null && !checksum.isBlank() && !playedHash.equalsIgnoreCase(checksum)) {
            ctx.status(422).json(Map.of("error", "invalid or missing beatmap_hash"));
            return;
        }

        RoomScoreToken token = multiplayerManager.createScoreToken(roomId, playlistItemId, userId, beatmapId, rulesetId, checksum);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("id", token.id);
        resp.put("token", token.token);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(resp);
    }

    @SuppressWarnings("unchecked")
    public void handleSubmitScore(@NotNull Context ctx) {
        int userId = resolveUserId(ctx);
        if (userId <= 0) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }

        String roomIdParam = ctx.pathParam("room_id");
        long roomId = RoomResponseMapper.parseLongSafe(roomIdParam);
        String playlistIdParam = ctx.pathParam("playlist_id");
        long playlistItemId = RoomResponseMapper.parseLongSafe(playlistIdParam);
        String tokenParam = ctx.pathParam("token");
        long tokenId = RoomResponseMapper.parseLongSafe(tokenParam);

        RoomScoreToken token = multiplayerManager.consumeScoreToken(tokenId);
        if (token == null || token.userId != userId || token.roomId != roomId) {
            ctx.status(404).json(Map.of("error", "Score token not found or invalid"));
            return;
        }

        User user = databaseManager.users().findUserById(userId);
        if (user == null) {
            ctx.status(404).json(Map.of("error", "User not found"));
            return;
        }

        Room room = multiplayerManager.getRoom(roomId);
        if (room != null && room.maxAttempts != null && room.maxAttempts > 0) {
            RoomUserAttemptStats stats = multiplayerManager.getUserRoomAttempts(roomId, userId);
            if (stats != null && stats.attempts >= room.maxAttempts) {
                ctx.status(403).json(Map.of("error", "Maximum attempts reached"));
                return;
            }
        }

        Map<String, Object> body;
        try {
            body = mapper.readValue(ctx.body(), Map.class);
        } catch (Exception e) {
            ctx.status(400).json(Map.of("error", "Malformed score submission body"));
            return;
        }

        String bodySha256 = sha256Hex(ctx.bodyAsBytes());

        long totalScore = RoomResponseMapper.getLong(body, "total_score", 0L);
        long totalScoreWithoutMods = RoomResponseMapper.getLong(body, "total_score_without_mods", totalScore);
        float accuracy = RoomResponseMapper.getFloat(body, "accuracy", 1.0f);
        int maxCombo = RoomResponseMapper.getInt(body, "max_combo", 0);
        float pp = RoomResponseMapper.getFloat(body, "pp", 0.0f);
        String rank = RoomResponseMapper.getString(body, "rank", "D");
        boolean passed = RoomResponseMapper.getBoolean(body, "passed", true);
        int rulesetId = RoomResponseMapper.getInt(body, "ruleset_id", token.rulesetId);

        List<Object> modsList = (List<Object>) body.get("mods");
        if (modsList == null) modsList = Collections.emptyList();

        if (room != null) {
            PlaylistItem matchedItem = null;
            for (PlaylistItem it : room.playlist) {
                if (it.id == playlistItemId) { matchedItem = it; break; }
            }
            if (matchedItem == null) matchedItem = room.getCurrentPlaylistItem();
            if (matchedItem != null && !matchedItem.freestyle) {
                String modError = validatePlaylistMods(matchedItem, modsList);
                if (modError != null) {
                    ctx.status(400).json(Map.of("error", modError));
                    return;
                }
            }
        }

        int modsBitmask = UserResponseBuilder.modsToInt(modsList);

        if (!UserResponseBuilder.isScoreRankedForPp(modsList, modsBitmask, rulesetId)) {
            pp = 0.0f;
        }

        Map<String, Object> statistics = body.get("statistics") instanceof Map<?, ?> st
                ? (Map<String, Object>) st : new LinkedHashMap<>();
        int[] hits = ScoreDetails.columns(rulesetId, statistics);
        int n300 = hits[0], n100 = hits[1], n50 = hits[2], nmiss = hits[3], ngeki = hits[4], nkatu = hits[5];

        BeatmapRecord beatmap = databaseManager.beatmaps().findBeatmapById(token.beatmapId);
        if (beatmap == null && token.beatmapHash != null && !token.beatmapHash.isBlank()) {
            beatmap = databaseManager.beatmaps().findBeatmapByMd5(token.beatmapHash);
        }

        Map<String, Object> maximumStatistics = (Map<String, Object>) body.get("maximum_statistics");
        if (maximumStatistics == null || maximumStatistics.isEmpty()) {
            maximumStatistics = new LinkedHashMap<>();
            int mapMax = (beatmap != null && beatmap.maxCombo > 0) ? beatmap.maxCombo : (n300 + n100 + n50 + nmiss);
            if (mapMax > 0) {
                maximumStatistics.put("great", mapMax);
            }
        }

        int objectCount = 0;
        for (Map.Entry<String, Object> entry : maximumStatistics.entrySet()) {
            if (RoomResponseMapper.isBasicJudgement(entry.getKey()) && entry.getValue() instanceof Number n) {
                objectCount += n.intValue();
            }
        }
        if (objectCount == 0) {
            objectCount = n300 + n100 + n50 + nmiss;
        }

        int timeElapsed = (int) (System.currentTimeMillis() - token.createdAtEpochMs);
        if (body.containsKey("time_elapsed")) {
            timeElapsed = RoomResponseMapper.getInt(body, "time_elapsed", timeElapsed);
        }

        int effectiveMode = UserResponseBuilder.getEffectiveMode(rulesetId, modsBitmask);

        String impossible = ScoreSimulator.impossible(beatmap, effectiveMode, modsList, maxCombo,
                n300 + n100 + nmiss + (rulesetId % 4 == 2 ? 0 : n50 + ngeki + nkatu), objectCount, Math.max(totalScore, totalScoreWithoutMods));
        if (impossible != null) {
            logger.warn("Rejected an impossible score: user={} map={} reason={}", user.id, token.beatmapId, impossible);
            ctx.status(422).json(Map.of("error", "Score rejected: " + impossible));
            return;
        }

        String problem = databaseManager.plugins().scoreProblem(new ScoreAttempt(user.id,
                beatmap != null ? beatmap.maxCombo : 0, beatmap != null ? beatmap.totalLength : 0, effectiveMode,
                totalScore, totalScoreWithoutMods, accuracy, maxCombo, pp, passed, modsBitmask,
                n300, n100, n50, nmiss, ngeki, nkatu, timeElapsed));

        if (problem != null) {
            logger.warn("Rejected multiplayer score: user={} map={} reason={}",
                    user.id, token.beatmapId, problem);
            ctx.status(400).json(Map.of("error", "Score rejected: " + problem));
            return;
        }

        ScoreSimulator.SimulationResult sim = ScoreSimulator.simulateAndValidate(
                user.id,
                beatmap,
                effectiveMode,
                totalScore,
                accuracy,
                maxCombo,
                passed,
                modsBitmask,
                n300, n100, n50, nmiss, ngeki, nkatu,
                timeElapsed,
                modsList
        );

        if (!sim.valid) {
            ctx.status(400).json(Map.of("error", "Invalid score submission"));
            return;
        }
        double exactAccuracy = sim.accuracy == accuracy && body.get("accuracy") instanceof Number sent ? sent.doubleValue() : sim.accuracy;
        accuracy = sim.accuracy;
        rank = sim.grade;
        pp = sim.pp;

        ScoreRepository.ScoreSubmitResult submitResult = databaseManager.scores().submitValidatedScore(
                user.id,
                beatmap,
                effectiveMode,
                totalScore,
                accuracy,
                maxCombo,
                pp,
                rank,
                passed,
                modsBitmask,
                n300, n100, n50, nmiss, ngeki, nkatu,
                objectCount,
                timeElapsed,
                token.beatmapHash,
                modsList,
                ScoreDetails.of(statistics, maximumStatistics, exactAccuracy, totalScoreWithoutMods)
        );

        if (submitResult == null || submitResult.score == null) {
            ctx.status(500).json(Map.of("error", "Failed to save score"));
            return;
        }

        long scoreId = submitResult.score.id;

        String replayMd5 = beatmap != null && beatmap.md5 != null ? beatmap.md5 : token.beatmapHash;
        if (replayMd5 != null && !replayMd5.isBlank()) {
            com.osuserverlist.lazer.replay.ReplayStore.onScoreSaved(tokenId,
                    new com.osuserverlist.lazer.replay.ReplayStore.ScoreInfo(
                            scoreId, user.id, user.name, replayMd5, effectiveMode,
                            n300, n100, n50, ngeki, nkatu, nmiss,
                            submitResult.score.score, maxCombo,
                            nmiss == 0 && maxCombo > 0 && beatmap != null && maxCombo >= beatmap.maxCombo,
                            modsBitmask, System.currentTimeMillis()));
        }
        databaseManager.plugins().scoreSaved(new com.osuserverlist.lazer.plugin.api.ScoreSavedEvent(
                tokenId, user.id, user.name, token.beatmapId, bodySha256, scoreId));

        Map<String, Object> scoreMap = new LinkedHashMap<>();
        scoreMap.put("id", scoreId);

        Map<String, Object> userObj = new LinkedHashMap<>();
        userObj.put("id", user.id);
        userObj.put("username", user.name);
        userObj.put("country_code", user.country != null && !user.country.isBlank() ? user.country.toUpperCase() : "XX");
        userObj.put("team", UserResponseBuilder.teamOf(user.team, config));
        userObj.put("avatar_url", UserResponseBuilder.getAvatarUrl(user.id, config));
        userObj.put("cover_url", UserResponseBuilder.getCoverUrl(user.customBanner, user.id, config));
        scoreMap.put("user", userObj);

        scoreMap.put("rank", rank);
        scoreMap.put("total_score", totalScore);
        scoreMap.put("total_score_without_mods", totalScoreWithoutMods);
        scoreMap.put("accuracy", exactAccuracy);
        scoreMap.put("max_combo", maxCombo);
        scoreMap.put("mods", modsList);
        scoreMap.put("statistics", statistics != null ? statistics : Map.of());
        scoreMap.put("maximum_statistics", maximumStatistics);
        scoreMap.put("passed", passed);
        scoreMap.put("started_at", ISO_FORMATTER.format(Instant.ofEpochMilli(token.createdAtEpochMs)));
        scoreMap.put("ended_at", ISO_FORMATTER.format(Instant.now()));
        scoreMap.put("pp", pp > 0 ? (double) pp : null);
        scoreMap.put("has_replay", false);
        scoreMap.put("ranked", beatmap != null && beatmap.status > 0);
        scoreMap.put("preserve", true);
        scoreMap.put("processed", true);
        scoreMap.put("ruleset_id", rulesetId);
        scoreMap.put("beatmap_id", token.beatmapId);
        scoreMap.put("playlist_item_id", playlistItemId);
        scoreMap.put("room_id", roomId);

        if (beatmap != null) {
            scoreMap.put("beatmap", responseMapper.formatBeatmap(beatmap));
        }

        multiplayerManager.recordScore(roomId, playlistItemId, scoreMap, user.id, totalScore, accuracy, maxCombo, pp);
        // The place of the player in this room, not that on the map.
        Map<String, Object> answer = new LinkedHashMap<>(scoreMap);
        List<Map<String, Object>> ranked = multiplayerManager.getPlaylistScores(roomId, playlistItemId);
        for (int i = 0; i < ranked.size(); i++) {
            if (scoreUserId(ranked.get(i)) == user.id) answer.put("position", i + 1);
        }

        if (spectatorHub != null) {
            spectatorHub.notifyScoreProcessed(user.id, scoreId);
        }

        logger.info("Room {} score submitted for user {}: score={}, acc={}, grade={}", roomId, user.id, totalScore, accuracy, rank);

        ctx.status(200);
        ctx.contentType("application/json");
        ctx.json(answer);
    }

    public Map<String, Object> formatRoom(Room room, int currentUserId, boolean includePlaylist) {
        return responseMapper.formatRoom(room, currentUserId, includePlaylist);
    }

    private int resolveUserId(Context ctx) {
        String authHeader = ctx.header("Authorization");
        if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
            TokenStore.TokenData tokenData = authService.resolveToken(authHeader.substring(7).trim());
            if (tokenData != null) {
                return tokenData.userId;
            }
        }
        return -1;
    }

    public static String toApiCategory(String category) {
        return RoomResponseMapper.toApiCategory(category);
    }

    static String validatePlaylistMods(PlaylistItem item, List<?> submittedMods) {
        Set<String> required = extractAcronyms(item.requiredMods);
        Set<String> allowed = extractAcronyms(item.allowedMods);
        Set<String> submitted = extractAcronyms(submittedMods);

        for (String req : required) {
            if (!submitted.contains(req)) {
                return "Missing required mod: " + req;
            }
        }
        if (!required.isEmpty() || !allowed.isEmpty()) {
            for (String sub : submitted) {
                if (!required.contains(sub) && !allowed.contains(sub)) {
                    return "Disallowed mod: " + sub;
                }
            }
        }
        return null;
    }

    private static Set<String> extractAcronyms(List<?> mods) {
        Set<String> out = new HashSet<>();
        if (mods == null) return out;
        for (Object m : mods) {
            String ac = null;
            if (m instanceof Map<?, ?> map && map.get("acronym") != null) {
                ac = map.get("acronym").toString();
            } else if (m instanceof String s) {
                ac = s;
            }
            if (ac != null && !ac.isBlank()) out.add(ac.toUpperCase(Locale.ROOT).trim());
        }
        return out;
    }

    private static String sha256Hex(byte[] data) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(data));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
