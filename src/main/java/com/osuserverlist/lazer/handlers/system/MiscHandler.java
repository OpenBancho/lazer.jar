package com.osuserverlist.lazer.handlers.system;

import com.osuserverlist.lazer.config.ServerConfig;
import io.javalin.http.Context;
import io.javalin.http.Handler;
import org.jetbrains.annotations.NotNull;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

public class MiscHandler implements Handler {
    private final ServerConfig config;

    public MiscHandler(ServerConfig config) {
        this.config = config;
    }

    /** A file bancho.jar keeps, from our own data folder or the one next door; null when it is in neither. */
    private static Path asset(String folder, String filename) {
        for (String root : new String[] { "data", "../bancho.jar/data" }) {
            Path file = Path.of(root, "assets", folder, filename).toAbsolutePath().normalize();
            if (Files.isRegularFile(file)) return file;
        }
        return null;
    }

    @Override
    public void handle(@NotNull Context ctx) throws Exception {
        String path = ctx.path();

        if (path.contains("seasonal-backgrounds")) {
            ctx.status(200).json(Map.of(
                    "ends_at", "9999-12-31T23:59:59Z",
                    "backgrounds", config.backgrounds().stream().map(url -> Map.of("url", url)).toList()
            ));
            return;
        }

        if (path.contains("beatmapset-favourites")) {
            ctx.status(200).json(Map.of("beatmapset_ids", Collections.emptyList()));
            return;
        }

        if (path.startsWith("/api/v1/banner/")) {
            String filename = ctx.pathParam("file");
            if (filename.matches("[0-9A-Za-z_.-]+")) {
                Path target = asset("banners", filename);
                if (target != null) {
                    ctx.contentType("image/png");
                    ctx.header("Cache-Control", "public, max-age=60");
                    ctx.result(Files.readAllBytes(target));
                    return;
                }
            }
            ctx.status(404).result("No such banner.");
            return;
        }

        if (path.startsWith("/a/") || path.startsWith("/avatar/")) {
            String id = ctx.pathParam("id");
            if (!id.matches("[0-9A-Za-z_-]{1,32}(\\.png)?")) {
                ctx.status(404).result("No such avatar.");
                return;
            }
            String filename = id.endsWith(".png") ? id : (id + ".png");
            Path target = asset("avatars", filename);
            if (target == null) target = asset("avatars", "default.png");
            if (target != null) {
                ctx.contentType("image/png");
                ctx.header("Cache-Control", "public, max-age=60");
                ctx.result(Files.readAllBytes(target));
                return;
            }
            ctx.status(404).result("No such avatar.");
            return;
        }

        ctx.status(200).json(Collections.emptyMap());
    }
}
