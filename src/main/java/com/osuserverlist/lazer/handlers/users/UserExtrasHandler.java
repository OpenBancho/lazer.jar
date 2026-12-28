package com.osuserverlist.lazer.handlers.users;

import com.osuserverlist.lazer.handlers.beatmaps.BeatmapHandler;
import com.osuserverlist.lazer.handlers.beatmaps.BeatmapSocialHandler;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.BeatmapRecord;
import com.osuserverlist.lazer.models.User;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/**
 * Profile pages of /users/{id}: recent activity, beatmapsets by type (favourite, most_played, ranked, loved,
 * pending, graveyard) and passed beatmaps.
 */
public class UserExtrasHandler {
    private static final Logger logger = LoggerFactory.getLogger(UserExtrasHandler.class);

    private final AuthService authService;
    private final DatabaseManager db;
    private final BeatmapHandler beatmapHandler;
    private final BeatmapSocialHandler social;
    private final ServerConfig config;

    public UserExtrasHandler(AuthService authService, DatabaseManager db, BeatmapHandler beatmapHandler, BeatmapSocialHandler social, ServerConfig config) {
        this.authService = authService;
        this.db = db;
        this.beatmapHandler = beatmapHandler;
        this.social = social;
        this.config = config;
    }

    private User resolveUser(Context ctx) {
        User user = authService.publicUser(ctx, ctx.pathParam("user_id"));
        if (user == null) ctx.status(404).json(Map.of("error", "user_not_found"));
        return user;
    }

    private static int intQuery(Context ctx, String name, int def, int max) {
        try {
            String v = ctx.queryParam(name);
            if (v != null) return Math.max(0, Math.min(Integer.parseInt(v.trim()), max));
        } catch (NumberFormatException ignored) {}
        return def;
    }

    private Map<String, Object> setOf(int setId) {
        List<BeatmapRecord> maps = db.beatmaps().findBeatmapsBySetId(setId);
        return maps.isEmpty() ? null : beatmapHandler.formatBeatmapset(setId, maps);
    }

    private List<Integer> queryIds(String sql, Object... args) {
        List<Integer> ids = new ArrayList<>();
        try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) st.setObject(i + 1, args[i]);
            try (ResultSet rs = st.executeQuery()) {
                while (rs.next()) ids.add(rs.getInt(1));
            }
        } catch (SQLException e) {
            logger.error("User extras query failed: {}", e.getMessage());
        }
        return ids;
    }

    /** GET /users/{user_id}/beatmapsets/{type} */
    public void handleBeatmapsets(@NotNull Context ctx) {
        User user = resolveUser(ctx);
        if (user == null) return;
        String type = ctx.pathParam("type");
        int limit = intQuery(ctx, "limit", 6, 100);
        int offset = intQuery(ctx, "offset", 0, 100000);

        List<Object> out = new ArrayList<>();
        switch (type) {
            case "favourite" -> {
                for (int id : social.favouriteSetIds(user.id, offset, limit)) {
                    Map<String, Object> set = setOf(id);
                    if (set != null) out.add(set);
                }
            }
            case "most_played" -> {
                List<int[]> counts = new ArrayList<>();
                String sql = "SELECT m.id, COUNT(*) AS c FROM scores s JOIN maps m ON m.md5 = s.map_md5 WHERE s.userid = ? "
                        + "GROUP BY m.id ORDER BY c DESC LIMIT ? OFFSET ?";
                try (Connection conn = db.getConnection(); PreparedStatement st = conn.prepareStatement(sql)) {
                    st.setInt(1, user.id);
                    st.setInt(2, limit);
                    st.setInt(3, offset);
                    try (ResultSet rs = st.executeQuery()) {
                        while (rs.next()) {
                            counts.add(new int[]{rs.getInt(1), rs.getInt(2)});
                        }
                    }
                } catch (SQLException e) {
                    logger.error("most_played failed: {}", e.getMessage());
                }
                for (int[] pair : counts) {
                    BeatmapRecord bm = db.beatmaps().findBeatmapById(pair[0]);
                    if (bm == null) continue;
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("beatmap_id", bm.id);
                    row.put("count", pair[1]);
                    row.put("beatmap", beatmapHandler.formatSingleBeatmapNoSet(bm));
                    row.put("beatmapset", setOf(bm.setId));
                    out.add(row);
                }
            }
            case "ranked", "loved", "pending", "graveyard" -> {
                String statuses = switch (type) {
                    case "ranked" -> "1, 2";
                    case "loved" -> "4";
                    case "pending" -> "0, -1, 3";
                    default -> "-2";
                };
                List<Integer> ids = queryIds("SELECT set_id FROM maps WHERE creator = ? AND status IN (" + statuses + ") "
                        + "GROUP BY set_id ORDER BY set_id DESC LIMIT ? OFFSET ?", user.name, limit, offset);
                for (int id : ids) {
                    Map<String, Object> set = setOf(id);
                    if (set != null) out.add(set);
                }
            }
            default -> { /* guest, nominated: not tracked */ }
        }
        ctx.json(out);
    }

    /** GET /users/{user_id}/beatmaps-passed?beatmapset_ids[]=..&ruleset_id= */
    public void handleBeatmapsPassed(@NotNull Context ctx) {
        User user = resolveUser(ctx);
        if (user == null) return;
        List<String> raw = new ArrayList<>(ctx.queryParams("beatmapset_ids[]"));
        raw.addAll(ctx.queryParams("beatmapset_ids"));
        if (raw.size() > 50) {
            ctx.status(422).json(Map.of("error", "Too many beatmapset ids (max 50)"));
            return;
        }
        List<Integer> setIds = new ArrayList<>();
        for (String r : raw) {
            try {
                setIds.add(Integer.parseInt(r.trim()));
            } catch (NumberFormatException ignored) {}
        }
        if (setIds.isEmpty()) {
            ctx.json(Map.of("beatmaps_passed", List.of()));
            return;
        }
        String in = String.join(",", Collections.nCopies(setIds.size(), "?"));
        StringBuilder sql = new StringBuilder("SELECT DISTINCT m.id FROM scores s JOIN maps m ON m.md5 = s.map_md5 "
                + "WHERE s.userid = ? AND s.grade != 'F' AND m.set_id IN (" + in + ")");
        List<Object> args = new ArrayList<>();
        args.add(user.id);
        args.addAll(setIds);
        String ruleset = ctx.queryParam("ruleset_id");
        if (ruleset != null && ruleset.matches("\\d+")) {
            sql.append(" AND s.mode % 4 = ?");
            args.add(Integer.parseInt(ruleset) % 4);
        }
        List<Map<String, Object>> beatmaps = new ArrayList<>();
        for (int id : queryIds(sql.toString(), args.toArray())) {
            BeatmapRecord bm = db.beatmaps().findBeatmapById(id);
            if (bm != null) beatmaps.add(beatmapHandler.formatSingleBeatmapNoSet(bm));
        }
        ctx.json(Map.of("beatmaps_passed", beatmaps));
    }

    /** GET /users/{user_id}/recent_activity */
    public void handleRecentActivity(@NotNull Context ctx) {
        User user = resolveUser(ctx);
        if (user == null) return;
        try (Connection conn = db.getConnection()) {
            ctx.json(RecentActivity.of(conn, user, intQuery(ctx, "offset", 0, 10000), intQuery(ctx, "limit", 20, 50)));
        } catch (SQLException e) {
            logger.error("The recent activity of user {} could not be read: {}", user.id, e.getMessage());
            ctx.json(List.of());
        }
    }
}
