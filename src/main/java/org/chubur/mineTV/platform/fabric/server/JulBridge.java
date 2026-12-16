package org.chubur.mineTV.platform.fabric.server;

import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.slf4j.LoggerFactory;

/**
 * The ported core logs through {@code java.util.logging}; this handler forwards those records to SLF4J so
 * they end up in the normal Minecraft log with the usual format.
 */
final class JulBridge extends Handler {

    private final org.slf4j.Logger target;

    private JulBridge(org.slf4j.Logger target) {
        this.target = target;
    }

    /** @return a JUL logger whose output goes to the SLF4J logger of the same name */
    static Logger logger(String name) {
        Logger logger = Logger.getLogger(name);
        logger.setUseParentHandlers(false);
        for (Handler h : logger.getHandlers()) {
            logger.removeHandler(h);
        }
        logger.addHandler(new JulBridge(LoggerFactory.getLogger(name)));
        logger.setLevel(Level.ALL);
        return logger;
    }

    @Override
    public void publish(LogRecord record) {
        String msg = record.getMessage();
        Throwable t = record.getThrown();
        int level = record.getLevel().intValue();
        if (level >= Level.SEVERE.intValue()) {
            target.error(msg, t);
        } else if (level >= Level.WARNING.intValue()) {
            target.warn(msg, t);
        } else if (level >= Level.INFO.intValue()) {
            target.info(msg, t);
        } else {
            target.debug(msg, t);
        }
    }

    @Override
    public void flush() {
    }

    @Override
    public void close() {
    }
}
