package com.osuserverlist.lazer.handlers.beatmaps;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.database.BeatmapRepository;
import com.osuserverlist.lazer.models.BeatmapRecord;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * The beatmap listing of the game. The maps come from a mirror of osu!, which knows neither the players of this server nor every
 * filter of the game: favourites and played maps are looked up here, and what the mirror cannot filter is filtered out afterwards.
 */
class MapSearch {
    private static final Logger logger = LoggerFactory.getLogger(MapSearch.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int PAGE = 50;
    /** With a filter the mirror does not know, a page of the game needs several of the mirror. */
    private static final int MOST_REQUESTS = 5;

    /** What the game asks for. {@code offset} counts the sets of the mirror, or of our list, that were looked through already. */
    record Request(String text, int mode, String category, String sort, boolean descending, int genre, int language,
                   Set<String> extras, List<String> grades, String played, boolean nsfw, int offset, int viewer) {

        static Request of(Function<String, String> parameter, int viewer) {
            String sort = Objects.requireNonNullElse(parameter.apply("sort"), "ranked_desc").toLowerCase(Locale.ROOT);
            int split = sort.lastIndexOf('_');
            String cursor = parameter.apply("cursor[offset]");
            if (cursor == null) cursor = parameter.apply("cursor_string");
            return new Request(Objects.requireNonNullElse(parameter.apply("q"), "").strip(), number(parameter.apply("m"), -1),
                    Objects.requireNonNullElse(parameter.apply("s"), "leaderboard").toLowerCase(Locale.ROOT),
                    split > 0 ? sort.substring(0, split) : sort, !sort.endsWith("_asc"),
                    number(parameter.apply("g"), 0), number(parameter.apply("l"), 0),
                    Set.copyOf(words(parameter.apply("e"))), words(parameter.apply("r")).stream().map(g -> g.toUpperCase(Locale.ROOT)).toList(),
                    parameter.apply("played"), !"false".equals(parameter.apply("nsfw")), Math.max(0, number(cursor, 0)), viewer);
        }

        private static List<String> words(String list) {
            return list == null || list.isBlank() ? List.of() : List.of(list.toLowerCase(Locale.ROOT).split("\\."));
        }

        private static int number(String text, int otherwise) {
            return text != null && text.strip().matches("-?\\d{1,9}") ? Integer.parseInt(text.strip()) : otherwise;
        }

        /** Whether only sets can fit that this server knows by itself: those of the player. */
        boolean isAboutThePlayer() {
            return category.equals("favourites") || "played".equals(played) || !grades.isEmpty();
        }
    }

    record Page(List<JsonNode> sets, int total, Integer next) { }

    private final BeatmapHandler maps;
    private final BeatmapRepository repository;
    private final ServerConfig config;
    private final HttpClient http;

    MapSearch(BeatmapHandler maps, BeatmapRepository repository, ServerConfig config, HttpClient http) {
        this.maps = maps;
        this.repository = repository;
        this.config = config;
        this.http = http;
    }

    Page find(Request request) {
        if (request.isAboutThePlayer()) return ofThePlayer(request);
        if (request.category().equals("mine")) return pageOf(sort(submitted(request), request), request.offset());
        try {
            return ofTheMirror(request);
        } catch (IOException | IllegalArgumentException e) {
            logger.warn("The search of the mirror failed: {}. Only maps that are here already are shown.", e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        List<Integer> ids = repository.findBeatmapsetIdsLocal(request.text(), request.mode(), BeatmapHandler.statusesOf(request.category()), PAGE, request.offset());
        int total = repository.countBeatmapsetsLocal(request.text(), request.mode(), BeatmapHandler.statusesOf(request.category()));
        return new Page(sort(setsOf(ids, request.viewer()), request), total, request.offset() + PAGE < total ? request.offset() + PAGE : null);
    }

    private Page ofTheMirror(Request request) throws IOException, InterruptedException {
        Predicate<JsonNode> fits = filterOf(request);
        List<JsonNode> found = new ArrayList<>(request.offset() == 0 ? submitted(request) : List.of());
        Set<Integer> favourites = request.viewer() > 0 ? repository.favouriteSets(request.viewer()) : Set.of();
        int offset = request.offset();
        boolean more = true;
        for (int i = 0; i < MOST_REQUESTS && more && found.size() < PAGE; i++) {
            JsonNode answer = ask(request, offset);
            JsonNode sets = answer.isArray() ? answer : answer.path("beatmapsets");
            for (JsonNode set : sets) {
                if (!fits.test(set)) continue;
                if (favourites.contains(set.path("id").asInt())) ((ObjectNode) set).put("has_favourited", true);
                found.add(set);
            }
            offset += sets.size();
            more = sets.size() >= PAGE;
        }
        // Nobody knows how many there are; the game shows the number, so it is at least what one has seen.
        return new Page(sort(found, request), offset + (more ? PAGE : 0), more ? offset : null);
    }

    /** What the mirror could not filter by. */
    private Predicate<JsonNode> filterOf(Request request) {
        Predicate<JsonNode> fits = set -> set.isObject();
        if (!request.nsfw()) fits = fits.and(set -> !set.path("nsfw").asBoolean());
        if (request.genre() > 0) fits = fits.and(set -> set.path("genre_id").asInt(set.path("genre").path("id").asInt()) == request.genre());
        if (request.language() > 0) fits = fits.and(set -> set.path("language_id").asInt(set.path("language").path("id").asInt()) == request.language());
        if (request.extras().contains("video")) fits = fits.and(set -> set.path("video").asBoolean());
        if (request.extras().contains("storyboard")) fits = fits.and(set -> set.path("storyboard").asBoolean());
        if (request.mode() >= 0) fits = fits.and(set -> hasMode(set, request.mode()));
        if ("unplayed".equals(request.played()) && request.viewer() > 0) {
            Set<Integer> played = repository.playedSets(request.viewer(), List.of());
            fits = fits.and(set -> !played.contains(set.path("id").asInt()));
        }
        return fits;
    }

    private static boolean hasMode(JsonNode set, int mode) {
        for (JsonNode map : set.path("beatmaps")) if (map.path("mode_int").asInt() == mode) return true;
        return false;
    }

    private JsonNode ask(Request request, int offset) throws IOException, InterruptedException {
        List<String> parameters = new ArrayList<>(List.of("amount=" + PAGE, "limit=" + PAGE, "offset=" + offset));
        if (!request.text().isEmpty()) parameters.add("query=" + URLEncoder.encode(request.text(), StandardCharsets.UTF_8));
        if (request.mode() >= 0) parameters.add("mode=" + request.mode());
        if (!request.category().equals("any")) {
            parameters.add("status=" + String.join(",", BeatmapHandler.statusesOf(request.category()).stream().map(String::valueOf).toList()));
        }
        String order = mirrorSort(request);
        if (order != null) parameters.add("sort=" + order + (request.descending() ? ":desc" : ":asc"));
        String address = config.beatmapSearch() + "?" + String.join("&", parameters);
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(address)).timeout(Duration.ofSeconds(8))
                .header("User-Agent", "lazer.jar/" + config.serverVersion).build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new IOException("it answered " + response.statusCode());
        return JSON.readTree(response.body());
    }

    /** The name osu.direct has for an order; null leaves it to the mirror, which puts the best matches or the newest first. */
    static String mirrorSort(Request request) {
        return switch (request.sort()) {
            case "title" -> "title";
            case "artist" -> "artist";
            case "difficulty" -> "beatmaps.difficulty_rating";
            case "updated" -> "last_updated";
            case "plays" -> "play_count";
            case "favourites", "rating" -> "favourite_count";
            case "ranked" -> "ranked_date";
            default -> null;
        };
    }

    /** Favourites, played maps and maps with a certain grade. */
    private Page ofThePlayer(Request request) {
        if (request.viewer() <= 0) return new Page(List.of(), 0, null);
        Set<Integer> ids = new LinkedHashSet<>(request.category().equals("favourites") ? repository.favouriteSets(request.viewer())
                : repository.playedSets(request.viewer(), request.grades()));
        if (request.category().equals("favourites") && ("played".equals(request.played()) || !request.grades().isEmpty())) {
            ids.retainAll(repository.playedSets(request.viewer(), request.grades()));
        }
        List<Integer> statuses = request.category().equals("favourites") ? BeatmapHandler.statusesOf("any") : BeatmapHandler.statusesOf(request.category());
        ids.retainAll(repository.matchingSets(ids, request.text(), statuses));
        List<JsonNode> sets = new ArrayList<>(setsOf(ids, request.viewer()));
        sets.removeIf(filterOf(request).negate());
        return pageOf(sort(sets, request), request.offset());
    }

    private static Page pageOf(List<JsonNode> sets, int offset) {
        int start = Math.min(offset, sets.size()), end = Math.min(start + PAGE, sets.size());
        return new Page(sets.subList(start, end), sets.size(), end < sets.size() ? end : null);
    }

    /** What players submitted here, which no mirror has. */
    private List<JsonNode> submitted(Request request) {
        boolean mine = request.category().equals("mine");
        if (mine && request.viewer() == 0) return List.of();
        return setsOf(repository.findSubmittedSetIds(request.text(), request.mode(), BeatmapHandler.statusesOf(request.category()), mine ? request.viewer() : 0),
                request.viewer()).stream().filter(mine ? set -> true : filterOf(request)).toList();
    }

    private List<JsonNode> setsOf(Collection<Integer> ids, int viewer) {
        List<JsonNode> sets = new ArrayList<>();
        for (int id : ids) {
            List<BeatmapRecord> difficulties = repository.findBeatmapsBySetId(id);
            if (!difficulties.isEmpty()) sets.add(JSON.valueToTree(maps.formatBeatmapset(id, difficulties, viewer)));
        }
        return sets;
    }

    /** Mirrors sort in their own way, or not at all. Within a page the order is always the one the player chose. */
    static List<JsonNode> sort(List<JsonNode> sets, Request request) {
        Comparator<JsonNode> order = switch (request.sort()) {
            case "title", "artist" -> Comparator.comparing(set -> set.path(request.sort()).asText().toLowerCase(Locale.ROOT));
            case "plays" -> Comparator.comparingLong(set -> set.path("play_count").asLong());
            case "favourites" -> Comparator.comparingLong(set -> set.path("favourite_count").asLong());
            case "difficulty" -> Comparator.comparingDouble(MapSearch::hardest);
            case "updated" -> Comparator.comparing(set -> set.path("last_updated").asText());
            default -> null;
        };
        if (order == null) return sets;
        List<JsonNode> sorted = new ArrayList<>(sets);
        sorted.sort(request.descending() ? order.reversed() : order);
        return sorted;
    }

    private static double hardest(JsonNode set) {
        double most = 0;
        for (JsonNode map : set.path("beatmaps")) most = Math.max(most, map.path("difficulty_rating").asDouble());
        return most;
    }
}
