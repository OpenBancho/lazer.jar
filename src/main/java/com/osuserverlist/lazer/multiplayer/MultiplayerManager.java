package com.osuserverlist.lazer.multiplayer;

import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.MultiplayerRoomData.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

public class MultiplayerManager {
    private static final Logger logger = LoggerFactory.getLogger(MultiplayerManager.class);

    private final DatabaseManager databaseManager;
    private final Map<Long, Room> rooms = new ConcurrentHashMap<>();
    private final Map<Integer, Long> userActiveRoom = new ConcurrentHashMap<>();

    private final AtomicLong nextRoomId = new AtomicLong(1);
    private final AtomicLong nextPlaylistItemId = new AtomicLong(1);
    private final AtomicLong nextEventId = new AtomicLong(1);
    private final AtomicLong nextTokenId = new AtomicLong(1000000000L);

    // Events per room: roomId -> list of RoomEvent
    private final Map<Long, List<RoomEvent>> roomEvents = new ConcurrentHashMap<>();

    // Scores per room playlist item: roomId -> (playlistItemId -> list of score maps)
    private final Map<Long, Map<Long, List<Map<String, Object>>>> roomScores = new ConcurrentHashMap<>();

    // Attempt stats per room: roomId -> (userId -> RoomUserAttemptStats)
    private final Map<Long, Map<Integer, RoomUserAttemptStats>> roomAttempts = new ConcurrentHashMap<>();

    // Active score tokens for multiplayer/playlist rooms: tokenId -> RoomScoreToken
    private final Map<Long, RoomScoreToken> scoreTokens = new ConcurrentHashMap<>();

    /** Told whenever a score lands in a playlist room (the metadata hub passes it on to the clients watching the room). */
    /** Rooms the server runs by itself (the daily challenge): no host, and they end by the clock, not by emptying out. */
    private static boolean isServerOwned(Room room) {
        return "daily_challenge".equalsIgnoreCase(room.category);
    }

    /** Asked to keep a score of a daily challenge room, so that the leaderboard outlives the room (and a restart of the server). */
    public interface ScorePersister {
        void persist(Room room, long playlistItemId, Map<String, Object> scoreMap, int userId) throws Exception;
    }

    /** Playlists of players. Like the daily challenge they end by the clock, but they have a host. */
    static boolean isPlaylist(Room room) {
        return room.settings.matchType == 0 && !isServerOwned(room);
    }

    private volatile ScorePersister playlistScorePersister;

    public void setPlaylistScorePersister(ScorePersister persister) {
        this.playlistScorePersister = persister;
    }

    private volatile ScorePersister matchScorePersister;

    /** For the rooms where everybody plays at the same time. */
    public void setMatchScorePersister(ScorePersister persister) {
        this.matchScorePersister = persister;
    }

    private volatile ScorePersister scorePersister;

    public void setScorePersister(ScorePersister persister) {
        this.scorePersister = persister;
    }

    public interface ScoreSetListener {
        void onScoreSet(long roomId, long playlistItemId, long scoreId, int userId, long totalScore, Integer newRank);
    }

    /** What a client shows of a playlist item: how the scores spread over 100,000-point bins, and their sum. */
    public record ItemStats(long playlistItemId, long[] totalScoreDistribution, long cumulativeScore, long lastProcessedScoreId) {}

    public static final int SCORE_DISTRIBUTION_BINS = 13;

    private volatile ScoreSetListener scoreSetListener;

    public void setScoreSetListener(ScoreSetListener listener) {
        this.scoreSetListener = listener;
    }

    /** Stats of every playlist item of a room, in the shape the client's daily challenge screen asks for. */
    public List<ItemStats> getRoomItemStats(long roomId) {
        Room room = rooms.get(roomId);
        List<ItemStats> out = new ArrayList<>();

        if (room == null) return out;

        for (PlaylistItem item : room.playlist) {
            long[] bins = new long[SCORE_DISTRIBUTION_BINS];
            long cumulative = 0;
            long lastId = 0;

            for (Map<String, Object> sc : getPlaylistScores(roomId, item.id)) {
                long total = (sc.get("total_score") instanceof Number n) ? n.longValue() : 0;
                boolean passed = !(sc.get("passed") instanceof Boolean b) || b;

                if (!passed) continue;

                // the last bin takes everything from 1,200,000 up
                bins[(int) Math.max(0, Math.min(SCORE_DISTRIBUTION_BINS - 1, total / 100_000L))]++;
                cumulative += total;

                if (sc.get("id") instanceof Number id) lastId = Math.max(lastId, id.longValue());
            }

            out.add(new ItemStats(item.id, bins, cumulative, lastId));
        }

        return out;
    }

