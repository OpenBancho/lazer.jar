package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.models.MatchmakingData.Pool;
import com.osuserverlist.lazer.models.MultiplayerRoomData.PlaylistItem;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** The maps of quick play and ranked play, and the ratings of ranked play. */
public class MatchmakingRepository {
    private static final Logger logger = LoggerFactory.getLogger(MatchmakingRepository.class);

    public static final int START_RATING = 1500;
    /** Star rating for players without a score in the mode. */
    private static final double BEGINNER_STARS = 2.5;

    /** Ranked and approved maps that are neither over at once nor take all evening. The number of keys of osu!mania is its circle size. */
    private static final String POOL_MAPS = " FROM maps WHERE mode = ? AND status IN (1, 2) AND (? = 0 OR ROUND(cs) = ?)"
            + " AND total_length BETWEEN 30 AND 300";

    private final DatabaseManager db;

    public MatchmakingRepository(DatabaseManager db) {
        this.db = db;
    }

    void ensureTable() throws SQLException {
        try (Connection conn = db.getConnection(); Statement st = conn.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS ranked_play_ratings (user_id INT NOT NULL, pool_id INT NOT NULL, "
                    + "rating INT NOT NULL, PRIMARY KEY (user_id, pool_id), INDEX idx_ranked_play_pool (pool_id))");
        }
        for (String column : List.of("plays", "total_points", "first_placements")) {
            db.ensureColumn("ranked_play_ratings", column, "INT NOT NULL DEFAULT 0");
        }
    }

    public int countMaps(Pool pool) {
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement("SELECT COUNT(*)" + POOL_MAPS)) {
            setPool(st, 1, pool);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : 0;
            }
        } catch (SQLException e) {
            logger.error("The maps of pool {} could not be counted: {}", pool.id(), e.getMessage());
            return 0;
        }
    }

    /** Random maps around the difficulty the players are used to. */
    public List<PlaylistItem> pickMaps(Pool pool, Collection<Integer> players, int count) {
        List<PlaylistItem> items = new ArrayList<>();
        try (Connection conn = db.getConnection()) {
            double stars = 0;
            for (int player : players) stars += usualStars(conn, player, pool.rulesetId()) / players.size();

            // shortcut: sorts every map of the mode, pick from a precomputed list once a server holds hundreds of thousands
            try (PreparedStatement st = conn.prepareStatement("SELECT id, md5, diff" + POOL_MAPS + " ORDER BY ABS(diff - ?) + RAND() LIMIT ?")) {
                int next = setPool(st, 1, pool);
                st.setDouble(next, stars);
                st.setInt(next + 1, count);
                try (ResultSet rs = st.executeQuery()) {
                    while (rs.next()) {
                        PlaylistItem item = new PlaylistItem();
                        item.beatmapId = rs.getInt("id");
                        item.beatmapChecksum = rs.getString("md5");
                        item.starRating = rs.getDouble("diff");
                        item.rulesetId = pool.rulesetId();
                        items.add(item);
                    }
                }
            }
        } catch (SQLException e) {
            logger.error("No maps could be picked from pool {}: {}", pool.id(), e.getMessage());
        }
        return items;
    }

    private static double usualStars(Connection conn, int userId, int mode) throws SQLException {
        try (PreparedStatement st = conn.prepareStatement("SELECT AVG(stars) FROM (SELECT m.diff AS stars FROM scores s "
                + "JOIN maps m ON m.md5 = s.map_md5 WHERE s.userid = ? AND s.mode = ? AND s.status = 2 ORDER BY s.pp DESC LIMIT 20) best")) {
            st.setInt(1, userId);
            st.setInt(2, mode);
            try (ResultSet rs = st.executeQuery()) {
                double stars = rs.next() ? rs.getDouble(1) : 0;
                return stars > 0 ? stars : BEGINNER_STARS;
            }
        }
    }

    private static int setPool(PreparedStatement st, int index, Pool pool) throws SQLException {
        st.setInt(index, pool.rulesetId());
        st.setInt(index + 1, pool.variant());
        st.setInt(index + 2, pool.variant());
        return index + 3;
    }

    public int findRating(int userId, int poolId) {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT rating FROM ranked_play_ratings WHERE user_id = ? AND pool_id = ?")) {
            st.setInt(1, userId);
            st.setInt(2, poolId);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? rs.getInt(1) : START_RATING;
            }
        } catch (SQLException e) {
            logger.error("The rating of user {} could not be read: {}", userId, e.getMessage());
            return START_RATING;
        }
    }

    /** What a finished match brought a player. Quick play has points instead of a rating. */
    public record Result(int rating, int points, boolean won) {}

    public void saveResults(int poolId, Map<Integer, Result> results) {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("INSERT INTO ranked_play_ratings (user_id, pool_id, rating, plays, total_points, first_placements) "
                     + "VALUES (?, ?, ?, 1, ?, ?) ON DUPLICATE KEY UPDATE rating = VALUES(rating), plays = plays + 1, "
                     + "total_points = total_points + VALUES(total_points), first_placements = first_placements + VALUES(first_placements)")) {
            for (var entry : results.entrySet()) {
                st.setInt(1, entry.getKey());
                st.setInt(2, poolId);
                st.setInt(3, entry.getValue().rating());
                st.setInt(4, entry.getValue().points());
                st.setInt(5, entry.getValue().won() ? 1 : 0);
                st.addBatch();
            }
            st.executeBatch();
        } catch (SQLException e) {
            logger.error("The results {} of pool {} could not be saved: {}", results, poolId, e.getMessage());
        }
    }

    /** How many players there are per step of 50 points: pairs of rating and count. */
    public List<int[]> ratingDistribution(int poolId) {
        List<int[]> steps = new ArrayList<>();
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT rating DIV 50 * 50 AS step, COUNT(*) FROM ranked_play_ratings "
                     + "WHERE pool_id = ? GROUP BY step ORDER BY step")) {
            st.setInt(1, poolId);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) steps.add(new int[] {rs.getInt(1), rs.getInt(2)});
            }
        } catch (SQLException e) {
            logger.error("The ratings of pool {} could not be read: {}", poolId, e.getMessage());
        }
        return steps;
    }

    public boolean isBlockedEitherWay(int a, int b) {
        return db.users().findBlockedUserIds(a).contains(b) || db.users().findBlockedUserIds(b).contains(a);
    }
}
