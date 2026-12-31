package com.osuserverlist.lazer.plugin;

import com.osuserverlist.shared.plugin.PluginFolder;
import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.IntFunction;
import java.util.function.UnaryOperator;

import org.pf4j.JarPluginManager;
import org.pf4j.PluginState;
import org.pf4j.PluginWrapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.osuserverlist.shared.plugin.PluginFolder.Status;
import com.osuserverlist.lazer.plugin.api.AddressCheck;
import com.osuserverlist.lazer.plugin.api.ClientCheck;
import com.osuserverlist.lazer.plugin.api.LazerContext;
import com.osuserverlist.lazer.plugin.api.LazerExtension;
import com.osuserverlist.lazer.plugin.api.LazerPluginRegistry;
import com.osuserverlist.lazer.plugin.api.LoginEvent;
import com.osuserverlist.lazer.plugin.api.ScoreAttempt;
import com.osuserverlist.lazer.plugin.api.ScoreCheck;
import com.osuserverlist.lazer.plugin.api.ScoreSavedEvent;
import com.osuserverlist.lazer.plugin.api.UserBadge;

import io.javalin.config.JavalinConfig;
import io.javalin.http.Handler;
import io.javalin.http.HandlerType;

/**
 * Starts the lazer.jar parts of the installed plugins and passes the server's events to them.
 *
 * <p>Nothing a plugin does may stop the server: a jar that cannot start is logged and skipped, and an exception from a
 * listener stays here.</p>
 */
public final class PluginHost {

    private static final Logger logger = LoggerFactory.getLogger("Plugins");

    private record Route(String method, String path, Handler handler) {
    }

    private record Job(String name, Duration every, Runnable task) {
    }

    /** Everything registered so far. One of these is filled per plugin and merged only when the plugin started. */
    private static final class Contributions {
        final List<Route> routes = new ArrayList<>();
        final List<Job> jobs = new ArrayList<>();
        final List<Consumer<LoginEvent>> login = new ArrayList<>();
        final List<Consumer<ScoreSavedEvent>> scoreSaved = new ArrayList<>();
        final List<ClientCheck> clientChecks = new ArrayList<>();
        final List<AddressCheck> addressChecks = new ArrayList<>();
        final List<ScoreCheck> scoreChecks = new ArrayList<>();
        final List<IntFunction<List<UserBadge>>> userBadges = new ArrayList<>();

        void addAll(Contributions other) {
            routes.addAll(other.routes);
            jobs.addAll(other.jobs);
            login.addAll(other.login);
            scoreSaved.addAll(other.scoreSaved);
            clientChecks.addAll(other.clientChecks);
            addressChecks.addAll(other.addressChecks);
            scoreChecks.addAll(other.scoreChecks);
            userBadges.addAll(other.userBadges);
        }
    }