    public MultiplayerManager(DatabaseManager databaseManager) {
        this.databaseManager = databaseManager;
    }

    private static final long ENDED_ROOM_TTL_MS = 60L * 60 * 1000;
    private static final long SCORE_TOKEN_TTL_MS = 60L * 60 * 1000;

    void pruneExpired() {
        long cutoff = System.currentTimeMillis() - ENDED_ROOM_TTL_MS;
        rooms.entrySet().removeIf(entry -> {
            Room r = entry.getValue();
            long endedAt = r.endsAt != null ? r.endsAt : r.createdAt;
            if (r.isEnded() && endedAt < cutoff) {
                long id = entry.getKey();
                roomEvents.remove(id);
                roomScores.remove(id);
                roomAttempts.remove(id);
                return true;
            }
            return false;
        });
        long tokenCutoff = System.currentTimeMillis() - SCORE_TOKEN_TTL_MS;
        scoreTokens.entrySet().removeIf(entry -> entry.getValue().createdAtEpochMs < tokenCutoff);
    }

    public Room createRoom(int hostUserId, String name, String password, int matchType, int queueMode,
                           Integer duration, Integer maxAttempts,
                           List<PlaylistItem> playlistItems, String category) {
        pruneExpired();
        long roomId = nextRoomId.getAndIncrement();
        Room room = new Room(roomId, hostUserId);
        if (category != null && !category.isBlank()) {
            room.category = category.toLowerCase();
        }

        room.name = (name != null && !name.isBlank()) ? name : "Multiplayer Room " + roomId;
        room.settings.name = room.name;
        room.settings.password = (password != null) ? password : "";
        room.settings.matchType = matchType;
        room.settings.queueMode = queueMode;
        room.duration = duration;
        room.maxAttempts = maxAttempts;

        if (duration != null && duration > 0) {
            room.endsAt = room.startsAt + (duration * 60L * 1000L);
        }

        if (playlistItems != null && !playlistItems.isEmpty()) {
            for (PlaylistItem it : playlistItems) {
                if (it.id <= 0) {
                    it.id = nextPlaylistItemId.getAndIncrement();
                }
                if (it.ownerId <= 0) {
                    it.ownerId = hostUserId;
                }
                populateBeatmapDetails(it);
                room.playlist.add(it);
            }
            room.settings.playlistItemId = room.playlist.get(0).id;
        } else {
            // Default playlist item
            PlaylistItem item = new PlaylistItem();
            item.id = nextPlaylistItemId.getAndIncrement();
            item.ownerId = hostUserId;
            item.beatmapId = 1;
            item.rulesetId = 0;
            populateBeatmapDetails(item);
            room.playlist.add(item);
            room.settings.playlistItemId = item.id;
        }

        // Add host as active user
        if (hostUserId > 0) {
            RoomUser hostUser = new RoomUser(hostUserId);
            hostUser.state = UserState.IDLE;
            room.users.put(hostUserId, hostUser);
            userActiveRoom.put(hostUserId, roomId);
        }

        rooms.put(roomId, room);
        roomEvents.put(roomId, new CopyOnWriteArrayList<>());
        roomScores.put(roomId, new ConcurrentHashMap<>());
        roomAttempts.put(roomId, new ConcurrentHashMap<>());

        addEvent(roomId, hostUserId, room.settings.playlistItemId, "room_created", Map.of("name", room.name));

        logger.info("Created room {} [{}] category={} host={}", roomId, room.name, room.category, hostUserId);
        return room;
    }

