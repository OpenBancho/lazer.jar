package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MatchmakingData.MatchState;
import com.osuserverlist.lazer.models.MatchmakingData.Pool;
import com.osuserverlist.lazer.models.MatchmakingData.Score;
import com.osuserverlist.lazer.models.MultiplayerRoomData.BeatmapAvailability;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;
import com.osuserverlist.lazer.models.MultiplayerRoomData.RoomUser;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;

import static com.osuserverlist.lazer.signalr.MultiplayerHubCodec.packRoomSettings;

/**
 * A running match, which goes from stage to stage by itself. Every method is called with the lock of {@link Matchmaking} held, so nothing
 * here happens at the same time.
 */
abstract class MatchmakingMatch {
    static final int LOCALLY_AVAILABLE = 4;

    static final long JOIN_MS = 60_000;
    private static final long DOWNLOAD_MS = 120_000;
    private static final long LOAD_MS = 45_000;
    /** The maps of the pools are at most five minutes long. Whoever is not done by then has lost the connection. */
    private static final long GAMEPLAY_MS = 390_000;

    protected final Matchmaking owner;
    protected final MultiplayerHubActions actions;
    protected final Pool pool;
    protected final Set<Integer> players;
    protected final Room room;

    private final String countdownType;
    /** Counts the stages, so that a timer of an earlier one does nothing. */
    private int stageRun;
    private Runnable onMapsReady;

    MatchmakingMatch(Matchmaking owner, Pool pool, Set<Integer> players, Room room, String countdownType) {
        this.owner = owner;
        this.actions = owner.actions;
        this.pool = pool;
        this.players = players;
        this.room = room;
        this.countdownType = countdownType;
    }

    abstract void start();

    abstract void joined(int userId);

    abstract void left(int userId);

    /** Everybody who took part has finished, given up or left. */
    abstract void gameplayDone();

    boolean mayJoin(int userId) {
        return players.contains(userId);
    }

    protected final MatchState state() {
        return room.matchState;
    }

    protected final void enter(int stage, long durationMs, Runnable next) {
        state().stage = stage;
        onMapsReady = null;
        broadcastState();
        waitThen(durationMs, next);
    }

    /** Replaces what is left of the running stage's time. */
    protected final void waitThen(long durationMs, Runnable next) {
        actions.stopCountdown(room, -1);
        actions.startCountdown(room, durationMs, countdownType, state().stage, nextStage(next));
    }

    private Runnable nextStage(Runnable next) {
        int run = ++stageRun;
        return () -> owner.locked(() -> {
            if (run == stageRun) next.run();
        });
    }

    /** For good: no timer runs any more and nobody can come back. */
    protected final void end(int stage) {
        stageRun++;
        onMapsReady = null;
        actions.stopCountdown(room, -1);
        state().stage = stage;
        broadcastState();
        owner.ended(this);
    }

    protected final void broadcastState() {
        actions.broadcast(room, "MatchRoomStateChanged", 1, packer -> MatchmakingCodec.packState(packer, state()));
    }

    /** The games download the map when this tells them to and report back when they have it. */
    protected final void setCurrentItem(PlaylistItem item) {
        for (RoomUser user : room.users.values()) user.beatmapAvailability = new BeatmapAvailability(0, null);
        room.settings.playlistItemId = item.id;
        actions.broadcast(room, "SettingsChanged", 1, packer -> packRoomSettings(packer, room.settings));
    }

    /** Players who still do not have the map after two minutes sit the round out. */
    protected final void onceEveryoneHasTheMap(Runnable next) {
        if (everyoneHasTheMap()) {
            next.run();
            return;
        }
        waitThen(DOWNLOAD_MS, next);
        onMapsReady = next;
    }

    final void availabilityChanged() {
        if (onMapsReady != null && everyoneHasTheMap()) {
            Runnable next = onMapsReady;
            onMapsReady = null;
            next.run();
        }
    }

    private boolean everyoneHasTheMap() {
        return room.users.values().stream().allMatch(MatchmakingMatch::hasMap);
    }

    private static boolean hasMap(RoomUser user) {
        return user.beatmapAvailability.state == LOCALLY_AVAILABLE;
    }

    protected final void startGameplay(int stage) {
        state().stage = stage;
        actions.stopCountdown(room, -1);
        broadcastState();
        Runnable stopLoading = nextStage(() -> {
            Runnable stopPlaying = nextStage(() -> actions.stopGameplay(room));
            owner.later(GAMEPLAY_MS, stopPlaying);
            actions.stopLoading(room);
        });
        owner.later(LOAD_MS, stopLoading);

        List<RoomUser> ready = room.users.values().stream().filter(MatchmakingMatch::hasMap).toList();
        if (ready.isEmpty()) gameplayDone();
        else actions.startGameplayFor(room, ready);
    }

    protected final Map<Integer, Score> currentScores() {
        Map<Integer, Score> scores = new HashMap<>();
        for (Map<String, Object> score : actions.scoresOf(room)) {
            if (!(score.get("user") instanceof Map<?, ?> user) || !(user.get("id") instanceof Number id) || !players.contains(id.intValue())) continue;
            @SuppressWarnings("unchecked")
            Map<String, Object> statistics = score.get("statistics") instanceof Map<?, ?> counts ? (Map<String, Object>) counts : Map.of();
            scores.put(id.intValue(), new Score(((Number) score.get("total_score")).longValue(), ((Number) score.get("accuracy")).doubleValue(),
                    ((Number) score.get("max_combo")).intValue(), statistics));
        }
        return scores;
    }

    protected static <T> T random(List<T> list) {
        return list.get(ThreadLocalRandom.current().nextInt(list.size()));
    }
}
