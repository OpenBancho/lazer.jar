package com.osuserverlist.lazer.handlers.beatmaps;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.TokenStore;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.models.User;

import io.javalin.http.Context;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.params.SetParams;

/**
 * Submitting a beatmap from the editor. bancho.jar keeps the beatmaps players submit, also those of the stable client, so the requests
 * go there. This server only makes sure who sends them.
 */
public final class BeatmapSubmissionHandler {

    private static final Logger logger = LoggerFactory.getLogger(BeatmapSubmissionHandler.class);

    private final AuthService authService;
    private final TokenStore tokenStore;
    private final ServerConfig config;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();

    public BeatmapSubmissionHandler(AuthService authService, TokenStore tokenStore, ServerConfig config) {
        this.authService = authService;
        this.tokenStore = tokenStore;
        this.config = config;
    }

    /** PUT /beatmap-submission/beatmapsets */
    public void handleStart(@NotNull Context ctx) {
        forward(ctx, "/api/v1/lazer/beatmapsets");
    }

    /** PUT and PATCH /beatmap-submission/beatmapsets/{id} */
    public void handleUpload(@NotNull Context ctx) {
        String id = ctx.pathParam("id");
        if (!id.matches("\\d{1,10}")) {
            ctx.status(404).json(Map.of("error", "Beatmapset not found"));
            return;
        }
        forward(ctx, "/api/v1/lazer/beatmapsets/" + id);
    }

    private void forward(Context ctx, String path) {
        User user = authService.caller(ctx);
        if (user == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }
        if (AuthService.isRestricted(user)) {
            ctx.status(403).json(Map.of("error", "Your account is restricted"));
            return;
        }
        if (tokenStore.getJedisPool() == null) {
            unavailable(ctx);
            return;
        }
        // Both servers share Redis, so a ticket in there proves who the request is from. bancho.jar takes it out again.
        String ticket = UUID.randomUUID().toString();
        try (Jedis jedis = tokenStore.getJedisPool().getResource()) {
            jedis.set("bjar:lazer-submission:" + ticket, String.valueOf(user.id), SetParams.setParams().ex(60));
        }
        long length = ctx.req().getContentLengthLong();
        BodyPublisher stream = BodyPublishers.ofInputStream(ctx::bodyInputStream);
        HttpRequest request = HttpRequest.newBuilder(URI.create(config.banchoUrl + path))
                .timeout(Duration.ofMinutes(10))
                .header("X-Lazer-Ticket", ticket)
                .header("Content-Type", ctx.contentType() == null ? "application/json" : ctx.contentType())
                .method(ctx.req().getMethod(), length > 0 ? BodyPublishers.fromPublisher(stream, length) : stream)
                .build();
        try {
            HttpResponse<byte[]> answer = http.send(request, BodyHandlers.ofByteArray());
            // The client takes a 401 as "logged out", and that can only come from this server.
            ctx.status(answer.statusCode() == 401 ? 403 : answer.statusCode());
            if (answer.body().length > 0) {
                ctx.contentType("application/json").result(answer.body());
            }
        } catch (IOException e) {
            logger.error("bancho.jar did not take a beatmap submission ({}): {}", config.banchoUrl, e.toString());
            unavailable(ctx);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            unavailable(ctx);
        }
    }

    /** A set players submitted to this server. The mirrors do not have it. */
    boolean sendSubmittedSet(Context ctx, int setId, boolean noVideo) {
        try {
            HttpResponse<InputStream> answer = http.send(HttpRequest.newBuilder(URI.create(config.banchoUrl + "/d/" + setId + (noVideo ? "n" : "")))
                    .timeout(Duration.ofMinutes(2)).build(), BodyHandlers.ofInputStream());
            if (answer.statusCode() != 200) {
                answer.body().close();
                return false;
            }
            answer.headers().firstValue("Content-Disposition").ifPresent(value -> ctx.header("Content-Disposition", value));
            answer.headers().firstValue("Content-Length").ifPresent(value -> ctx.header("Content-Length", value));
            ctx.contentType("application/x-osu-beatmap-archive").result(answer.body());
            return true;
        } catch (IOException e) {
            logger.error("Set {} could not be loaded from bancho.jar ({}): {}", setId, config.banchoUrl, e.toString());
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static void unavailable(Context ctx) {
        ctx.status(503).json(Map.of("error", "Beatmap submission is not available right now"));
    }
}