    public Room createRoom(int hostUserId, String name, String password, int matchType, int queueMode,
                           int beatmapId, String checksum, int rulesetId,
                           List<Map<String, Object>> requiredMods, List<Map<String, Object>> allowedMods,
                           String category) {
        PlaylistItem item = new PlaylistItem();
        item.beatmapId = beatmapId > 0 ? beatmapId : 1;
        item.beatmapChecksum = checksum != null ? checksum : "";
        item.rulesetId = rulesetId;
        if (requiredMods != null) item.requiredMods.addAll(requiredMods);
        if (allowedMods != null) item.allowedMods.addAll(allowedMods);

        return createRoom(hostUserId, name, password, matchType, queueMode, null, null, List.of(item), category);
    }

    /** Puts a room of before the last restart back. New rooms, items and events get higher ids. */
    void restoreRoom(RoomStore.Saved saved) {
        Room room = new Room(saved.id(), saved.hostId());
        room.category = saved.category();
        room.settings = saved.settings();
        room.name = room.settings.name;
        if (saved.closed()) room.state = RoomState.CLOSED;
        room.playlist.addAll(saved.playlist());
        room.recentParticipants.addAll(saved.participants());
        room.duration = saved.duration();
        room.maxAttempts = saved.maxAttempts();
        room.startsAt = saved.startsAt();
        room.endsAt = saved.endsAt();
        room.createdAt = saved.createdAt();
        room.lastActivity = saved.lastActivity();

        rooms.put(room.roomId, room);
        roomEvents.put(room.roomId, new CopyOnWriteArrayList<>(saved.events()));
        nextRoomId.accumulateAndGet(room.roomId + 1, Math::max);
        for (PlaylistItem item : saved.playlist()) nextPlaylistItemId.accumulateAndGet(item.id + 1, Math::max);
        for (RoomEvent event : saved.events()) nextEventId.accumulateAndGet(event.id + 1, Math::max);
    }

    public Room getRoom(long roomId) {
        return rooms.get(roomId);
    }

    /** Whether the room, or the one the user is in now, is that of a quick play or ranked play match. Those are only entered and left over the hub. */
    public boolean isPartOfMatch(long roomId, int userId) {
        Room room = rooms.get(roomId);
        Long current = userActiveRoom.get(userId);
        Room currentRoom = current != null ? rooms.get(current) : null;
        return (room != null && room.matchState != null) || (currentRoom != null && currentRoom.matchState != null);
    }

    public Long getUserCurrentRoomId(int userId) {
        return userActiveRoom.get(userId);
    }

    public List<Room> getRooms(String category, String mode, String status) {
        return getRooms(category, mode, status, 0);
    }

    public List<Room> getRooms(String category, String mode, String status, int currentUserId) {
        List<Room> result = new ArrayList<>();

        for (Room room : rooms.values()) {
            // Only its players have any use for the room of a quick play or ranked play match
            if (room.matchState != null && !"participated".equalsIgnoreCase(mode)) {
                continue;
            }
            // Filter category
            if (category != null && !category.equalsIgnoreCase("all") && !category.isBlank()) {
                if (!room.category.equalsIgnoreCase(category)) {
                    continue;
                }
            }
            // Filter status
            if (status != null && !status.isBlank() && !status.equalsIgnoreCase("all")) {
                // Only "idle"/"playing" are valid API values (see RoomHandler.formatRoom / the client's
                // RoomStatus enum). Ended rooms are described by ends_at, not by a dedicated status.
                String roomStatusStr = switch (room.state) {
                    case WAITING_FOR_LOAD, PLAYING -> "playing";
                    default -> "idle";
                };
                if (!roomStatusStr.equalsIgnoreCase(status)) {
                    continue;
                }
            }
            // Filter mode
            if ("open".equalsIgnoreCase(mode)) {
                if (room.isEnded()) continue;
            } else if ("ended".equalsIgnoreCase(mode)) {
                if (!room.isEnded()) continue;
            } else if ("participated".equalsIgnoreCase(mode)) {
                if (currentUserId <= 0 || !room.recentParticipants.contains(currentUserId)) {
                    continue;
                }
            } else if ("owned".equalsIgnoreCase(mode)) {
                if (currentUserId <= 0 || room.hostUserId != currentUserId) {
                    continue;
                }
            }

            result.add(room);
        }

        // Sort: active rooms first, then by last activity descending
        result.sort((a, b) -> {
            boolean aEnded = a.isEnded();
            boolean bEnded = b.isEnded();
            if (aEnded != bEnded) {
                return aEnded ? 1 : -1;
            }
            return Long.compare(b.lastActivity, a.lastActivity);
        });

        return result;
    }

