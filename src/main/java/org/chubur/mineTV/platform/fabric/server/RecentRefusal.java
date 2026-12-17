package org.chubur.mineTV.platform.fabric.server;

/**
 * The last screen block whose removal was refused on one thread. A later pickup of the same block type in
 * the same tick, in the same level and close to that position, is the second half of the same action (an
 * enderman's take-block goal ignores the failed removal) and must be refused too. A match is consumed.
 */
final class RecentRefusal {

    /** Squared reach of an enderman's take-block goal (±2, 0..3, ±2 blocks) with a margin. */
    static final int MAX_DISTANCE_SQ = 25;

    private Object level;
    private Object block;
    private long tick;
    private int x;
    private int y;
    private int z;

    void refused(Object level, long tick, Object block, int x, int y, int z) {
        this.level = level;
        this.tick = tick;
        this.block = block;
        this.x = x;
        this.y = y;
        this.z = z;
    }

    /**
     * @return whether a pickup of {@code block} by an entity at (x, y, z) follows the refused removal
     */
    boolean consume(Object level, long tick, Object block, int x, int y, int z) {
        if (this.level == null || this.level != level || this.tick != tick || this.block != block) {
            return false;
        }
        long dx = x - this.x;
        long dy = y - this.y;
        long dz = z - this.z;
        if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE_SQ) {
            return false;
        }
        this.level = null;
        this.block = null;
        return true;
    }
}
