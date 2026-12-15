package org.chubur.mineTV.protocol;

/** Per-player per-screen permission bitmask (PROTOCOL.md §3). */
public final class Bits {

    /** Play / pause / seek / speed. Always 0 in BROADCAST. */
    public static final int CAN_CONTROL = 1;
    /** Add / remove / move / clear / next / prev / jump. */
    public static final int CAN_EDIT_QUEUE = 1 << 1;
    /** Mode, loop, shuffle, autoplay, audio mode, radius, fit, name, flip. */
    public static final int CAN_EDIT_SETTINGS = 1 << 2;
    /** Lock / unlock (owner and admins only). */
    public static final int CAN_LOCK = 1 << 3;
    /** Delete (owner and admins only). */
    public static final int CAN_DELETE = 1 << 4;
    /** Every bit. */
    public static final int ALL = CAN_CONTROL | CAN_EDIT_QUEUE | CAN_EDIT_SETTINGS | CAN_LOCK | CAN_DELETE;

    private Bits() {
    }

    /** @return whether {@code mask} contains every bit of {@code bits} */
    public static boolean has(int mask, int bits) {
        return (mask & bits) == bits;
    }
}
