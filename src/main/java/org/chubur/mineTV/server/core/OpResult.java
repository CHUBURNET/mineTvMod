package org.chubur.mineTV.server.core;

/**
 * Outcome of an operation on a screen.
 *
 * @param success whether the operation was applied
 * @param reason  translation key ({@link ReasonKeys}) when it was not, {@code ""} otherwise
 */
public record OpResult(boolean success, String reason) {

    /** Success. */
    public static final OpResult OK = new OpResult(true, "");

    /** @return a failure with the given translation key */
    public static OpResult fail(String reason) {
        return new OpResult(false, reason);
    }
}