    public Room joinRoom(long roomId, int userId, String password) {
        Room room = rooms.get(roomId);
        if (room == null || room.isEnded()) {
            return null;
        }

        // Check password if set
        if (room.settings.password != null && !room.settings.password.isBlank()) {
            if (password == null || !password.equals(room.settings.password)) {
                return null;
            }
        }

        // Enforce room participant cap. Only live rooms have one
        if (!isPlaylist(room) && !isServerOwned(room) && room.settings.maxParticipants != null && room.settings.maxParticipants > 0
                && !room.users.containsKey(userId) && room.users.size() >= room.settings.maxParticipants) {
            return null;
        }

        // Leave previous room if any
        Long prevRoomId = userActiveRoom.get(userId);
        if (prevRoomId != null && prevRoomId != roomId) {
            leaveRoom(prevRoomId, userId);
        }

        if (userId > 0) {
            RoomUser user = room.users.computeIfAbsent(userId, RoomUser::new);
            user.state = UserState.IDLE;
            room.recentParticipants.add(userId);
            userActiveRoom.put(userId, roomId);

            // If no host, assign new user as host. Not in the daily challenge, which has none, and a playlist keeps the one who made it.
            if (!isServerOwned(room) && !isPlaylist(room) && room.matchState == null && (room.hostUserId <= 0 || !room.users.containsKey(room.hostUserId))) {
                room.hostUserId = userId;
            }

            addEvent(roomId, userId, null, "user_joined", Map.of());
            logger.info("User {} joined room {}", userId, roomId);
        }

        room.lastActivity = System.currentTimeMillis();
        return room;
    }

    public RoomUser leaveRoom(long roomId, int userId) {
        Room room = rooms.get(roomId);
        if (room == null) return null;

        RoomUser removed = room.users.remove(userId);
        userActiveRoom.remove(userId);
        room.lastActivity = System.currentTimeMillis();

        if (removed != null) {
            addEvent(roomId, userId, null, "user_left", Map.of());
            logger.info("User {} left room {}", userId, roomId);
        }

        // The daily challenge and playlists stay open until their time is up, whoever comes and goes.
        if (isServerOwned(room) || isPlaylist(room)) {
            return removed;
        }

        if (room.matchState != null) {
            if (room.users.isEmpty()) closeRoom(roomId, 0);
            return removed;
        }

        // If host left, elect new host or close room
        if (room.hostUserId == userId) {
            if (!room.users.isEmpty()) {
                room.hostUserId = room.users.keySet().iterator().next();
                addEvent(roomId, room.hostUserId, null, "host_changed", Map.of("new_host_id", room.hostUserId));
                logger.info("Room {} host migrated to {}", roomId, room.hostUserId);
            } else {
                room.state = RoomState.CLOSED;
                room.endsAt = System.currentTimeMillis();
                addEvent(roomId, null, null, "room_ended", Map.of());
                logger.info("Room {} closed as all users left", roomId);
            }
        }

        return removed;
    }

    public boolean closeRoom(long roomId, int userId) {
        Room room = rooms.get(roomId);
        if (room == null) return false;
        if (userId > 0 && room.hostUserId != userId) return false;

        room.state = RoomState.CLOSED;
        room.endsAt = System.currentTimeMillis();
        room.lastActivity = System.currentTimeMillis();
        addEvent(roomId, userId > 0 ? userId : null, null, "room_ended", Map.of());
        logger.info("Room {} closed by user {}", roomId, userId);
        return true;
    }

