package org.chubur.mineTV.protocol;

/** Thrown when a payload does not follow PROTOCOL.md. */
public class ProtocolException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** @param message description of the violation */
    public ProtocolException(String message) {
        super(message);
    }
}
