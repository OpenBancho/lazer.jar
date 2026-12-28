package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MatchmakingData.Card;
import com.osuserverlist.lazer.models.MatchmakingData.Pool;
import com.osuserverlist.lazer.models.MatchmakingData.RankedPlayState;
import com.osuserverlist.lazer.models.MatchmakingData.RankedPlayUser;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import com.osuserverlist.lazer.models.MultiplayerRoomData.Room;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Deque;
import com.osuserverlist.lazer.database.MatchmakingRepository;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.osuserverlist.lazer.models.MatchmakingData.RankedPlayState.*;

/** Two players with a hand of maps each, who take turns playing one. The worse score costs life, and without life the match is lost. */
final class RankedPlayMatch extends MatchmakingMatch {
    private static final int HAND_SIZE = 5;

    private final RankedPlayState state;
    private final Deque<Card> deck = new ArrayDeque<>();
    private final Set<Integer> discarded = new HashSet<>();
    private final boolean rated;

    RankedPlayMatch(Matchmaking owner, Pool pool, Set<Integer> players, Room room, List<PlaylistItem> maps, boolean rated) {
        super(owner, pool, players, room, "ranked_play_stage");
        this.state = (RankedPlayState) room.matchState;
        this.rated = rated;
        maps.forEach(map -> deck.add(new Card(map)));
        state.starRating = maps.stream().mapToDouble(map -> map.starRating).average().orElse(0);
        for (RankedPlayUser user : state.users.values()) {
            for (int i = 0; i < HAND_SIZE; i++) user.hand.add(deck.poll());
        }
    }

    @Override void start() {
        enter(WAIT_FOR_JOIN, JOIN_MS, () -> finish(null, false));
    }

    @Override void joined(int userId) {
        for (Card card : state.users.get(userId).hand) reveal(card, List.of(userId));
        if (room.users.size() == players.size()) nextRound();
    }

    @Override boolean mayJoin(int userId) {
        return super.mayJoin(userId) && !room.users.containsKey(userId);
    }

    @Override void left(int userId) {
        boolean started = state.stage != WAIT_FOR_JOIN;
        finish(started ? opponentOf(userId) : null, started);
    }

    private int opponentOf(int userId) {
        return players.stream().filter(id -> id != userId).findFirst().orElseThrow();
    }

    private void nextRound() {
        state.currentRound++;
        state.damageMultiplier = 0.5 * state.currentRound;
        for (var entry : state.users.entrySet()) {
            entry.getValue().damage = null;
            if (entry.getValue().hand.size() < HAND_SIZE) draw(entry.getKey());
        }
        int next = state.activeUserId == null ? random(List.copyOf(players)) : opponentOf(state.activeUserId);
        state.activeUserId = state.users.get(next).hand.isEmpty() ? opponentOf(next) : next;

        if (state.users.get(state.activeUserId).hand.isEmpty()) finish(healthier(), true);
        else if (state.currentRound == 1) enter(ROUND_WARMUP, 15_000, () -> enter(CARD_DISCARD, 30_000, this::finishDiscarding));
        else enter(ROUND_WARMUP, 3_000, this::pickCard);
    }

    private void draw(int userId) {
        Card card = deck.poll();
        if (card == null) return;
        state.users.get(userId).hand.add(card);
        broadcastCard("RankedPlayCardAdded", userId, card);
        reveal(card, List.of(userId));
    }

    private void broadcastCard(String target, int userId, Card card) {
        actions.broadcast(room, target, 2, packer -> {
            packer.packInt(userId);
            MatchmakingCodec.packCard(packer, card);
        });
    }

    private void reveal(Card card, Collection<Integer> toUsers) {
        for (int userId : toUsers) {
            owner.send(userId, "RankedPlayCardRevealed", 2, packer -> {
                MatchmakingCodec.packCard(packer, card);
                MultiplayerHubCodec.packPlaylistItem(packer, card.item());
            });
        }
    }

    void discard(int userId, Set<String> cardIds) {
        if (state.stage != CARD_DISCARD || !discarded.add(userId)) return;
        List<Card> hand = state.users.get(userId).hand;
        for (Card card : List.copyOf(hand)) {
            if (!cardIds.contains(card.id()) || deck.isEmpty()) continue;
            hand.remove(card);
            broadcastCard("RankedPlayCardRemoved", userId, card);
            draw(userId);
        }
        // time for the animation of the last one
        if (discarded.size() == players.size()) waitThen(3_000, this::finishDiscarding);
    }

    private void finishDiscarding() {
        enter(FINISH_CARD_DISCARD, 5_000, this::pickCard);
    }

    private void pickCard() {
        enter(CARD_PLAY, 30_000, () -> show(random(state.users.get(state.activeUserId).hand)));
    }

    void playCard(int userId, String cardId) {
        if (state.stage != CARD_PLAY || userId != state.activeUserId) return;
        state.users.get(userId).hand.stream().filter(card -> card.id().equals(cardId)).findFirst().ifPresent(this::show);
    }

    private void show(Card card) {
        PlaylistItem item = actions.addItem(room, card.item());
        setCurrentItem(item);
        reveal(card, players);
        actions.broadcast(room, "RankedPlayCardPlayed", 1, packer -> MatchmakingCodec.packCard(packer, card));
        state.users.get(state.activeUserId).hand.remove(card);
        broadcastCard("RankedPlayCardRemoved", state.activeUserId, card);
        enter(FINISH_CARD_PLAY, 3_000, () -> onceEveryoneHasTheMap(() -> enter(GAMEPLAY_WARMUP, 7_000, () -> startGameplay(GAMEPLAY))));
    }

    @Override void gameplayDone() {
        state.applyDamage(currentScores());
        enter(RESULTS, 15_000, () -> {
            if (state.users.values().stream().anyMatch(user -> user.life == 0)) finish(healthier(), true);
            else nextRound();
        });
    }

    private Integer healthier() {
        List<Integer> ids = List.copyOf(players);
        int difference = Integer.compare(state.users.get(ids.get(0)).life, state.users.get(ids.get(1)).life);
        return difference == 0 ? null : ids.get(difference > 0 ? 0 : 1);
    }

    private void finish(Integer winner, boolean played) {
        state.winningUserId = winner;
        if (played && rated) {
            state.rate();
            Map<Integer, MatchmakingRepository.Result> results = new HashMap<>();
            state.users.forEach((id, user) -> results.put(id, new MatchmakingRepository.Result(user.ratingAfter, 0, id.equals(winner))));
            owner.repository.saveResults(pool.id(), results);
        }
        end(ENDED);
    }
}