    public boolean changeSettings(long roomId, int hostUserId, RoomSettings newSettings) {
        Room room = rooms.get(roomId);
        if (room == null || (hostUserId > 0 && room.hostUserId != hostUserId)) return false;

        if (newSettings.name != null && !newSettings.name.isBlank()) {
            room.name = newSettings.name;
            room.settings.name = newSettings.name;
        }
        room.settings.password = (newSettings.password != null) ? newSettings.password : "";
        room.settings.matchType = newSettings.matchType;
        room.settings.queueMode = newSettings.queueMode;
        room.settings.autoStartDurationMs = newSettings.autoStartDurationMs;
        room.settings.autoSkip = newSettings.autoSkip;
        room.settings.maxParticipants = newSettings.maxParticipants;
        if (newSettings.playlistItemId > 0 && room.hasPlaylistItem(newSettings.playlistItemId)) {
            room.settings.playlistItemId = newSettings.playlistItemId;
        }
        room.lastActivity = System.currentTimeMillis();
        addEvent(roomId, hostUserId, room.settings.playlistItemId, "settings_changed", Map.of("name", room.settings.name));
        return true;
    }

    public boolean changeUserState(long roomId, int userId, UserState newState) {
        Room room = rooms.get(roomId);
        if (room == null) return false;

        RoomUser user = room.users.get(userId);
        if (user == null) return false;

        user.state = newState;
        room.lastActivity = System.currentTimeMillis();
        return true;
    }

    public boolean changeBeatmapAvailability(long roomId, int userId, BeatmapAvailability availability) {
        Room room = rooms.get(roomId);
        if (room == null) return false;

        RoomUser user = room.users.get(userId);
        if (user == null) return false;

        user.beatmapAvailability = availability;
        room.lastActivity = System.currentTimeMillis();
        return true;
    }

    public boolean changeUserMods(long roomId, int userId, List<Map<String, Object>> mods) {
        Room room = rooms.get(roomId);
        if (room == null) return false;

        RoomUser user = room.users.get(userId);
        if (user == null) return false;

        user.mods.clear();
        if (mods != null) {
            user.mods.addAll(mods);
        }
        room.lastActivity = System.currentTimeMillis();
        return true;
    }

    public boolean changeUserStyle(long roomId, int userId, Integer beatmapId, Integer rulesetId) {
        Room room = rooms.get(roomId);
        if (room == null) return false;

        RoomUser user = room.users.get(userId);
        if (user == null) return false;

        user.beatmapId = beatmapId;
        user.rulesetId = rulesetId;
        room.lastActivity = System.currentTimeMillis();
        return true;
    }

    public PlaylistItem addPlaylistItem(long roomId, int userId, PlaylistItem item) {
        Room room = rooms.get(roomId);
        if (room == null) return null;

        item.id = nextPlaylistItemId.getAndIncrement();
        item.ownerId = userId > 0 ? userId : room.hostUserId;
        item.playlistOrder = room.playlist.size();
        item.createdAt = System.currentTimeMillis();
        populateBeatmapDetails(item);

        room.playlist.add(item);
        room.lastActivity = System.currentTimeMillis();
        addEvent(roomId, userId, item.id, "playlist_item_added", Map.of("item_id", item.id, "beatmap_id", item.beatmapId));
        return item;
    }

    public PlaylistItem editPlaylistItem(long roomId, int userId, PlaylistItem item) {
        Room room = rooms.get(roomId);
        if (room == null) return null;

        populateBeatmapDetails(item);

        for (int i = 0; i < room.playlist.size(); i++) {
            PlaylistItem existing = room.playlist.get(i);
            if (existing.id == item.id) {
                item.ownerId = existing.ownerId;
                item.playlistOrder = existing.playlistOrder;
                item.createdAt = existing.createdAt;
                room.playlist.set(i, item);
                room.lastActivity = System.currentTimeMillis();
                addEvent(roomId, userId, item.id, "playlist_item_changed", Map.of("item_id", item.id, "beatmap_id", item.beatmapId));
                return item;
            }
        }

        return null;
    }

    public boolean removePlaylistItem(long roomId, int userId, long playlistItemId) {
        Room room = rooms.get(roomId);
        if (room == null) return false;

        boolean removed = room.playlist.removeIf(item -> item.id == playlistItemId);
        if (removed) {
            room.lastActivity = System.currentTimeMillis();
            addEvent(roomId, userId, playlistItemId, "playlist_item_removed", Map.of("item_id", playlistItemId));
        }
        return removed;
    }

