package com.osuserverlist.lazer.handlers.users;

import com.osuserverlist.lazer.database.ScoreRepository;
import com.osuserverlist.lazer.models.MatchmakingData;

import java.sql.Connection;
import java.sql.Date;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** The boxes of a profile that are worked out from other tables: daily challenge, quick and ranked play, 4K and 7K, highest rank. */
final class ProfileNumbers {
    /** Until then a rating says little. */
    private static final int PROVISIONAL_PLAYS = 5;
    private static final long KEYS_CACHE_MS = 30_000;

    /** A day of the daily challenge that a player took part in. */
    record ChallengeDay(LocalDate day, int place, int players) { }

    private record KeyStanding(double pp, String country) { }
    private record KeyStandings(Map<Integer, KeyStanding> players, long expiresAt) { }

    private static final Map<Integer, KeyStandings> KEYS = new ConcurrentHashMap<>();

    private ProfileNumbers() { }

    // --- daily challenge ---------------------------------------------------------------------------------------------------------------

    static Map<String, Object> dailyChallenge(Connection conn, int userId) throws SQLException {
        List<ChallengeDay> days = new ArrayList<>();
        try (PreparedStatement st = conn.prepareStatement("SELECT day, place, players FROM (SELECT day, user_id, "
                + "RANK() OVER (PARTITION BY day ORDER BY best DESC) AS place, COUNT(*) OVER (PARTITION BY day) AS players "
                + "FROM (SELECT day, user_id, MAX(total_score) AS best FROM daily_challenge_scores "
                + "WHERE day IN (SELECT day FROM daily_challenge_scores WHERE user_id = ?) GROUP BY day, user_id) b) r WHERE user_id = ? ORDER BY day")) {
            st.setInt(1, userId);
            st.setInt(2, userId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) days.add(new ChallengeDay(rs.getDate(1).toLocalDate(), rs.getInt(2), rs.getInt(3)));
            }
        }
        return dailyChallenge(userId, days, LocalDate.now(ZoneOffset.UTC));
    }

    /** @param days in order */
    static Map<String, Object> dailyChallenge(int userId, List<ChallengeDay> days, LocalDate today) {
        int streak = 0, bestStreak = 0, weekly = 0, bestWeekly = 0, top10 = 0, top50 = 0;
        LocalDate lastDay = null, lastWeek = null;
        for (ChallengeDay day : days) {
            streak = lastDay != null && lastDay.plusDays(1).equals(day.day()) ? streak + 1 : 1;
            bestStreak = Math.max(bestStreak, streak);
            LocalDate week = weekOf(day.day());
            if (!week.equals(lastWeek)) weekly = lastWeek != null && lastWeek.plusWeeks(1).equals(week) ? weekly + 1 : 1;
            bestWeekly = Math.max(bestWeekly, weekly);
            lastDay = day.day();
            lastWeek = week;
            // Places only count once nobody can be added any more.
            if (!day.day().isBefore(today)) continue;
            if (day.place() <= Math.max(1, Math.ceil(day.players() * 0.1))) top10++;
            if (day.place() <= Math.max(1, Math.ceil(day.players() * 0.5))) top50++;
        }
        // A streak goes on until a whole day, or week, was missed.
        if (lastDay == null || lastDay.isBefore(today.minusDays(1))) streak = 0;
        if (lastWeek == null || lastWeek.isBefore(weekOf(today).minusWeeks(1))) weekly = 0;

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("user_id", userId);
        out.put("daily_streak_best", bestStreak);
        out.put("daily_streak_current", streak);
        out.put("weekly_streak_best", bestWeekly);
        out.put("weekly_streak_current", weekly);
        out.put("top_10p_placements", top10);
        out.put("top_50p_placements", top50);
        out.put("playcount", days.size());
        out.put("last_update", midnight(lastDay));
        out.put("last_weekly_streak", midnight(lastWeek));
        return out;
    }

    /** The weeks of the daily challenge start on Thursday, like on osu!. */
    private static LocalDate weekOf(LocalDate day) {
        return day.with(TemporalAdjusters.previousOrSame(DayOfWeek.THURSDAY));
    }

    private static String midnight(LocalDate day) {
        return day == null ? null : day.atStartOfDay(ZoneOffset.UTC).toInstant().toString();
    }

    // --- quick play and ranked play ----------------------------------------------------------------------------------------------------

    static List<Map<String, Object>> matchmaking(Connection conn, int userId) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        // Ranked play is sorted by rating, quick play has none and is sorted by points.
        try (PreparedStatement st = conn.prepareStatement("SELECT r.*, (SELECT COUNT(*) + 1 FROM ranked_play_ratings o JOIN users u ON u.id = o.user_id "
                + "AND (u.priv & 1) = 1 WHERE o.pool_id = r.pool_id AND (o.rating > r.rating OR (o.rating = r.rating AND o.total_points > r.total_points))) AS place "
                + "FROM ranked_play_ratings r WHERE r.user_id = ? ORDER BY r.pool_id")) {
            st.setInt(1, userId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    int poolId = rs.getInt("pool_id");
                    MatchmakingData.Pool pool = MatchmakingData.POOLS.stream().filter(p -> p.id() == poolId).findFirst().orElse(null);
                    if (pool == null) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("user_id", userId);
                    row.put("pool_id", poolId);
                    row.put("rating", rs.getInt("rating"));
                    row.put("rank", rs.getInt("place"));
                    row.put("plays", rs.getInt("plays"));
                    row.put("total_points", rs.getInt("total_points"));
                    row.put("first_placements", rs.getInt("first_placements"));
                    row.put("is_rating_provisional", rs.getInt("plays") < PROVISIONAL_PLAYS);
                    row.put("pool", Map.of("id", poolId, "name", nameOf(pool), "active", true, "ruleset_id", pool.rulesetId(), "variant_id", pool.variant()));
                    out.add(row);
                }
            }
        }
        return out;
    }

    /** The pools share one name; the box shows them all in one list. */
    private static String nameOf(MatchmakingData.Pool pool) {
        String mode = switch (pool.rulesetId()) {
            case 1 -> "osu!taiko";
            case 2 -> "osu!catch";
            case 3 -> "osu!mania " + pool.variant() + "K";
            default -> "osu!";
        };
        return (pool.type() == MatchmakingData.RANKED_PLAY ? "Ranked play, " : "Quick play, ") + mode;
    }

    // --- osu!mania with 4 and 7 keys ---------------------------------------------------------------------------------------------------

    /** Always both, also without a play. */
    static List<Map<String, Object>> keyVariants(Connection conn, int userId) throws SQLException {
        List<Map<String, Object>> out = new ArrayList<>();
        for (int keys : new int[] {4, 7}) {
            Map<Integer, KeyStanding> players = standings(conn, keys);
            KeyStanding own = players.get(userId);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("mode", "mania");
            row.put("variant", keys + "k");
            row.put("pp", own == null ? 0 : own.pp());
            row.put("global_rank", own == null ? null : players.values().stream().filter(p -> p.pp() > own.pp()).count() + 1);
            row.put("country_rank", own == null ? null
                    : players.values().stream().filter(p -> p.pp() > own.pp() && p.country().equalsIgnoreCase(own.country())).count() + 1);
            out.add(row);
        }
        return out;
    }

    private static Map<Integer, KeyStanding> standings(Connection conn, int keys) throws SQLException {
        KeyStandings cached = KEYS.get(keys);
        if (cached != null && cached.expiresAt() > System.currentTimeMillis()) return cached.players();
        Map<Integer, KeyStanding> players = new LinkedHashMap<>();
        try (PreparedStatement st = conn.prepareStatement("SELECT r.userid, u.country, SUM(r.pp * POW(0.95, r.place - 1)) AS pp, COUNT(*) AS maps "
                + "FROM (SELECT userid, pp, ROW_NUMBER() OVER (PARTITION BY userid ORDER BY pp DESC) AS place FROM ("
                + "SELECT s.userid, MAX(s.pp) AS pp FROM scores s JOIN maps m ON m.md5 = s.map_md5 AND m.mode = 3 AND ROUND(m.cs) = ? AND m.status IN (1, 2) "
                + "WHERE s.mode = 3 AND s.status = 2 AND s.pp > 0 GROUP BY s.userid, s.map_md5) best) r "
                + "JOIN users u ON u.id = r.userid AND (u.priv & 1) = 1 GROUP BY r.userid, u.country")) {
            st.setInt(1, keys);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) {
                    players.put(rs.getInt("userid"), new KeyStanding(ScoreRepository.withBonusPp(rs.getDouble("pp"), rs.getInt("maps")), rs.getString("country")));
                }
            }
        }
        KEYS.put(keys, new KeyStandings(players, System.currentTimeMillis() + KEYS_CACHE_MS));
        return players;
    }

    // --- ranks and replays -------------------------------------------------------------------------------------------------------------

    /** The best rank so far and when it was reached, or null. @param current today's, which the history may not have yet */
    static Map<String, Object> highestRank(Connection conn, int userId, int mode, Integer current) throws SQLException {
        int rank = current == null ? 0 : current;
        Instant when = Instant.now();
        try (PreparedStatement st = conn.prepareStatement("SELECT `rank`, `date` FROM rank_history WHERE userid = ? AND mode = ? AND `rank` > 0 "
                + "ORDER BY `rank`, `date` DESC LIMIT 1")) {
            st.setInt(1, userId);
            st.setInt(2, mode);
            try (ResultSet rs = st.executeQuery()) {
                if (rs.next() && (rank == 0 || rs.getInt(1) <= rank)) {
                    rank = rs.getInt(1);
                    Date date = rs.getDate(2);
                    when = date.toLocalDate().atStartOfDay(ZoneOffset.UTC).toInstant();
                }
            }
        }
        return rank == 0 ? null : Map.of("rank", rank, "updated_at", when.toString());
    }

    static List<Map<String, Object>> replaysWatched(Connection conn, int userId) throws SQLException {
        List<Map<String, Object>> months = new ArrayList<>();
        try (PreparedStatement st = conn.prepareStatement("SELECT month, count FROM replay_views WHERE user_id = ? ORDER BY month")) {
            st.setInt(1, userId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) months.add(Map.of("start_date", rs.getDate(1).toLocalDate().toString(), "count", rs.getInt(2)));
            }
        }
        return months;
    }

    static String isoOf(Timestamp time) {
        return time == null ? null : time.toInstant().toString();
    }
}
