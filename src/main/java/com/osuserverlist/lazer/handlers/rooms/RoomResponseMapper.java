package com.osuserverlist.lazer.handlers.rooms;

import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.handlers.beatmaps.BeatmapHandler;
import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomUserAttemptStats;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.models.UserStatistics;
import com.osuserverlist.lazer.multiplayer.MultiplayerManager;
import com.osuserverlist.lazer.online.OnlineManager;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** JSON response formatting and parsing helpers for multiplayer room endpoints. */
public class RoomResponseMapper {
    private static final DateTimeFormatter ISO_FORMATTER =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final DatabaseManager databaseManager;
    private final MultiplayerManager multiplayerManager;
    private final OnlineManager onlineManager;
    private final ServerConfig config;

    public RoomResponseMapper(DatabaseManager databaseManager, MultiplayerManager multiplayerManager,
                              OnlineManager onlineManager, ServerConfig config) {
        this.databaseManager = databaseManager;
        this.multiplayerManager = multiplayerManager;
        this.onlineManager = onlineManager;
        this.config = config;
    }

    public Map<String, Object> formatRoom(Room room, int currentUserId, boolean includePlaylist) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", room.roomId);
        map.put("name", room.name);
        map.put("channel_id", room.channelId);
        map.put("category", toApiCategory(room.category));

        map.put("type", switch (room.settings.matchType) {
            case 0 -> "playlists";
            case 2 -> "team_versus";
            case 3 -> "matchmaking";
            case 4 -> "ranked_play";
            default -> "head_to_head";
        });

        map.put("status", switch (room.state) {
            case WAITING_FOR_LOAD, PLAYING -> "playing";
            default -> "idle";
        });

        map.put("queue_mode", switch (room.settings.queueMode) {
            case 1 -> "all_players";
            case 2 -> "all_players_round_robin";
            default -> "host_only";
        });

        map.put("auto_skip", room.settings.autoSkip);
        map.put("auto_start_duration", (int) (room.settings.autoStartDurationMs / 1000));
        map.put("has_password", room.settings.password != null && !room.settings.password.isBlank());
        map.put("max_participants", room.settings.maxParticipants);
        map.put("participant_count", room.users.size());
        map.put("duration", room.duration);
        map.put("max_attempts", room.maxAttempts);

        map.put("starts_at", ISO_FORMATTER.format(Instant.ofEpochMilli(room.startsAt)));
        map.put("ends_at", room.endsAt != null ? ISO_FORMATTER.format(Instant.ofEpochMilli(room.endsAt)) : null);

        User hostUser = databaseManager.users().findUserById(room.hostUserId);
        if (hostUser != null) {
            UserStatistics stats = databaseManager.users().findUserStats(hostUser.id, hostUser.preferredMode);
            if (stats == null) {
                stats = new UserStatistics();
                stats.id = hostUser.id;
            }
            map.put("host", UserResponseBuilder.buildUserResponse(hostUser, stats, hostUser.preferredMode, config,
                    databaseManager.users().findFollowerCount(hostUser.id),
                    databaseManager.users().findScoreCounts(hostUser.id, hostUser.preferredMode),
                    onlineManager.isUserOnline(hostUser.id)));
        } else {
            map.put("host", null);
        }

        List<Map<String, Object>> participants = new ArrayList<>();
        for (int uid : room.recentParticipants) {
            User u = databaseManager.users().findUserById(uid);
            if (u != null) {
                UserStatistics stats = databaseManager.users().findUserStats(u.id, u.preferredMode);
                if (stats == null) {
                    stats = new UserStatistics();
                    stats.id = u.id;
                }
                participants.add(UserResponseBuilder.buildUserResponse(u, stats, u.preferredMode, config,
                        databaseManager.users().findFollowerCount(u.id),
                        databaseManager.users().findScoreCounts(u.id, u.preferredMode),
                        onlineManager.isUserOnline(u.id)));
            }
        }
        map.put("recent_participants", participants);

