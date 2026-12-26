package com.osuserverlist.lazer.plugin.api;

/** Decides whether a game client may log in. If it throws, the login is refused. */
@FunctionalInterface
public interface ClientCheck {

    /**
     * @param username the account being logged in, or null when a session is renewed
     * @param ticket   what the client sent as {@code ac_ticket}, or null
     * @return null when the client is fine, otherwise a short reason for the server log
     */
    String problem(String username, String ticket);
}
