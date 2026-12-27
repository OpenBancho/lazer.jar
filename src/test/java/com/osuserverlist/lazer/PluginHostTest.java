package com.osuserverlist.lazer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import javax.tools.ToolProvider;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.plugin.PluginHost;
import com.osuserverlist.lazer.plugin.api.ScoreAttempt;
import com.osuserverlist.lazer.plugin.api.UserBadge;

import io.javalin.Javalin;

class PluginHostTest {

    private static final String HELLO = "r.scoreCheck(a -> \"hello\");";

    @TempDir
    Path temp;

    private final PluginHost host = new PluginHost(false);

    @Test
    void startsOwnExtensionAndCollectsIt() throws Exception {
        lazerPlugin("hello", "1.0.0", "1", HELLO);
        start();
        assertEquals("started", state("hello"));
        assertEquals("hello", host.scoreProblem(score(1f)));
        host.stop();
    }

    @Test
    void skipsExtensionOfAnotherServerQuietly() throws Exception {
        String api = "com.osuserverlist.koneko.plugin.api";
        plugin("site", "1.0.0", "1", "demo.Site", Map.of(
                api + ".KonekoExtension", "package " + api + "; public interface KonekoExtension {}",
                "demo.Site", "package demo; public class Site implements " + api + ".KonekoExtension {}"));
        start();
        assertEquals("other-server", state("site"));
        host.stop();
    }

    @Test
    void failedRegisterContributesNothing() throws Exception {
        lazerPlugin("broken", "1.0.0", "1", HELLO + " if (true) throw new IllegalStateException(\"no\");");
        start();
        assertEquals("failed", state("broken"));
        assertNull(host.scoreProblem(score(1f)));
        host.stop();
    }

    @Test
    void disabledAndRemovedAreNotStarted() throws Exception {
        lazerPlugin("off", "1.0.0", "1", HELLO);
        lazerPlugin("gone", "1.0.0", "1", HELLO);
        Files.writeString(folder().resolve("state.json"), "{\"disabled\":[\"off\"],\"removed\":[\"gone-1.0.0.jar\"]}");
        start();
        assertEquals("disabled", state("off"));
        assertTrue(status().path("plugins").path("gone").isMissingNode());
        assertNull(host.scoreProblem(score(1f)));
        host.stop();
    }

    @Test
    void damagedStateStillStarts() throws Exception {
        lazerPlugin("hello", "1.0.0", "1", HELLO);
        Files.writeString(folder().resolve("state.json"), "{\"disabled\":[");
        start();
        assertEquals("started", state("hello"));
        host.stop();
    }

    @Test
    void newerApiIsSkipped() throws Exception {
        lazerPlugin("future", "1.0.0", "2", HELLO);
        start();
        assertEquals("failed", state("future"));
        assertNull(host.scoreProblem(score(1f)));
        host.stop();
    }

    @Test
    void throwingListenerDoesNotEscape() throws Exception {
        lazerPlugin("rude", "1.0.0", "1", "r.onScoreSaved(e -> { throw new IllegalStateException(); });"
                + "r.scoreCheck(a -> { throw new IllegalStateException(); });");
        start();
        assertDoesNotThrow(() -> host.scoreSaved(null));
        assertNull(host.scoreProblem(score(1f)));
        host.stop();
    }

    @Test
    void aBrokenBadgeProviderIsSkipped() throws Exception {
        lazerPlugin("badges", "1.0.0", "1", "r.userBadges(id -> { throw new IllegalStateException(); });"
                + "r.userBadges(id -> null);"
                + "r.userBadges(id -> java.util.List.of(new com.osuserverlist.lazer.plugin.api.UserBadge("
                + "java.time.Instant.EPOCH, \"badge of \" + id, \"/x.png\", null)));");
        start();
        assertEquals(List.of(new UserBadge(Instant.EPOCH, "badge of 7", "/x.png", null)), host.userBadges(7));
        host.stop();
    }

    @Test
    void addressesCanBeRefused() throws Exception {
        lazerPlugin("guard", "1.0.0", "1", "r.addressCheck(ip -> { throw new IllegalStateException(); })"
                + ".addressCheck(ip -> ip.equals(\"192.0.2.1\") ? \"banned \" + r.context().running(\"guard\") + r.context().running(\"other\") : null);");
        start();
        assertEquals("banned truefalse", host.addressProblem("192.0.2.1"));
        assertNull(host.addressProblem("192.0.2.2"));
        host.stop();
    }

