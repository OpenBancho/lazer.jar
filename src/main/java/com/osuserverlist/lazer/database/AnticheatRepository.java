package com.osuserverlist.lazer.database;

import com.osuserverlist.lazer.models.User;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;

public class AnticheatRepository {
    private static final Logger logger = LoggerFactory.getLogger(AnticheatRepository.class);

    private final DatabaseManager db;
    private final UserRepository users;

    public AnticheatRepository(DatabaseManager db, UserRepository users) {
        this.db = db;
        this.users = users;
    }

    /** True when this call is the first to claim the command; false when it was claimed (executed) before. */
    public boolean claimAnticheatCommand(String commandId, String type, int userId) {
        String sql = "INSERT IGNORE INTO anticheat_commands (command_id, type, user_id) VALUES (?, ?, ?)";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setString(1, commandId);
            stmt.setString(2, type);
            stmt.setInt(3, userId);
            return stmt.executeUpdate() > 0;
        } catch (SQLException e) {
            logger.error("Error claiming anti-cheat command {}: {}", commandId, e.getMessage());
            throw new IllegalStateException("the command could not be recorded", e);
        }
    }

    /** Gives a claim back, so that a command that failed to run is executed when the anti-cheat delivers it again. */
    public void releaseAnticheatCommand(String commandId) {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("DELETE FROM anticheat_commands WHERE command_id = ?")) {
            stmt.setString(1, commandId);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("Error releasing anti-cheat command {}: {}", commandId, e.getMessage());
        }
    }

    /**
     * Restricts or unrestricts an account: the UNRESTRICT bit (1) of priv, the one bancho.jar uses.
     * Returns false when the account does not exist or could not be updated.
     */
    public boolean setRestricted(int userId, boolean restricted) {
        User user = users.findUserById(userId);
        if (user == null) return false;

        String sql = restricted ? "UPDATE users SET priv = priv & ~1 WHERE id = ?" : "UPDATE users SET priv = priv | 1 WHERE id = ?";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("Error {} user {}: {}", restricted ? "restricting" : "unrestricting", userId, e.getMessage());
            return false;
        }
        return true;
    }

    /** One line in the staff log that bancho.jar shows in its admin panel (from_id 0 = the system). Never throws. */
    public void writeStaffLog(int fromId, int toId, String action, String message) {
        String sql = "INSERT INTO staff_logs (from_id, to_id, action, msg) VALUES (?, ?, ?, ?)";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, fromId);
            stmt.setInt(2, toId);
            stmt.setString(3, action.length() > 32 ? action.substring(0, 32) : action);
            stmt.setString(4, message != null && message.length() > 2048 ? message.substring(0, 2048) : message);
            stmt.executeUpdate();
        } catch (SQLException e) {
            logger.warn("Could not write the staff log entry '{}' for user {}: {}", action, toId, e.getMessage());
        }
    }

    /** Removes the anti-cheat flags of one code from an account. Returns how many were removed. */
    public int deleteAnticheatFlags(int userId, String code) {
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement("DELETE FROM anticheat_flags WHERE user_id = ? AND code = ?")) {
            stmt.setInt(1, userId);
            stmt.setString(2, code);
            return stmt.executeUpdate();
        } catch (SQLException e) {
            logger.error("Error removing flags {} of user {}: {}", code, userId, e.getMessage());
            throw new IllegalStateException("the flags could not be removed", e);
        }
    }

    public boolean saveAnticheatFlag(int userId, String username, String code, String summary, String hint, String source) {
        String sql = "INSERT INTO anticheat_flags (user_id, username, code, reason, hint, source) VALUES (?, ?, ?, ?, ?, ?)";
        try (Connection conn = db.getConnection();
             PreparedStatement stmt = conn.prepareStatement(sql)) {
            stmt.setInt(1, userId);
            stmt.setString(2, username != null ? username : "");
            stmt.setString(3, code);
            stmt.setString(4, summary);
            stmt.setString(5, hint);
            stmt.setString(6, source);
            stmt.executeUpdate();
            return true;
        } catch (SQLException e) {
            logger.error("Error saving anticheat flag for user {}: {}", userId, e.getMessage());
            return false;
        }
    }
}
