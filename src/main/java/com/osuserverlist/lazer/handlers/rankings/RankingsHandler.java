package com.osuserverlist.lazer.handlers.rankings;

import com.osuserverlist.lazer.database.RankingRepository;

import com.osuserverlist.lazer.handlers.users.UserResponseBuilder;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.models.User;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

public class RankingsHandler {
    private static final Logger logger = LoggerFactory.getLogger(RankingsHandler.class);
    private final DatabaseManager databaseManager;
    private final ServerConfig config;
    private final AuthService authService;

    public RankingsHandler(DatabaseManager databaseManager, ServerConfig config) {
        this(databaseManager, config, null);
    }

    public RankingsHandler(DatabaseManager databaseManager, ServerConfig config, AuthService authService) {
        this.databaseManager = databaseManager;
        this.config = config;
        this.authService = authService;
    }

    public void handleGetRankings(@NotNull Context ctx) {
        String rulesetParam = ctx.pathParam("ruleset");
        String typeParam = ctx.pathParam("type");

        int mode = UserResponseBuilder.parseMode(rulesetParam);

        if ("country".equalsIgnoreCase(typeParam)) {
            handleGetCountryRankings(ctx);
            return;
        }

        if ("team".equalsIgnoreCase(typeParam)) {
            handleGetTeamRankings(ctx, mode);
            return;
        }

        if ("spotlight".equalsIgnoreCase(typeParam) || "spotlights".equalsIgnoreCase(typeParam) || "charts".equalsIgnoreCase(typeParam)) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("cursor", null);
            resp.put("total", 0);
            resp.put("ranking", Collections.emptyList());
            resp.put("spotlight", null);
            ctx.status(200).json(resp);
            return;
        }

        int page = pageOf(ctx);

        String countryParam = ctx.queryParam("country");
        String filterParam = ctx.queryParam("filter");
        Integer friendsOfUserId = null;
        if ("friends".equalsIgnoreCase(filterParam)) {
            User caller = authService != null ? authService.caller(ctx) : null;
            if (caller == null) {
                ctx.status(401).json(Map.of("error", "Unauthorized"));
                return;
            }
            friendsOfUserId = caller.id;
        }
        int pageSize = 50;

        List<RankingRepository.RankingUserRecord> records = databaseManager.rankings().findRankings(mode, typeParam, countryParam, friendsOfUserId, page, pageSize);
        int total = databaseManager.rankings().countRankings(mode, countryParam, friendsOfUserId);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("cursor", (long) page * pageSize < total ? Map.of("page", page + 1) : null);
        resp.put("total", total);

        List<Map<String, Object>> ranking = new ArrayList<>();
        for (int i = 0; i < records.size(); i++) {
            RankingRepository.RankingUserRecord rec = records.get(i);
            int globalRank = (page - 1) * pageSize + i + 1;
            ranking.add(UserResponseBuilder.formatRankingUser(rec.user, rec.stats, mode, globalRank, config));
        }
        resp.put("ranking", ranking);

        ctx.status(200).json(resp);
    }

    public void handleGetCountryRankings(@NotNull Context ctx) {
        String rulesetParam = ctx.pathParam("ruleset");
        int mode = UserResponseBuilder.parseMode(rulesetParam);

        int page = pageOf(ctx);

        int pageSize = 50;
        List<RankingRepository.CountryRankingRecord> records = databaseManager.rankings().findCountryRankings(mode, page, pageSize);
        int total = databaseManager.rankings().countCountryRankings(mode);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("cursor", (long) page * pageSize < total ? Map.of("page", page + 1) : null);
        resp.put("total", total);

        List<Map<String, Object>> ranking = new ArrayList<>();
        for (RankingRepository.CountryRankingRecord c : records) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("code", c.code);
            item.put("active_users", c.activeUsers);
            item.put("play_count", c.playCount);
            item.put("ranked_score", c.rankedScore);
            item.put("performance", c.performance);
            item.put("country", UserResponseBuilder.countryOf(c.code));
            ranking.add(item);
        }
        resp.put("ranking", ranking);

        ctx.status(200).json(resp);
    }

    private static int pageOf(Context ctx) {
        String page = ctx.queryParam("page");
        try {
            // The upper end keeps page * pageSize inside an int.
            return page == null ? 1 : Math.clamp(Long.parseLong(page.trim()), 1, 1_000_000);
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    private Map<String, Object> teamRow(RankingRepository.TeamRankingRecord record, int mode) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("team", UserResponseBuilder.teamOf(record.team(), config));
        row.put("team_id", record.team().id());
        row.put("ruleset_id", mode);
        row.put("performance", record.performance());
        row.put("ranked_score", record.rankedScore());
        row.put("play_count", record.playCount());
        row.put("member_count", record.members());
        return row;
    }

    private void handleGetTeamRankings(Context ctx, int mode) {
        int page = pageOf(ctx);
        int pageSize = 50;
        int total = databaseManager.rankings().countTeamRankings();

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("cursor", (long) page * pageSize < total ? Map.of("page", page + 1) : null);
        resp.put("total", total);
        resp.put("ranking", databaseManager.rankings().findTeamRankings(mode, page, pageSize).stream()
                .map(record -> teamRow(record, mode)).toList());
        ctx.json(resp);
    }

    /** GET /teams/{team}[/{ruleset}] -- a clan by its id, with its public members. */
    public void handleGetTeam(@NotNull Context ctx) {
        String id = ctx.pathParam("team");
        int mode = UserResponseBuilder.parseMode(ctx.pathParamMap().get("ruleset"));
        RankingRepository.TeamRankingRecord record = id.matches("\\d{1,9}")
                ? databaseManager.rankings().findTeam(Integer.parseInt(id), mode) : null;
        if (record == null) {
            ctx.status(404).json(Map.of("error", "Team not found"));
            return;
        }

        Map<String, Object> statistics = teamRow(record, mode);
        statistics.remove("team");
        // Without pp a clan is unranked, like a player.
        statistics.put("rank", record.performance() > 0 ? record.position() : null);

        Map<String, Object> resp = UserResponseBuilder.teamOf(record.team(), config);
        resp.put("statistics", statistics);
        resp.put("members", databaseManager.rankings().findTeamMembers(record.team().id(), mode).stream().map(member -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("user", UserResponseBuilder.formatCompactUser(member.user(), config));
            row.put("role", member.clanPriv() == 3 ? "owner" : member.clanPriv() == 2 ? "officer" : "member");
            row.put("performance", member.pp());
            return row;
        }).toList());
        ctx.json(resp);
    }

    public void handleGetKudosuRankings(@NotNull Context ctx) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("cursor", null);
        resp.put("total", 0);
        resp.put("ranking", Collections.emptyList());
        ctx.status(200).json(resp);
    }

    public void handleGetSpotlights(@NotNull Context ctx) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("spotlights", Collections.emptyList());
        ctx.status(200).json(resp);
    }
}