    @Test
    void failingClientCheckRefusesTheLogin() throws Exception {
        lazerPlugin("rude", "1.0.0", "1", "r.clientCheck((user, ticket) -> { throw new IllegalStateException(); });");
        start();
        assertEquals("the client check failed", host.clientProblem("peppy", "x"));
        host.stop();
    }

    @Test
    void strictServerWithoutACheckRefusesEveryLogin() {
        assertNull(host.clientProblem("peppy", null));
        assertEquals("no anti-cheat plugin is active", new PluginHost(true).clientProblem("peppy", "x"));
    }

    @Test
    void brokenScoreDataIsRefusedWithoutAnyPlugin() {
        assertNull(host.scoreProblem(score(0.5f)));
        assertEquals("Invalid accuracy value: NaN", host.scoreProblem(score(Float.NaN)));
        assertEquals("Invalid accuracy value: 1.5", host.scoreProblem(score(1.5f)));
    }

    @Test
    void serverRouteWinsOverPluginRoute() throws Exception {
        lazerPlugin("routes", "1.0.0", "1", "r.route(\"GET\", \"/taken\", c -> c.result(\"plugin\"));"
                + "r.route(\"get\", \"/free\", c -> c.result(\"plugin\"));");
        start();
        Javalin app = Javalin.create(config -> {
            config.routes.get("/taken", ctx -> ctx.result("server"));
            host.registerRoutes(config);
        }).start("127.0.0.1", 0);
        try {
            assertEquals("server", get(app, "/taken"));
            assertEquals("plugin", get(app, "/free"));
        } finally {
            app.stop();
            host.stop();
        }
    }

    private static String get(Javalin app, String path) throws Exception {
        try (HttpClient client = HttpClient.newHttpClient()) {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + app.port() + path)).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
        }
    }

    private static ScoreAttempt score(float accuracy) {
        return new ScoreAttempt(2, 100, 60, 0, 1000, 1000, accuracy, 50, 10f, true, 0, 50, 0, 0, 0, 0, 0, 60_000);
    }

    private Path folder() throws Exception {
        return Files.createDirectories(temp.resolve("plugins"));
    }

    private void start() throws Exception {
        host.start(folder(), key -> null, Map.of());
    }

    private JsonNode status() throws Exception {
        return new ObjectMapper().readTree(folder().resolve("status/lazer.json").toFile());
    }

    private String state(String id) throws Exception {
        return status().path("plugins").path(id).path("state").asText();
    }

    private void lazerPlugin(String id, String version, String api, String body) throws Exception {
        plugin(id, version, api, "demo.Part", Map.of("demo.Part", """
                package demo;
                public class Part implements com.osuserverlist.lazer.plugin.api.LazerExtension {
                    public void register(com.osuserverlist.lazer.plugin.api.LazerPluginRegistry r) { %s }
                }""".formatted(body)));
    }

    /** Compiles the sources and packs only the extension class, so the API of another server is missing as in real life. */
    private void plugin(String id, String version, String api, String extension, Map<String, String> sources) throws Exception {
        Path work = Files.createDirectories(temp.resolve("work-" + id));
        java.util.List<String> args = new java.util.ArrayList<>(java.util.List.of(
                "-proc:none", "-cp", System.getProperty("java.class.path"), "-d", work.toString()));
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Path file = work.resolve("src").resolve(source.getKey().replace('.', '/') + ".java");
            Files.createDirectories(file.getParent());
            Files.writeString(file, source.getValue());
            args.add(file.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, args.toArray(String[]::new)));

        Manifest manifest = new Manifest();
        Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.putValue("Plugin-Id", id);
        main.putValue("Plugin-Version", version);
        main.putValue("OpenBancho-Api", api);

        try (OutputStream out = Files.newOutputStream(folder().resolve(id + "-" + version + ".jar"));
                JarOutputStream jar = new JarOutputStream(out, manifest)) {
            String entry = extension.replace('.', '/') + ".class";
            jar.putNextEntry(new JarEntry(entry));
            jar.write(Files.readAllBytes(work.resolve(entry)));
            jar.putNextEntry(new JarEntry("META-INF/extensions.idx"));
            jar.write(extension.getBytes());
        }
    }
}