    public void addEvent(long roomId, Integer userId, Long playlistItemId, String type, Map<String, Object> details) {
        List<RoomEvent> list = roomEvents.computeIfAbsent(roomId, k -> new CopyOnWriteArrayList<>());
        RoomEvent event = new RoomEvent(nextEventId.getAndIncrement(), roomId, userId, playlistItemId, type);
        if (details != null) {
            event.details.putAll(details);
        }
        list.add(event);
    }

    List<RoomEvent> getRoomEvents(long roomId) {
        return roomEvents.getOrDefault(roomId, List.of());
    }

    public List<RoomEvent> getRoomEvents(long roomId, Integer after, Integer before, int limit) {
        List<RoomEvent> list = roomEvents.get(roomId);
        if (list == null) return Collections.emptyList();

        List<RoomEvent> result = new ArrayList<>();
        int max = Math.min(Math.max(limit, 1), 1000);

        for (int i = list.size() - 1; i >= 0; i--) {
            RoomEvent ev = list.get(i);
            if (after != null && ev.id <= after) continue;
            if (before != null && ev.id >= before) continue;
            result.add(ev);
            if (result.size() >= max) break;
        }
        return result;
    }

    public RoomScoreToken createScoreToken(long roomId, long playlistItemId, int userId, int beatmapId, int rulesetId, String beatmapHash) {
        long tokenCutoff = System.currentTimeMillis() - SCORE_TOKEN_TTL_MS;
        scoreTokens.entrySet().removeIf(entry -> entry.getValue().createdAtEpochMs < tokenCutoff);
        long tokenId = nextTokenId.getAndIncrement();
        RoomScoreToken token = new RoomScoreToken(tokenId, roomId, playlistItemId, userId, beatmapId, rulesetId, beatmapHash);
        scoreTokens.put(tokenId, token);
        return token;
    }

    public RoomScoreToken getScoreToken(long tokenId) {
        return scoreTokens.get(tokenId);
    }

    public RoomScoreToken consumeScoreToken(long tokenId) {
        return scoreTokens.remove(tokenId);
    }

    public void recordScore(long roomId, long playlistItemId, Map<String, Object> scoreMap, int userId,
                            long totalScore, double accuracy, int maxCombo, float pp) {
        recordScore(roomId, playlistItemId, scoreMap, userId, totalScore, accuracy, maxCombo, pp, true);
    }

    /**
     * Puts a score that was set earlier back into a room: it counts for the leaderboard and the attempts exactly as when it was set,
     * but nobody is told about it and it is not stored a second time.
     */
    public void restoreScore(long roomId, long playlistItemId, Map<String, Object> scoreMap, int userId,
                             long totalScore, double accuracy, int maxCombo, float pp) {
        recordScore(roomId, playlistItemId, scoreMap, userId, totalScore, accuracy, maxCombo, pp, false);
    }

    void restoreScore(long roomId, long playlistItemId, Map<String, Object> score, int userId) {
        restoreScore(roomId, playlistItemId, score, userId,
                score.get("total_score") instanceof Number n ? n.longValue() : 0,
                score.get("accuracy") instanceof Number n ? n.doubleValue() : 0,
                score.get("max_combo") instanceof Number n ? n.intValue() : 0,
                score.get("pp") instanceof Number n ? n.floatValue() : 0f);
    }

    private void recordScore(long roomId, long playlistItemId, Map<String, Object> scoreMap, int userId,
                             long totalScore, double accuracy, int maxCombo, float pp, boolean live) {
        Map<Long, List<Map<String, Object>>> roomScoreMap = roomScores.computeIfAbsent(roomId, k -> new ConcurrentHashMap<>());
        List<Map<String, Object>> list = roomScoreMap.computeIfAbsent(playlistItemId, k -> new CopyOnWriteArrayList<>());

        // Replace previous score if this one is higher or add
        boolean updated = false;
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> existing = list.get(i);
            int existingUserId = 0;
            if (existing.get("user") instanceof Map<?, ?> uMap && uMap.get("id") instanceof Number uid) {
                existingUserId = uid.intValue();
            } else if (existing.get("user_id") instanceof Number uid) {
                existingUserId = uid.intValue();
            }
            if (existingUserId == userId) {
                long existingScore = (existing.get("total_score") instanceof Number n) ? n.longValue() : 0;
                if (totalScore >= existingScore) {
                    list.set(i, scoreMap);
                }
                updated = true;
                break;
            }
        }
        if (!updated) {
            list.add(scoreMap);
        }

