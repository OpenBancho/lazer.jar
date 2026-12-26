package com.osuserverlist.lazer.plugin.api;

/**
 * A solo score was stored.
 *
 * @param token      the token the client got when it started the play
 * @param bodySha256 the hash of the submitted request body, in hex
 */
public record ScoreSavedEvent(long token, int userId, String username, int beatmapId, String bodySha256, long scoreId) {
}