        if (includePlaylist) {
            List<Map<String, Object>> playlistFormatted = new ArrayList<>();
            for (PlaylistItem item : room.playlist) {
                playlistFormatted.add(formatPlaylistItem(item));
            }
            map.put("playlist", playlistFormatted);
        }

        PlaylistItem cur = room.getCurrentPlaylistItem();
        map.put("current_playlist_item", cur != null ? formatPlaylistItem(cur) : null);
        map.put("difficulty_range", room.getDifficultyRange());
        map.put("playlist_item_stats", room.getPlaylistItemStats());

        if (includePlaylist && currentUserId > 0) {
            RoomUserAttemptStats userAttempts = multiplayerManager.getUserRoomAttempts(room.roomId, currentUserId);
            Map<String, Object> uScoreMap = new LinkedHashMap<>();
            List<Map<String, Object>> attemptsList = new ArrayList<>();
            if (userAttempts != null) {
                for (PlaylistItem item : room.playlist) {
                    Map<String, Object> itAttempt = new LinkedHashMap<>();
                    itAttempt.put("id", (int) item.id);
                    itAttempt.put("attempts", userAttempts.attemptsOnItem.getOrDefault(item.id, 0));
                    Map<String, Object> best = multiplayerManager.getUserPlaylistScore(room.roomId, item.id, currentUserId);
                    itAttempt.put("passed", best != null && !Boolean.FALSE.equals(best.get("passed")));
                    attemptsList.add(itAttempt);
                }
            }
            uScoreMap.put("playlist_item_attempts", attemptsList);
            map.put("current_user_score", uScoreMap);
        } else {
            map.put("current_user_score", null);
        }

