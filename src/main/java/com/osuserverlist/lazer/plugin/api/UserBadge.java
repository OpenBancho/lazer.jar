package com.osuserverlist.lazer.plugin.api;

import java.time.Instant;
import java.util.Objects;

/**
 * A badge on a player's profile, shown by the game and by the website.
 *
 * @param imageUrl a full address, or a path on this server such as {@code /plugins/my-plugin/badge.png}
 * @param url      the page the badge leads to, or null
 */
public record UserBadge(Instant awardedAt, String description, String imageUrl, String url) {

    public UserBadge {
        Objects.requireNonNull(awardedAt, "awardedAt");
        Objects.requireNonNull(description, "description");
        Objects.requireNonNull(imageUrl, "imageUrl");
    }
}
