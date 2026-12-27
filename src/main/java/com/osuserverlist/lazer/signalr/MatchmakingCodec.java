package com.osuserverlist.lazer.signalr;

import com.osuserverlist.lazer.models.MatchmakingData.Card;
import com.osuserverlist.lazer.models.MatchmakingData.Damage;
import com.osuserverlist.lazer.models.MatchmakingData.MatchState;
import com.osuserverlist.lazer.models.MatchmakingData.Pool;
import com.osuserverlist.lazer.models.MatchmakingData.QuickPlayRound;
import com.osuserverlist.lazer.models.MatchmakingData.QuickPlayState;
import com.osuserverlist.lazer.models.MatchmakingData.QuickPlayUser;
import com.osuserverlist.lazer.models.MatchmakingData.RankedPlayState;
import com.osuserverlist.lazer.models.MatchmakingData.RankedPlayUser;
import org.msgpack.core.MessagePacker;

import java.io.IOException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Packs what the matchmaking screens of the game read. The order of the fields is that of the keys in the game's classes. */
final class MatchmakingCodec {

    /** The game's HitResult enum, whose values are the positions in it. */
    private static final List<String> HIT_RESULTS = List.of("none", "miss", "meh", "ok", "good", "great", "perfect", "small_tick_miss",
            "small_tick_hit", "large_tick_miss", "large_tick_hit", "small_bonus", "large_bonus", "ignore_miss", "ignore_hit", "combo_break",
            "slider_tail_hit");

    private MatchmakingCodec() {}

    static void packPool(MessagePacker packer, Pool pool) throws IOException {
        packer.packArrayHeader(5);
        packer.packInt(pool.id());
        packer.packInt(pool.rulesetId());
        packer.packInt(pool.variant());
        packer.packString(pool.name());
        packer.packInt(pool.type());
    }

    static void packCard(MessagePacker packer, Card card) throws IOException {
        packer.packArrayHeader(1);
        packer.packString(card.id());
    }

    /** A member of one of the game's unions without any fields. */
    static void packEmptyUnion(MessagePacker packer, int tag) throws IOException {
        packer.packArrayHeader(2);
        packer.packInt(tag);
        packer.packArrayHeader(0);
    }

    static void packLobbyStatus(MessagePacker packer, Collection<Integer> queue, List<int[]> ratings, Integer ownRating,
                                Collection<RankedPlayState> matches) throws IOException {
        packer.packArrayHeader(4);
        packer.packArrayHeader(queue.size());
        for (int userId : queue) packer.packInt(userId);
        packer.packArrayHeader(ratings.size());
        for (int[] step : ratings) {
            packer.packArrayHeader(2);
            packer.packInt(step[0]);
            packer.packInt(step[1]);
        }
        packNullable(packer, ownRating);
        packer.packArrayHeader(matches.size());
        for (RankedPlayState match : matches) packState(packer, match);
    }

    static void packState(MessagePacker packer, MatchState state) throws IOException {
        packer.packArrayHeader(2);
        switch (state) {
            case QuickPlayState quick -> {
                packer.packInt(1);
                packQuickPlay(packer, quick);
            }
            case RankedPlayState ranked -> {
                packer.packInt(2);
                packRankedPlay(packer, ranked);
            }
        }
    }

    private static void packQuickPlay(MessagePacker packer, QuickPlayState state) throws IOException {
        packer.packArrayHeader(6);
        packer.packInt(state.stage);
        packer.packInt(state.currentRound);
        packer.packArrayHeader(state.candidateItems.length);
        for (long item : state.candidateItems) packer.packLong(item);
        packer.packLong(state.candidateItem);
        packer.packArrayHeader(1);
        packer.packMapHeader(state.users.size());
        for (QuickPlayUser user : state.users.values()) {
            packer.packInt(user.userId);
            packQuickPlayUser(packer, user);
        }
        packer.packLong(state.gameplayItem);
    }

    private static void packQuickPlayUser(MessagePacker packer, QuickPlayUser user) throws IOException {
        packer.packArrayHeader(5);
        packer.packInt(user.userId);
        packNullable(packer, user.placement);
        packer.packInt(user.points);
        packer.packArrayHeader(1);
        packer.packMapHeader(user.rounds.size());
        for (Map.Entry<Integer, QuickPlayRound> entry : user.rounds.entrySet()) {
            QuickPlayRound round = entry.getValue();
            packer.packInt(entry.getKey());
            packer.packArrayHeader(6);
            packer.packInt(entry.getKey());
            packer.packInt(round.placement());
            packer.packLong(round.score().totalScore());
            packer.packDouble(round.score().accuracy());
            packer.packInt(round.score().maxCombo());
            packStatistics(packer, round.score().statistics());
        }
        if (user.abandonedAt == null) {
            packer.packNil();
        } else {
            // a DateTimeOffset: the time and its offset from UTC in minutes
            packer.packArrayHeader(2);
            packer.packTimestamp(user.abandonedAt);
            packer.packInt(0);
        }
    }

    private static void packStatistics(MessagePacker packer, Map<String, Object> statistics) throws IOException {
        Map<Integer, Integer> counts = new LinkedHashMap<>();
        statistics.forEach((name, count) -> {
            int result = HIT_RESULTS.indexOf(name);
            if (result >= 0 && count instanceof Number n) counts.put(result, n.intValue());
        });
        packer.packMapHeader(counts.size());
        for (Map.Entry<Integer, Integer> entry : counts.entrySet()) {
            packer.packInt(entry.getKey());
            packer.packInt(entry.getValue());
        }
    }

    private static void packRankedPlay(MessagePacker packer, RankedPlayState state) throws IOException {
        packer.packArrayHeader(7);
        packer.packInt(state.stage);
        packer.packInt(state.currentRound);
        packer.packDouble(state.damageMultiplier);
        packer.packMapHeader(state.users.size());
        for (Map.Entry<Integer, RankedPlayUser> entry : state.users.entrySet()) {
            packer.packInt(entry.getKey());
            RankedPlayUser user = entry.getValue();
            packer.packArrayHeader(7);
            packer.packInt(user.rating);
            packer.packInt(user.life);
            packer.packArrayHeader(user.hand.size());
            for (Card card : user.hand) packCard(packer, card);
            packer.packInt(user.ratingAfter);
            if (user.damage == null) packer.packNil();
            else packDamage(packer, user.damage);
            packer.packInt(user.roundsWon);
            packer.packDouble(state.damageMultiplier);
        }
        packNullable(packer, state.activeUserId);
        packer.packDouble(state.starRating);
        packNullable(packer, state.winningUserId);
    }

    private static void packDamage(MessagePacker packer, Damage damage) throws IOException {
        packer.packArrayHeader(7);
        packer.packInt(damage.damage());
        packer.packInt(damage.directDamage()); // before the multiplier, which is the same without a bonus
        packer.packInt(damage.oldLife());
        packer.packInt(damage.newLife());
        packer.packInt(damage.directDamage());
        packer.packDouble(damage.multiplier());
        packer.packInt(0); // no bonus for winning a round
    }

    private static void packNullable(MessagePacker packer, Integer value) throws IOException {
        if (value == null) packer.packNil();
        else packer.packInt(value);
    }
}
