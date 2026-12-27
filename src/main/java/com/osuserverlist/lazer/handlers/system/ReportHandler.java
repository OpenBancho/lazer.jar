package com.osuserverlist.lazer.handlers.system;

import com.osuserverlist.lazer.auth.AuthService;
import com.osuserverlist.lazer.auth.RateLimiter;
import com.osuserverlist.lazer.database.DatabaseManager;
import com.osuserverlist.lazer.handlers.chat.ChatHandler;
import com.osuserverlist.lazer.models.User;
import com.osuserverlist.lazer.online.CrossServerBridge;
import io.javalin.http.Context;
import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;

/** Reports of players, chat messages and comments. They land in the staff log of the website, like those from the stable client. */
public class ReportHandler {
    private static final Logger logger = LoggerFactory.getLogger(ReportHandler.class);

    private final AuthService authService;
    private final DatabaseManager databaseManager;
    private final ChatHandler chatHandler;
    private final CrossServerBridge bridge;
    /** The same number as on the website. */
    private final RateLimiter reports = new RateLimiter(5, 15 * 60_000L);

    /** Who is reported, and what they wrote (null when the player is reported as such). */
    public record Subject(int userId, String text) {
    }

    public ReportHandler(AuthService authService, DatabaseManager databaseManager, ChatHandler chatHandler, CrossServerBridge bridge) {
        this.authService = authService;
        this.databaseManager = databaseManager;
        this.chatHandler = chatHandler;
        this.bridge = bridge;
    }

    /** POST /api/v2/reports */
    public void handleReport(@NotNull Context ctx) throws SQLException {
        User reporter = authService.caller(ctx);
        if (reporter == null) {
            ctx.status(401).json(Map.of("error", "Unauthorized"));
            return;
        }
        if (AuthService.isRestricted(reporter)) {
            ctx.status(403).json(Map.of("error", "Your account is restricted"));
            return;
        }
        String key = "user:" + reporter.id;
        if (reports.isBlocked(key)) {
            ctx.status(429).json(Map.of("error", "Too many reports. Try again later."));
            return;
        }

        String type = ctx.formParam("reportable_type");
        String id = ctx.formParam("reportable_id");
        if (type == null || id == null || !id.matches("\\d{1,18}")) {
            ctx.status(422).json(Map.of("error", "Nothing to report was named"));
            return;
        }
        Subject subject = switch (type) {
            case "user" -> id.length() > 9 ? null : new Subject(Integer.parseInt(id), null);
            case "message" -> chatHandler.findMessage(Long.parseLong(id), reporter.id);
            case "comment" -> findComment(Long.parseLong(id));
            default -> null;
        };
        User target = subject == null ? null : databaseManager.users().findUserById(subject.userId());
        if (target == null) {
            ctx.status(404).json(Map.of("error", "What you reported no longer exists"));
            return;
        }
        if (target.id == reporter.id) {
            ctx.status(422).json(Map.of("error", "You cannot report yourself"));
            return;
        }

        reports.recordFailure(key);
        String reason = describe(ctx.formParam("reason"), ctx.formParam("comments"), type, subject.text());
        try (Connection conn = databaseManager.getConnection();
             PreparedStatement st = conn.prepareStatement("INSERT INTO staff_logs (from_id, to_id, action, msg) VALUES (?, ?, 'report', ?)")) {
            st.setInt(1, reporter.id);
            st.setInt(2, target.id);
            st.setString(3, reason);
            st.executeUpdate();
        }
        logger.info("{} reported {}: {}", reporter.name, target.name, reason);
        bridge.publishReport(reporter.name, target.name, reason);
        ctx.status(204);
    }

    private Subject findComment(long id) throws SQLException {
        try (Connection conn = databaseManager.getConnection();
             PreparedStatement st = conn.prepareStatement("SELECT user_id, message FROM lazer_comments WHERE id = ? AND deleted_at IS NULL")) {
            st.setLong(1, id);
            try (ResultSet rs = st.executeQuery()) {
                return rs.next() ? new Subject(rs.getInt(1), rs.getString(2)) : null;
            }
        }
    }

    static String describe(String reason, String comments, String type, String text) {
        String result = reason == null || reason.isBlank() ? "no reason given" : reason.strip();
        if (comments != null && !comments.isBlank()) result += " — " + comments.strip();
        result = cut(result, 512);
        return text == null ? result : result + " (" + type + ": \"" + cut(text, 300) + "\")";
    }

    private static String cut(String text, int length) {
        return text.length() > length ? text.substring(0, length) : text;
    }
}
