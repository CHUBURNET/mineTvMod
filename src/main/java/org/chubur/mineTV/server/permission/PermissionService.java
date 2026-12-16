package org.chubur.mineTV.server.permission;

import java.util.UUID;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.PermissionChecker;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.protocol.Bits;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.server.screen.Screen;

/** Computes the per-player per-screen permission bitmask (PROTOCOL.md §3, PLUGIN_PROMPT §5). */
public final class PermissionService {

    private final PermissionChecker checker;

    /** @param checker permission lookup */
    public PermissionService(PermissionChecker checker) {
        this.checker = checker;
    }

    /** @return whether the actor has a node (the console has every node) */
    public boolean has(Actor actor, String node) {
        return actor.console() || checker.has(actor.uuid(), node);
    }

    /** @return whether the player has a node */
    public boolean has(UUID player, String node) {
        return checker.has(player, node);
    }

    /** @return whether the actor is an admin */
    public boolean isAdmin(Actor actor) {
        return has(actor, Nodes.ADMIN);
    }

    /**
     * Computes the bitmask.
     * <ul>
     *   <li>Locked: owner, trusted, {@code minetv.bypass.lock} and {@code minetv.admin} get
     *       CONTROL/EDIT_QUEUE/EDIT_SETTINGS.</li>
     *   <li>Unlocked: every player with {@code minetv.use} (plus owner and admins) gets them.</li>
     *   <li>LOCK and DELETE: owner and admins only.</li>
     *   <li>BROADCAST: CONTROL is always 0.</li>
     * </ul>
     *
     * @param screen screen
     * @param actor  receiving player
     * @return bitmask
     */
    public int mask(Screen screen, Actor actor) {
        UUID owner;
        boolean locked;
        boolean trusted;
        PlaybackMode mode;
        synchronized (screen) {
            owner = screen.owner();
            locked = screen.locked();
            trusted = screen.isTrusted(actor.uuid());
            mode = screen.mode();
        }
        boolean admin = isAdmin(actor);
        boolean isOwner = !actor.console() && owner.equals(actor.uuid());
        boolean base;
        if (admin || isOwner) {
            base = true;
        } else if (locked) {
            base = trusted || has(actor, Nodes.BYPASS_LOCK);
        } else {
            base = has(actor, Nodes.USE);
        }
        int mask = 0;
        if (base) {
            mask |= Bits.CAN_EDIT_QUEUE | Bits.CAN_EDIT_SETTINGS;
            if (mode != PlaybackMode.BROADCAST) {
                mask |= Bits.CAN_CONTROL;
            }
        }
        if (admin || isOwner) {
            mask |= Bits.CAN_LOCK | Bits.CAN_DELETE;
        }
        return mask;
    }

    /**
     * Picks the best denial reason for a missing bit.
     *
     * @param screen screen
     * @param actor  actor
     * @param bit    required bit
     * @return translation key
     */
    public String denialReason(Screen screen, Actor actor, int bit) {
        if (bit == Bits.CAN_CONTROL && screen.mode() == PlaybackMode.BROADCAST) {
            return ReasonKeys.BROADCAST;
        }
        if ((bit & (Bits.CAN_CONTROL | Bits.CAN_EDIT_QUEUE | Bits.CAN_EDIT_SETTINGS)) != 0 && screen.locked()
                && has(actor, Nodes.USE)) {
            return ReasonKeys.LOCKED;
        }
        return ReasonKeys.NO_PERMISSION;
    }

    /** @return source-permission bitmask of a player ({@code HelloAck.allowedSources}) */
    public int sourceMask(Actor actor) {
        int mask = 0;
        for (SourceType type : SourceType.values()) {
            if (type != SourceType.UNKNOWN && canUseSource(actor, type)) {
                mask |= type.bit();
            }
        }
        return mask;
    }

    /** @return whether the actor may add items of this type */
    public boolean canUseSource(Actor actor, SourceType type) {
        return has(actor, Nodes.source(type)) || isAdmin(actor);
    }
}
