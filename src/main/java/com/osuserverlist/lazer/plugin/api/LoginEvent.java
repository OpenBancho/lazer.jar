package com.osuserverlist.lazer.plugin.api;

/**
 * A player logged in or renewed a session.
 *
 * @param fingerprint what the client sent about its computer, or null
 */
public record LoginEvent(int userId, String username, String ip, String fingerprint) {
}