        // Update attempts and aggregate stats
        Map<Integer, RoomUserAttemptStats> attempts = roomAttempts.computeIfAbsent(roomId, k -> new ConcurrentHashMap<>());
        RoomUserAttemptStats stats = attempts.computeIfAbsent(userId, k -> {
            RoomUserAttemptStats s = new RoomUserAttemptStats();
            s.userId = userId;
            return s;
        });
        synchronized (stats) {
            stats.attempts++;
            stats.attemptsOnItem.merge(playlistItemId, 1, Integer::sum);
            stats.maxCombo = Math.max(stats.maxCombo, maxCombo);
            // The best play on each map counts, however often it was tried.
            long points = 0;
            double accuracies = 0;
            float allPp = 0;
            int maps = 0, passes = 0;
            for (Long itemId : stats.attemptsOnItem.keySet()) {
                Map<String, Object> best = getUserPlaylistScore(roomId, itemId, userId);
                if (best == null) continue;
                maps++;
                if (!Boolean.FALSE.equals(best.get("passed"))) passes++;
                points += best.get("total_score") instanceof Number n ? n.longValue() : 0;
                accuracies += best.get("accuracy") instanceof Number n ? n.doubleValue() : 0;
                allPp += best.get("pp") instanceof Number n ? n.floatValue() : 0;
            }
            stats.totalScore = points;
            stats.totalAccuracy = maps == 0 ? 0 : accuracies / maps;
            stats.totalPp = allPp;
            stats.completed = passes;
        }

        Room room = rooms.get(roomId);
        if (!live) {
            return;
        }
        if (room != null) {
            room.lastActivity = System.currentTimeMillis();
        }

        addEvent(roomId, userId, playlistItemId, "score_submitted", Map.of(
                "score_id", scoreMap.getOrDefault("id", 0),
                "total_score", totalScore,
                "accuracy", accuracy
        ));

        ScorePersister persister = room == null ? null
                : isServerOwned(room) ? scorePersister
                : isPlaylist(room) ? playlistScorePersister : matchScorePersister;

        if (persister != null) {
            try {
                persister.persist(room, playlistItemId, scoreMap, userId);
            } catch (Exception e) {
                logger.warn("Could not keep a score of room {}: {}", roomId, e.getMessage());
            }
        }

        ScoreSetListener listener = scoreSetListener;

