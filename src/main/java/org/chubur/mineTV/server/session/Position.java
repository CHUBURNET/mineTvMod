package org.chubur.mineTV.server.session;

/**
 * Last known player position.
 *
 * @param world dimension key
 * @param x     x
 * @param y     y (feet)
 * @param z     z
 */
public record Position(String world, double x, double y, double z) {
}
