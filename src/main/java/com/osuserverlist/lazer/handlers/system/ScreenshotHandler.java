package com.osuserverlist.lazer.handlers.system;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.RateLimiter;
import com.osuserverlist.lazer.config.ServerConfig;
import com.osuserverlist.lazer.models.User;
import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;

/** Screenshots players share from the game. */
public class ScreenshotHandler {
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    private final AuthService authService;
    private final ServerConfig config;
    /** The same number an hour as on bancho.jar. */
    private final RateLimiter uploads = new RateLimiter(20, 3_600_000L);

    public ScreenshotHandler(AuthService authService, ServerConfig config) {
        this.authService = authService;
        this.config = config;
    }

    /** POST /api/v2/screenshots */
    public void handleUpload(@NotNull Context ctx) throws IOException {
        User user = authService.requireSpeaker(ctx);
        if (user == null) return;
        String key = "user:" + user.id;
        if (uploads.isBlocked(key)) {
            ctx.status(429).json(Map.of("error", "Too many screenshots. Try again later."));
            return;
        }

        UploadedFile file = ctx.uploadedFile("screenshot");
        if (file == null || file.size() > MAX_BYTES) {
            ctx.status(422).json(Map.of("error", "A screenshot of at most 8 MB is required"));
            return;
        }
        byte[] bytes = file.content().readAllBytes();
        String extension = extension(bytes);
        if (extension == null) {
            ctx.status(422).json(Map.of("error", "Only PNG and JPEG are allowed"));
            return;
        }

        uploads.recordFailure(key);
        String name = UUID.randomUUID() + "." + extension;
        Files.createDirectories(config.screenshotsDir);
        Files.write(config.screenshotsDir.resolve(name), bytes);
        ctx.status(200).json(Map.of("url", config.baseUrl() + "/ss/" + name));
    }

    /** GET /ss/{file} */
    public void handleGet(@NotNull Context ctx) throws IOException {
        String name = ctx.pathParam("file");
        Path file = config.screenshotsDir.resolve(name.matches("[0-9a-f-]{36}\\.(png|jpg)") ? name : "none");
        if (!Files.isRegularFile(file)) {
            ctx.status(404).result("No such screenshot.");
            return;
        }
        ctx.contentType(name.endsWith(".png") ? "image/png" : "image/jpeg");
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Cache-Control", "public, max-age=31536000, immutable");
        ctx.result(Files.readAllBytes(file));
    }

    /** What the bytes really are, or null when they are no picture we take. */
    static String extension(byte[] bytes) {
        int end = bytes.length;
        if (end > 8 && bytes[0] == (byte) 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G') return "png";
        if (end > 4 && bytes[0] == (byte) 0xFF && bytes[1] == (byte) 0xD8
                && bytes[end - 2] == (byte) 0xFF && bytes[end - 1] == (byte) 0xD9) return "jpg";
        return null;
    }
}