        if (listener != null) {
            // The rank is only reported when this score is the player's best on the item; otherwise it is null
            Integer newRank = null;
            List<Map<String, Object>> ranked = getPlaylistScores(roomId, playlistItemId);

            for (int i = 0; i < ranked.size(); i++) {
                if (ranked.get(i) == scoreMap) {
                    newRank = i + 1;
                    break;
                }
            }

            long scoreId = (scoreMap.get("id") instanceof Number n) ? n.longValue() : 0;

            try {
                listener.onScoreSet(roomId, playlistItemId, scoreId, userId, totalScore, newRank);
            } catch (Exception e) {
                logger.debug("Score listener failed: {}", e.getMessage());
            }
        }
    }

    public List<Map<String, Object>> getPlaylistScores(long roomId, long playlistItemId) {
        Map<Long, List<Map<String, Object>>> roomScoreMap = roomScores.get(roomId);
        if (roomScoreMap == null) return Collections.emptyList();
        List<Map<String, Object>> list = roomScoreMap.get(playlistItemId);
        if (list == null) return Collections.emptyList();

        List<Map<String, Object>> copy = new ArrayList<>(list);
        copy.sort((a, b) -> {
            long scoreA = (a.get("total_score") instanceof Number n) ? n.longValue() : 0;
            long scoreB = (b.get("total_score") instanceof Number n) ? n.longValue() : 0;
            return Long.compare(scoreB, scoreA);
        });
        return copy;
    }

    public Map<String, Object> getPlaylistScore(long roomId, long playlistItemId, long scoreId) {
        List<Map<String, Object>> scores = getPlaylistScores(roomId, playlistItemId);
        for (Map<String, Object> sc : scores) {
            if (sc.get("id") instanceof Number n && n.longValue() == scoreId) {
                return sc;
            }
        }
        return null;
    }

    public Map<String, Object> getUserPlaylistScore(long roomId, long playlistItemId, int userId) {
        List<Map<String, Object>> scores = getPlaylistScores(roomId, playlistItemId);
        for (Map<String, Object> sc : scores) {
            if (sc.get("user") instanceof Map<?, ?> uMap && uMap.get("id") instanceof Number uid) {
                if (uid.intValue() == userId) {
                    return sc;
                }
            } else if (sc.get("user_id") instanceof Number uid && uid.intValue() == userId) {
                return sc;
            }
        }
        return null;
    }

    public List<RoomUserAttemptStats> getRoomLeaderboard(long roomId) {
        Map<Integer, RoomUserAttemptStats> attempts = roomAttempts.get(roomId);
        if (attempts == null) return Collections.emptyList();

        List<RoomUserAttemptStats> list = new ArrayList<>(attempts.values());
        list.sort((a, b) -> Long.compare(b.totalScore, a.totalScore));
        return list;
    }

    public RoomUserAttemptStats getUserRoomAttempts(long roomId, int userId) {
        Map<Integer, RoomUserAttemptStats> attempts = roomAttempts.get(roomId);
        if (attempts == null) return null;
        return attempts.get(userId);
    }

    public boolean transferHost(long roomId, int hostUserId, int targetUserId) {
        Room room = rooms.get(roomId);
        if (room == null || (hostUserId > 0 && room.hostUserId != hostUserId)) return false;
        if (!room.users.containsKey(targetUserId)) return false;

        room.hostUserId = targetUserId;
        room.lastActivity = System.currentTimeMillis();
        addEvent(roomId, targetUserId, null, "host_changed", Map.of("new_host_id", targetUserId));
        logger.info("Room {} host transferred from {} to {}", roomId, hostUserId, targetUserId);
        return true;
    }

    public RoomUser kickUser(long roomId, int hostUserId, int targetUserId) {
        Room room = rooms.get(roomId);
        if (room == null || (hostUserId > 0 && room.hostUserId != hostUserId)) return null;
        if (hostUserId == targetUserId) return null;

        addEvent(roomId, targetUserId, null, "user_kicked", Map.of("kicked_by", hostUserId));
        return leaveRoom(roomId, targetUserId);
    }

    public boolean startMatch(long roomId, int hostUserId) {
        Room room = rooms.get(roomId);
        if (room == null || (hostUserId > 0 && room.hostUserId != hostUserId)) return false;

        room.state = RoomState.WAITING_FOR_LOAD;
        room.lastActivity = System.currentTimeMillis();
        addEvent(roomId, hostUserId, room.settings.playlistItemId, "match_started", Map.of());
        logger.info("Match starting in room {}", roomId);
        return true;
    }

    public boolean abortMatch(long roomId) {
        Room room = rooms.get(roomId);
        if (room == null) return false;

        room.state = RoomState.OPEN;
        for (RoomUser u : room.users.values()) {
            u.state = UserState.IDLE;
        }
        room.lastActivity = System.currentTimeMillis();
        addEvent(roomId, null, null, "match_aborted", Map.of());
        return true;
    }

    private void populateBeatmapDetails(PlaylistItem item) {
        if (databaseManager == null) return;
        // already known, as with the maps of matchmaking
        if (item.beatmapId > 0 && item.starRating > 0 && item.beatmapChecksum != null && !item.beatmapChecksum.isBlank()) return;
        BeatmapRecord br = null;
        if (item.beatmapId > 0) {
            br = databaseManager.beatmaps().findBeatmapById(item.beatmapId);
        }
        if (br == null && item.beatmapChecksum != null && !item.beatmapChecksum.isBlank()) {
            br = databaseManager.beatmaps().findBeatmapByMd5(item.beatmapChecksum);
        }
        if (br != null) {
            if (item.beatmapId <= 0) item.beatmapId = br.id;
            if (item.beatmapChecksum == null || item.beatmapChecksum.isBlank()) {
                item.beatmapChecksum = (br.md5 != null) ? br.md5 : "";
            }
            if (item.starRating <= 0.0) {
                item.starRating = br.diff;
            }
        }
    }
}
