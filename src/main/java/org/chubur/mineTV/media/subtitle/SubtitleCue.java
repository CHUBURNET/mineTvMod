package org.chubur.mineTV.media.subtitle;

/**
 * One subtitle cue on the player's media timeline.
 *
 * @param startUs media time the cue appears
 * @param endUs   media time the cue disappears
 * @param text    plain text (styling removed), lines separated by {@code \n}
 */
public record SubtitleCue(long startUs, long endUs, String text) {
}
