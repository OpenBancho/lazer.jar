package com.osuserverlist.lazer.handlers.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.config.ServerConfig;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Map;

/**
 * POST /users: creating an account inside the game. bancho.jar has the rules and creates the account, for the stable client and the
 * website as well, so the form goes there as it is.
 */
public final class RegistrationHandler {

    private static final Logger logger = LoggerFactory.getLogger(RegistrationHandler.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_FORM_BYTES = 16 * 1024;

    private final ServerConfig config;
    private final HttpClient http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();

    public RegistrationHandler(ServerConfig config) {
        this.config = config;
    }

    public void handle(@NotNull Context ctx) throws IOException {
        byte[] form = ctx.bodyInputStream().readNBytes(MAX_FORM_BYTES + 1);
        if (form.length == 0 || form.length > MAX_FORM_BYTES || ctx.contentType() == null) {
            ctx.status(400).json(Map.of("error", "Fill in a username, an email address and a password."));
            return;
        }
        // X-Real-IP is set by nginx. bancho.jar limits the new accounts of one address, so it has to be the player's.
        String clientIp = ctx.header("X-Real-IP");
        try {
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create(config.banchoUrl + "/users"))
                    .timeout(Duration.ofSeconds(20))
                    .header("Content-Type", ctx.contentType())
                    .header("X-Real-IP", clientIp == null || clientIp.isBlank() ? ctx.ip() : clientIp.trim())
                    .POST(BodyPublishers.ofByteArray(form)).build(), BodyHandlers.ofString());
            int status = answer.statusCode();
            if (status == 200) {
                ctx.status(200).json(Map.of("status", "ok"));
            } else if (isJsonObject(answer.body())) {
                ctx.status(status).contentType("application/json").result(answer.body());
            } else {
                ctx.status(status == 404 ? 503 : status).json(Map.of("error", message(status)));
            }
        } catch (IOException e) {
            logger.error("bancho.jar did not take a registration ({}): {}", config.banchoUrl, e.toString());
            ctx.status(503).json(Map.of("error", message(503)));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ctx.status(503).json(Map.of("error", message(503)));
        }
    }

    /** The game shows the text under "error" and has no words of its own for a refused registration. */
    static String message(int status) {
        return switch (status) {
            case 400 -> "Fill in a username, an email address and a password.";
            case 429 -> "Too many accounts were created from your address. Try again in an hour.";
            default -> "Accounts cannot be created in the game right now. Try the website.";
        };
    }

    static boolean isJsonObject(String body) {
        try {
            return JSON.readTree(body) instanceof com.fasterxml.jackson.databind.node.ObjectNode;
        } catch (IOException e) {
            return false;
        }
    }
}
