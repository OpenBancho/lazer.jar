package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MatchmakingData.Pool;
import com.osuserverlist.lazer.models.MatchmakingData.QuickPlayState;
import com.osuserverlist.lazer.models.MatchmakingData.QuickPlayUser;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;

import com.osuserverlist.lazer.database.MatchmakingRepository;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.osuserverlist.lazer.models.MatchmakingData.QuickPlayState.*;

/** Up to eight players, five rounds: everyone picks a map, one of the picks is drawn, and the places in it are worth points. */
final class QuickPlayMatch extends MatchmakingMatch {
    /** The game's screen has this many rounds built in. */
    private static final int ROUNDS = 5;
    /** What the game shows as a "random map" to pick. */
    private static final long RANDOM = -1;

    private final QuickPlayState state;
    private final Map<Integer, Long> picks = new HashMap<>();

    QuickPlayMatch(Matchmaking owner, Pool pool, Set<Integer> players, Room room) {
        super(owner, pool, players, room, "quick_play_stage");
        this.state = (QuickPlayState) room.matchState;
    }

    @Override void start() {
        enter(WAITING_FOR_CLIENTS_JOIN, JOIN_MS, () -> {
            players.retainAll(state.users.keySet());
            begin();
        });
    }

    private void begin() {
        if (room.users.size() < 2) finish();
        else nextRound();
    }

    @Override void joined(int userId) {
        state.users.put(userId, new QuickPlayUser(userId));
        broadcastState();
        if (state.stage == WAITING_FOR_CLIENTS_JOIN && state.users.size() == players.size()) begin();
    }

    @Override boolean mayJoin(int userId) {
        return super.mayJoin(userId) && !state.users.containsKey(userId);
    }

    @Override void left(int userId) {
        state.users.get(userId).abandonedAt = Instant.now();
        picks.remove(userId);
        if (room.users.isEmpty() || (room.users.size() < 2 && state.stage != WAITING_FOR_CLIENTS_JOIN)) finish();
        else availabilityChanged();
    }

    private void nextRound() {
        state.currentRound++;
        picks.clear();
        enter(ROUND_WARMUP, state.currentRound == 1 ? 10_000 : 5_000, () -> enter(USER_BEATMAP_SELECT, 30_000, this::drawMap));
    }

    void toggleSelection(int userId, long itemId) {
        if (state.stage != USER_BEATMAP_SELECT || (itemId != RANDOM && openItems().stream().noneMatch(item -> item.id == itemId))) return;
        Long before = picks.remove(userId);
        if (before != null) broadcastPick("MatchmakingItemDeselected", userId, before);
        if (before == null || before != itemId) {
            picks.put(userId, itemId);
            broadcastPick("MatchmakingItemSelected", userId, itemId);
        }
    }

    private void broadcastPick(String target, int userId, long itemId) {
        actions.broadcast(room, target, 2, packer -> {
            packer.packInt(userId);
            packer.packLong(itemId);
        });
    }

    private void drawMap() {
        List<Long> votes = picks.isEmpty() ? List.of(RANDOM) : List.copyOf(picks.values());
        state.candidateItems = votes.stream().mapToLong(Long::longValue).distinct().toArray();
        state.candidateItem = random(votes);
        PlaylistItem item = state.candidateItem == RANDOM ? random(openItems())
                : openItems().stream().filter(i -> i.id == state.candidateItem).findFirst().orElseThrow();
        state.gameplayItem = item.id;
        // long enough for the game's animation, which rolls between several candidates
        enter(SERVER_BEATMAP_FINALISED, state.candidateItems.length > 1 ? 9_000 : 5_000, () -> {
            setCurrentItem(item);
            state.stage = WAITING_FOR_CLIENTS_BEATMAP_DOWNLOAD;
            broadcastState();
            onceEveryoneHasTheMap(() -> enter(GAMEPLAY_WARMUP, 5_000, () -> startGameplay(GAMEPLAY)));
        });
    }

    private List<PlaylistItem> openItems() {
        return room.playlist.stream().filter(item -> !item.expired).toList();
    }

    @Override void gameplayDone() {
        state.recordScores(currentScores());
        enter(RESULTS_DISPLAYING, 10_000, () -> {
            if (state.currentRound == ROUNDS) finish();
            else nextRound();
        });
    }

    private void finish() {
        state.updatePlacements();
        // A match that was over before anybody played says nothing about anybody.
        if (state.users.values().stream().anyMatch(user -> !user.rounds.isEmpty())) {
            Map<Integer, MatchmakingRepository.Result> results = new HashMap<>();
            state.users.forEach((id, user) -> results.put(id, new MatchmakingRepository.Result(MatchmakingRepository.START_RATING, user.points, user.placement == 1)));
            owner.repository.saveResults(pool.id(), results);
        }
        end(ENDED);
    }
}
