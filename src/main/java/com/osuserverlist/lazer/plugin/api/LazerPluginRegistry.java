package com.osuserverlist.lazer.plugin.api;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntFunction;

import io.javalin.http.Handler;

/** Everything a plugin can add to lazer.jar. Every method returns the registry, so calls can be chained. */
public interface LazerPluginRegistry {

    LazerContext context();

    /**
     * Adds an HTTP endpoint. An endpoint lazer.jar already has always wins. The plugin checks the caller itself.
     *
     * @param method GET, POST, PUT, PATCH or DELETE
     * @param path   for example {@code /api/v2/my-plugin/list}
     */
    LazerPluginRegistry route(String method, String path, Handler handler);

    /** Runs a task again and again while the server is up, first after one interval. */
    LazerPluginRegistry job(String name, Duration every, Runnable task);

    /** Decides whether a game client may log in. A strict server refuses every login until a plugin offers this. */
    LazerPluginRegistry clientCheck(ClientCheck check);

    /** Can refuse a login because of its IP address. When several plugins check, the first refusal counts. */
    LazerPluginRegistry addressCheck(AddressCheck check);

    /** Refuses scores. Runs after the server's own checks for broken data. */
    LazerPluginRegistry scoreCheck(ScoreCheck check);

    /** Called in the background after a login or a token refresh. */
    LazerPluginRegistry onLogin(Consumer<LoginEvent> listener);

    /** Called after a solo score has been stored, before the client gets its answer. Keep it quick. */
    LazerPluginRegistry onScoreSaved(Consumer<ScoreSavedEvent> listener);

    /**
     * Adds badges to profiles. Called with the player's id every time a full profile is built, so keep it quick. If it
     * throws, the profile is shown without these badges.
     */
    LazerPluginRegistry userBadges(IntFunction<List<UserBadge>> provider);
}
