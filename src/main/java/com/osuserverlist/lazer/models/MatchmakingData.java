package com.osuserverlist.lazer.models;

import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Pools and match states of quick play and ranked play, with the rules for points, damage and ratings. The numbers of types and stages are those of the game. */
public final class MatchmakingData {

    public static final int QUICK_PLAY = 0;
    public static final int RANKED_PLAY = 1;

    private MatchmakingData() {}

    /** @param variant the number of keys for osu!mania, otherwise 0 */
    public record Pool(int id, int rulesetId, int variant, String name, int type) {
        public int maxPlayers() { return type == RANKED_PLAY ? 2 : 8; }
    }

    /** The ids are also in the table of ratings, so they must not change. */
    public static final List<Pool> POOLS = List.of(
            new Pool(1, 0, 0, "Ranked maps", QUICK_PLAY),
            new Pool(2, 1, 0, "Ranked maps", QUICK_PLAY),
            new Pool(3, 2, 0, "Ranked maps", QUICK_PLAY),
            new Pool(4, 3, 4, "Ranked maps", QUICK_PLAY),
            new Pool(5, 3, 7, "Ranked maps", QUICK_PLAY),
            new Pool(11, 0, 0, "Ranked maps", RANKED_PLAY),
            new Pool(12, 1, 0, "Ranked maps", RANKED_PLAY),
            new Pool(13, 2, 0, "Ranked maps", RANKED_PLAY),
            new Pool(14, 3, 4, "Ranked maps", RANKED_PLAY),
            new Pool(15, 3, 7, "Ranked maps", RANKED_PLAY));

    /** What the players of a running match see of it. */
    public abstract static sealed class MatchState permits QuickPlayState, RankedPlayState {
        public int stage;
        public int currentRound;
    }

    public record Score(long totalScore, double accuracy, int maxCombo, Map<String, Object> statistics) {
        public static final Score NONE = new Score(0, 0, 0, Map.of());
    }

    // --- quick play ------------------------------------------------------------------------------------------------------------------

    public static final class QuickPlayState extends MatchState {
        public static final int WAITING_FOR_CLIENTS_JOIN = 0;
        public static final int ROUND_WARMUP = 1;
        public static final int USER_BEATMAP_SELECT = 2;
        public static final int SERVER_BEATMAP_FINALISED = 3;
        public static final int WAITING_FOR_CLIENTS_BEATMAP_DOWNLOAD = 4;
        public static final int GAMEPLAY_WARMUP = 5;
        public static final int GAMEPLAY = 6;
        public static final int RESULTS_DISPLAYING = 7;
        public static final int ENDED = 8;

        private static final int[] PLACEMENT_POINTS = {15, 12, 10, 8, 6, 4, 2, 1};

        public long[] candidateItems = {};
        public long candidateItem;
        public long gameplayItem;
        public final Map<Integer, QuickPlayUser> users = new TreeMap<>();

        /** Players without a score get no points. Equal scores share the lower of their places. */
        public void recordScores(Map<Integer, Score> scores) {
            for (var entry : scores.entrySet()) {
                Score score = entry.getValue();
                int placement = (int) scores.values().stream().filter(s -> s.totalScore() >= score.totalScore()).count();
                QuickPlayUser user = users.get(entry.getKey());
                user.points += PLACEMENT_POINTS[placement - 1];
                user.rounds.put(currentRound, new QuickPlayRound(placement, score));
            }
            updatePlacements();
        }

        public void updatePlacements() {
            List<QuickPlayUser> order = new ArrayList<>(users.values());
            Comparator<QuickPlayUser> best = Comparator
                    .comparing((QuickPlayUser u) -> u.abandonedAt == null ? Instant.MAX : u.abandonedAt).reversed()
                    .thenComparing(u -> -u.points);
            for (int round = 1; round <= currentRound; round++) {
                int r = round;
                best = best.thenComparing(u -> u.rounds.containsKey(r) ? u.rounds.get(r).placement() : Integer.MAX_VALUE);
            }
            order.sort(best.thenComparing(u -> u.userId));
            for (int i = 0; i < order.size(); i++) order.get(i).placement = i + 1;
        }
    }

    public static final class QuickPlayUser {
        public final int userId;
        public Integer placement;
        public int points;
        public final Map<Integer, QuickPlayRound> rounds = new TreeMap<>();
        public Instant abandonedAt;

        public QuickPlayUser(int userId) { this.userId = userId; }
    }

    public record QuickPlayRound(int placement, Score score) {}

    // --- ranked play -----------------------------------------------------------------------------------------------------------------

    public static final class RankedPlayState extends MatchState {
        public static final int WAIT_FOR_JOIN = 0;
        public static final int ROUND_WARMUP = 1;
        public static final int CARD_DISCARD = 2;
        public static final int FINISH_CARD_DISCARD = 3;
        public static final int CARD_PLAY = 4;
        public static final int FINISH_CARD_PLAY = 5;
        public static final int GAMEPLAY_WARMUP = 6;
        public static final int GAMEPLAY = 7;
        public static final int RESULTS = 8;
        public static final int ENDED = 9;

        public double damageMultiplier = 0.5;
        public final Map<Integer, RankedPlayUser> users = new LinkedHashMap<>();
        public Integer activeUserId;
        public double starRating;
        public Integer winningUserId;

        /** The player with the lower score loses life: the difference, times a multiplier that grows every round so that no match goes on forever. */
        public void applyDamage(Map<Integer, Score> scores) {
            long best = users.keySet().stream().mapToLong(id -> total(scores, id)).max().orElse(0);
            long worst = users.keySet().stream().mapToLong(id -> total(scores, id)).min().orElse(0);
            for (var entry : users.entrySet()) {
                RankedPlayUser user = entry.getValue();
                int direct = (int) Math.min(best - total(scores, entry.getKey()), Integer.MAX_VALUE);
                int damage = (int) Math.round(direct * damageMultiplier);
                int oldLife = user.life;
                user.life = Math.max(0, oldLife - damage);
                user.damage = new Damage(damage, direct, oldLife, user.life, damageMultiplier);
                if (direct == 0 && best > worst) user.roundsWon++;
            }
        }

        private static long total(Map<Integer, Score> scores, int userId) {
            return scores.getOrDefault(userId, Score.NONE).totalScore();
        }

        /** Elo: beating a stronger player moves more points than beating a weaker one. Without a winner it was a draw. */
        public void rate() {
            List<RankedPlayUser> both = new ArrayList<>(users.values());
            RankedPlayUser first = both.get(0);
            RankedPlayUser second = both.get(1);
            double expected = 1 / (1 + Math.pow(10, (second.rating - first.rating) / 400.0));
            double result = winningUserId == null ? 0.5 : users.get(winningUserId) == first ? 1 : 0;
            int change = (int) Math.round(40 * (result - expected));
            first.ratingAfter = first.rating + change;
            second.ratingAfter = second.rating - change;
        }
    }

    public static final class RankedPlayUser {
        public final int rating;
        public int ratingAfter;
        public int life = 1_000_000;
        public final List<Card> hand = new ArrayList<>();
        public Damage damage;
        public int roundsWon;

        public RankedPlayUser(int rating) {
            this.rating = rating;
            this.ratingAfter = rating;
        }
    }

    /** Players only see the id of a card until the map behind it is revealed to them. */
    public record Card(String id, PlaylistItem item) {
        public Card(PlaylistItem item) { this(UUID.randomUUID().toString(), item); }
    }

    public record Damage(int damage, int directDamage, int oldLife, int newLife, double multiplier) {}
}