        return map;
    }

    public Map<String, Object> formatPlaylistItem(PlaylistItem item) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("id", item.id);
        map.put("owner_id", item.ownerId);
        map.put("beatmap_id", item.beatmapId);
        map.put("ruleset_id", item.rulesetId);
        map.put("required_mods", item.requiredMods);
        map.put("allowed_mods", item.allowedMods);
        map.put("expired", item.expired);
        map.put("playlist_order", item.playlistOrder);
        map.put("star_rating", item.starRating);
        map.put("freestyle", item.freestyle);
        map.put("played_at", item.playedAt == null ? null : ISO_FORMATTER.format(Instant.ofEpochMilli(item.playedAt)));

        BeatmapRecord br = databaseManager.beatmaps().findBeatmapById(item.beatmapId);
        if (br == null && item.beatmapChecksum != null && !item.beatmapChecksum.isBlank()) {
            br = databaseManager.beatmaps().findBeatmapByMd5(item.beatmapChecksum);
        }
        if (br != null) {
            map.put("beatmap", formatBeatmap(br));
            map.put("beatmap_checksum", br.md5 != null ? br.md5 : "");
        } else {
            map.put("beatmap", formatFallbackBeatmap(item));
            map.put("beatmap_checksum", item.beatmapChecksum != null ? item.beatmapChecksum : "");
        }

        return map;
    }

    private Map<String, Object> formatFallbackBeatmap(PlaylistItem item) {
        Map<String, Object> bm = new LinkedHashMap<>();
        int id = item.beatmapId > 0 ? item.beatmapId : 1;
        bm.put("id", id);
        bm.put("beatmapset_id", id);
        bm.put("version", "Normal");
        bm.put("difficulty_rating", item.starRating > 0 ? item.starRating : 1.0);
        bm.put("status", "ranked");
        bm.put("total_length", 120);
        bm.put("bpm", 120.0);
        bm.put("cs", 4.0);
        bm.put("ar", 8.0);
        bm.put("drain", 5.0);
        bm.put("accuracy", 7.0);
        bm.put("max_combo", 500);
        bm.put("checksum", item.beatmapChecksum != null ? item.beatmapChecksum : "");
        bm.put("mode_int", item.rulesetId % 4);

        Map<String, Object> bms = new LinkedHashMap<>();
        bms.put("id", id);
        bms.put("artist", "Unknown Artist");
        bms.put("title", "Multiplayer Map " + id);
        bms.put("creator", "Unknown");
        bms.put("status", "ranked");
        bms.put("covers", BeatmapHandler.coversOf(id));

        bm.put("beatmapset", bms);
        return bm;
    }

    Map<String, Object> formatBeatmap(BeatmapRecord br) {
        Map<String, Object> bm = new LinkedHashMap<>();
        bm.put("id", br.id);
        bm.put("beatmapset_id", br.setId);
        bm.put("version", br.version);
        bm.put("difficulty_rating", (double) br.diff);
        bm.put("status", BeatmapHandler.statusToString(br.status));
        bm.put("total_length", br.totalLength);
        bm.put("bpm", (double) br.bpm);
        bm.put("cs", (double) br.cs);
        bm.put("ar", (double) br.ar);
        bm.put("drain", (double) br.hp);
        bm.put("accuracy", (double) br.od);
        bm.put("max_combo", br.maxCombo);
        bm.put("checksum", br.md5 != null ? br.md5 : "");
        bm.put("mode_int", br.mode % 4);
        bm.put("beatmapset", formatBeatmapset(br));
        return bm;
    }

    Map<String, Object> formatBeatmapset(BeatmapRecord br) {
        Map<String, Object> bms = new LinkedHashMap<>();
        bms.put("id", br.setId);
        bms.put("artist", br.artist);
        bms.put("title", br.title);
        bms.put("creator", br.creator);
        bms.put("status", BeatmapHandler.statusToString(br.status));
        bms.put("covers", BeatmapHandler.coversOf(br.setId));
        return bms;
    }

    public static int parseMatchType(String type) {
        if (type == null) return 1;
        return switch (type.toLowerCase().trim()) {
            case "playlists" -> 0;
            case "team_versus", "teamversus" -> 2;
            default -> 1;
        };
    }

    public static int parseQueueMode(String qm) {
        if (qm == null) return 0;
        return switch (qm.toLowerCase().trim()) {
            case "all_players", "allplayers" -> 1;
            case "all_players_round_robin", "allplayersroundrobin" -> 2;
            default -> 0;
        };
    }

    /**
     * Maps internal "realtime" category to "normal" so osu!(lazer)'s RoomCategory enum can parse the listing.
     */
    public static String toApiCategory(String category) {
        if (category == null || category.isBlank()) return "normal";
        return "realtime".equalsIgnoreCase(category.trim()) ? "normal" : category;
    }

    static long parseLongSafe(String str) {
        if (str == null) return 0;
        try {
            return Long.parseLong(str.trim());
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    static long getLong(Map<String, Object> map, String key, long def) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.longValue();
        return def;
    }

    static float getFloat(Map<String, Object> map, String key, float def) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.floatValue();
        return def;
    }

    static int getInt(Map<String, Object> map, String key, int def) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.intValue();
        return def;
    }

    static String getString(Map<String, Object> map, String key, String def) {
        Object val = map.get(key);
        if (val != null) return val.toString();
        return def;
    }

    static boolean getBoolean(Map<String, Object> map, String key, boolean def) {
        Object val = map.get(key);
        if (val instanceof Boolean b) return b;
        return def;
    }

    static int getStat(Map<String, Object> stats, String... keys) {
        if (stats == null) return 0;
        for (String k : keys) {
            Object v = stats.get(k);
            if (v instanceof Number n) return n.intValue();
        }
        return 0;
    }

    static boolean isBasicJudgement(String key) {
        if (key == null) return false;
        String lower = key.toLowerCase();
        return lower.contains("great") || lower.contains("ok") || lower.contains("meh") ||
                lower.contains("perfect") || lower.contains("good") || lower.contains("miss") ||
                lower.contains("300") || lower.contains("100") || lower.contains("50");
    }
}
