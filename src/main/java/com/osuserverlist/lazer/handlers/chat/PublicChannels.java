package com.osuserverlist.lazer.handlers.chat;

import com.osuserverlist.lazer.database.DatabaseManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;

/** The channels both servers have. They are rows of the database, and what may be read or written depends on the privileges. */
class PublicChannels {
    private static final Logger logger = LoggerFactory.getLogger(PublicChannels.class);
    private static final long KEEP_MS = 30_000;
    /** The ids up to 1000 are free for these, the ones after it belong to rooms. */
    private static final int FIRST_OTHER_ID = 10;

    record Channel(int id, String name, String topic, int readPriv, int writePriv, boolean autoJoin) {
        boolean mayRead(int privileges) {
            return allows(readPriv, privileges);
        }

        boolean mayWrite(int privileges) {
            return allows(writePriv, privileges);
        }

        /** One of the privileges is enough, as in bancho.jar. */
        private static boolean allows(int required, int privileges) {
            return required == 0 || (required & privileges) != 0;
        }
    }

    private final DatabaseManager database;
    private volatile List<Channel> channels = List.of(new Channel(1, "#osu", "General chat", 1, 2, true));
    private volatile long loadedAt = Long.MIN_VALUE / 2;

    PublicChannels(DatabaseManager database) {
        this.database = database;
    }

    List<Channel> all() {
        long now = System.currentTimeMillis();
        if (now - loadedAt > KEEP_MS) {
            loadedAt = now;
            load();
        }
        return channels;
    }

    Channel byId(int id) {
        return all().stream().filter(c -> c.id == id).findFirst().orElse(null);
    }

    Channel byName(String name) {
        return all().stream().filter(c -> c.name.equalsIgnoreCase(name)).findFirst().orElse(null);
    }

    private void load() {
        List<Channel> found = new ArrayList<>();
        try (Connection conn = database.getConnection();
             PreparedStatement stmt = conn.prepareStatement(
                     "SELECT id, name, topic, read_priv, write_priv, auto_join FROM channels ORDER BY id");
             ResultSet rs = stmt.executeQuery()) {
            while (rs.next()) {
                String name = rs.getString("name");
                found.add(new Channel(idOf(name, rs.getInt("id")), name, rs.getString("topic"), rs.getInt("read_priv"),
                        rs.getInt("write_priv"), rs.getBoolean("auto_join")));
            }
        } catch (SQLException e) {
            logger.error("Could not load the channels: {}", e.getMessage());
            return;
        }
        if (!found.isEmpty()) channels = List.copyOf(found);
    }

    /** The first three have always had these ids here, whatever the row says. */
    static int idOf(String name, int rowId) {
        return switch (name) {
            case "#osu" -> 1;
            case "#lobby" -> 2;
            case "#announce" -> 3;
            default -> FIRST_OTHER_ID + rowId;
        };
    }
}