    // Filled by start(), before the server accepts connections, and only read afterwards.
    private final Contributions all = new Contributions();
    private final List<LazerExtension> running = new ArrayList<>();
    private boolean strictClient;
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "lazer-plugin-jobs");
        thread.setDaemon(true);
        return thread;
    });
    private JarPluginManager manager;

    /** @param strictClient whether logins need a plugin's approval, see {@link #clientProblem} */
    public PluginHost(boolean strictClient) {
        this.strictClient = strictClient;
    }

    /** For the setting of the staff panel, which is only known once the database is there. Before {@link #start}. */
    public void setStrictClient(boolean strictClient) {
        this.strictClient = strictClient;
    }

    /** @param services internal objects plugins may ask for, by their class */
    public void start(Path folder, UnaryOperator<String> env, Map<Class<?>, Object> services) {
        Map<String, Status> status = new LinkedHashMap<>();

        try {
            Files.createDirectories(folder);
            manager = PluginFolder.manager(folder, PluginFolder.readState(folder));
            manager.loadPlugins();
            manager.startPlugins();
        } catch (IOException | RuntimeException e) {
            logger.error("The plugins in <{}> could not be loaded", folder.toAbsolutePath(), e);
        }

        if (manager != null) {
            for (PluginWrapper plugin : manager.getPlugins()) {
                status.put(plugin.getPluginId(),
                        new Status(plugin.getDescriptor().getVersion(), startPlugin(plugin, folder, env, services)));
            }
        }

        PluginFolder.writeStatus(folder, "lazer", status);
        logger.info("Plugins: {}", status.isEmpty() ? "none installed" : status);
        if (strictClient && all.clientChecks.isEmpty()) {
            logger.error("CLIENT_MODE=strict, but no running plugin checks the game client: every login is refused");
        }
    }

    private String startPlugin(PluginWrapper plugin, Path folder, UnaryOperator<String> env, Map<Class<?>, Object> services) {
        String id = plugin.getPluginId();

        if (plugin.getPluginState() == PluginState.DISABLED) {
            return "disabled";
        }
        if (plugin.getPluginState() != PluginState.STARTED) {
            return "failed";
        }
        if (!PluginFolder.supported(plugin)) {
            logger.warn("<{}> needs a newer lazer.jar and was not started", id);
            return "failed";
        }

        Contributions own = new Contributions();
        List<LazerExtension> extensions;

        try {
            extensions = PluginFolder.extensions(manager, id, LazerExtension.class);
            Registry registry = new Registry(new Context(id, manager, strictClient, folder.resolve("data").resolve(id), env, services), own);
            for (LazerExtension extension : extensions) {
                extension.register(registry);
            }
        } catch (Exception | LinkageError e) {
            logger.error("<{}> failed to start and is not used", id, e);
            return "failed";
        }

        all.addAll(own);
        running.addAll(extensions);
        return extensions.isEmpty() ? "other-server" : "started";
    }

    public void stop() {
        scheduler.shutdownNow();
        for (LazerExtension extension : running) {
            safely("onStop", extension::onStop);
        }
        running.clear();

        if (manager != null) {
            // Unloading also closes the jars, which Windows keeps locked otherwise.
            safely("stop", manager::unloadPlugins);
        }
    }

    public void scheduleJobs() {
        for (Job job : all.jobs) {
            long millis = job.every().toMillis();
            // On a thread of its own, so a slow job does not hold up the others.
            Runnable run = () -> Thread.ofVirtual().start(() -> safely("job " + job.name(), job.task()));
            scheduler.scheduleAtFixedRate(run, millis, millis, TimeUnit.MILLISECONDS);
        }
    }

    /** Call this after the server's own routes: Javalin uses the first route that matches. */
    public void registerRoutes(JavalinConfig config) {
        for (Route route : all.routes) {
            try {
                config.routes.addHttpHandler(HandlerType.findOrCreate(route.method().toUpperCase(Locale.ROOT)), route.path(), route.handler());
            } catch (IllegalArgumentException e) {
                logger.error("The plugin route <{} {}> is not used: {}", route.method(), route.path(), e.getMessage());
            }
        }
    }

    public void loggedIn(LoginEvent event) {
        for (Consumer<LoginEvent> listener : all.login) {
            Thread.ofVirtual().start(() -> safely("onLogin", () -> listener.accept(event)));
        }
    }

    public void scoreSaved(ScoreSavedEvent event) {
        all.scoreSaved.forEach(listener -> safely("onScoreSaved", () -> listener.accept(event)));
    }

    /**
     * Why this client may not log in, or null when it may.
     *
     * <p>Refuses when in doubt: a strict server without a working check must not let everybody in.</p>
     */
    public String clientProblem(String username, String ticket) {
        if (strictClient && all.clientChecks.isEmpty()) {
            return "no anti-cheat plugin is active";
        }

        for (ClientCheck check : all.clientChecks) {
            try {
                String problem = check.problem(username, ticket);
                if (problem != null) {
                    return problem;
                }
            } catch (RuntimeException | LinkageError e) {
                logger.error("A plugin failed in clientCheck", e);
                return "the client check failed";
            }
        }
        return null;
    }

    /** Why a plugin does not accept this address, or null. */
    public String addressProblem(String ip) {
        for (AddressCheck check : all.addressChecks) {
            try {
                String refusal = check.refusal(ip);
                if (refusal != null) {
                    return refusal;
                }
            } catch (RuntimeException | LinkageError e) {
                logger.error("A plugin failed in addressCheck", e);
            }
        }
        return null;
    }

    /** Why this score is refused, or null when it is fine. */
    public String scoreProblem(ScoreAttempt attempt) {
        String problem = ScoreRules.problem(attempt);
        if (problem != null) {
            return problem;
        }

        for (ScoreCheck check : all.scoreChecks) {
            try {
                problem = check.problem(attempt);
                if (problem != null) {
                    return problem;
                }
            } catch (RuntimeException | LinkageError e) {
                logger.error("A plugin failed in scoreCheck; the score is accepted", e);
            }
        }
        return null;
    }

    /** The badges the plugins give this player. */
    public List<UserBadge> userBadges(int userId) {
        List<UserBadge> badges = new ArrayList<>();
        for (IntFunction<List<UserBadge>> provider : all.userBadges) {
            // List.copyOf refuses null entries, so a broken list is skipped as a whole.
            safely("userBadges", () -> badges.addAll(List.copyOf(provider.apply(userId))));
        }
        return badges;
    }

    private static void safely(String what, Runnable action) {
        try {
            action.run();
        } catch (RuntimeException | LinkageError e) {
            logger.error("A plugin failed in {}", what, e);
        }
    }

    private record Context(String pluginId, JarPluginManager manager, boolean strictClient, Path folder, UnaryOperator<String> environment, Map<Class<?>, Object> services)
            implements LazerContext {

        @Override
        public Logger logger() {
            return LoggerFactory.getLogger("Plugin/" + pluginId);
        }

        @Override
        public boolean running(String other) {
            PluginWrapper plugin = manager.getPlugin(other);
            return plugin != null && plugin.getPluginState() == PluginState.STARTED;
        }

        @Override
        public String env(String key, String fallback) {
            String value = environment.apply(key);
            return value == null || value.isBlank() ? fallback : value;
        }

        @Override
        public Path dataDir() {
            try {
                return Files.createDirectories(folder);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public Properties settings() {
            Properties properties = new Properties();
            Path file = folder.resolve("settings.properties");
            if (Files.exists(file)) {
                try (Reader reader = Files.newBufferedReader(file)) {
                    properties.load(reader);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }
            return properties;
        }

        @Override
        public <T> T service(Class<T> type) {
            Object service = services.get(type);
            if (service == null) {
                throw new IllegalArgumentException("lazer.jar does not offer <" + type.getName() + ">");
            }
            return type.cast(service);
        }
    }

    private record Registry(LazerContext context, Contributions own) implements LazerPluginRegistry {

        @Override
        public LazerPluginRegistry route(String method, String path, Handler handler) {
            own.routes.add(new Route(method, path, handler));
            return this;
        }

        @Override
        public LazerPluginRegistry job(String name, Duration every, Runnable task) {
            if (every.toMillis() < 1) {
                throw new IllegalArgumentException("The job <" + name + "> needs an interval");
            }
            own.jobs.add(new Job(name, every, task));
            return this;
        }

        @Override
        public LazerPluginRegistry onLogin(Consumer<LoginEvent> listener) {
            own.login.add(listener);
            return this;
        }

        @Override
        public LazerPluginRegistry onScoreSaved(Consumer<ScoreSavedEvent> listener) {
            own.scoreSaved.add(listener);
            return this;
        }

        @Override
        public LazerPluginRegistry clientCheck(ClientCheck check) {
            own.clientChecks.add(check);
            return this;
        }

        @Override
        public LazerPluginRegistry addressCheck(AddressCheck check) {
            own.addressChecks.add(check);
            return this;
        }

        @Override
        public LazerPluginRegistry scoreCheck(ScoreCheck check) {
            own.scoreChecks.add(check);
            return this;
        }

        @Override
        public LazerPluginRegistry userBadges(IntFunction<List<UserBadge>> provider) {
            own.userBadges.add(provider);
            return this;
        }
    }
}
