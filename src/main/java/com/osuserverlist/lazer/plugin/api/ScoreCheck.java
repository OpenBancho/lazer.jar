package com.osuserverlist.lazer.plugin.api;

/** Decides whether a score is believable. If it throws, the score is accepted and the error is logged. */
@FunctionalInterface
public interface ScoreCheck {

    /** @return null when the score is fine, otherwise the reason, which the player's client gets as well */
    String problem(ScoreAttempt attempt);
}
