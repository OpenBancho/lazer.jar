package com.osuserverlist.lazer.plugin.api;

import java.nio.file.Path;
import java.util.Properties;

import org.slf4j.Logger;

/** What the server lends to a plugin. */
public interface LazerContext {

    /** The id from {@code Plugin-Id} in the jar manifest. */
    String pluginId();

    Logger logger();

    /** Whether another plugin is installed and switched on, so two that do the same can keep out of each other's way. */
    boolean running(String pluginId);

    /** A value of the server's environment or {@code .env} file. */
    String env(String key, String fallback);

    /** Whether the server runs with {@code CLIENT_MODE=strict}: only clients a plugin vouches for may log in. */
    boolean strictClient();

    /** {@code <plugins>/data/<id>}, created on demand and shared with the plugin's parts on the other servers. */
    Path dataDir();

    /** {@code settings.properties} from {@link #dataDir()}, read again on every call; empty when there is no such file. */
    Properties settings();

    /**
     * An internal object of the server, such as {@code com.osuserverlist.lazer.database.DatabaseManager}. Internals are not
     * part of the plugin API and can change with any release.
     *
     * @throws IllegalArgumentException when the server does not offer that type
     */
    <T> T service(Class<T> type);
}
