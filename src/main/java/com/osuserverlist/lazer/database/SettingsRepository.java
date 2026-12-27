package com.osuserverlist.lazer.database;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.osuserverlist.lazer.calculators.PpSystem;
import com.osuserverlist.lazer.config.ServerConfig.Customization;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Reads the settings of the staff panel. bancho.jar owns the table {@code server_settings} and is the only one to write it. */
public class SettingsRepository {
    private static final Logger logger = LoggerFactory.getLogger(SettingsRepository.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DatabaseManager db;

    public SettingsRepository(DatabaseManager db) {
        this.db = db;
    }

    /** @return the saved settings, or {@code current} when there is nothing (readable) to replace them with */
    public Customization load(Customization current) {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT value FROM server_settings WHERE name = 'game'");
             ResultSet rs = st.executeQuery()) {
            return rs.next() ? parse(rs.getString(1)) : current;
        } catch (SQLException | JsonProcessingException e) {
            // A bancho.jar older than the table, or a short outage: keep what we have.
            logger.debug("The server settings could not be read: {}", e.getMessage());
            return current;
        }
    }

    /** @return the pp system staff chose, or null when there is nothing (readable) saved */
    public PpSystem ppSystem() {
        try (Connection conn = db.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT value FROM server_settings WHERE name = 'performance'");
             ResultSet rs = st.executeQuery()) {
            return rs.next() ? PpSystem.byId(MAPPER.readTree(rs.getString(1)).path("system").asText("")) : null;
        } catch (SQLException | JsonProcessingException e) {
            logger.debug("The pp system could not be read: {}", e.getMessage());
            return null;
        }
    }

    static Customization parse(String json) throws JsonProcessingException {
        return MAPPER.readValue(json, Customization.class);
    }
}
