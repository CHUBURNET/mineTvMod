package org.chubur.mineTV.server.screen;

import java.util.UUID;
import java.util.function.Supplier;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.LimitResolver;
import org.chubur.mineTV.server.core.OpResult;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.server.core.ScreenPersistence;
import org.chubur.mineTV.server.net.Broadcaster;
import org.chubur.mineTV.server.net.TrackingService;
import org.chubur.mineTV.server.permission.PermissionService;
import org.chubur.mineTV.protocol.Bits;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.server.session.SessionManager;

/** Creation, deletion and non-timeline settings of screens. Thread-safe. */
public final class ScreenService {

    /**
     * Result of {@link #create}.
     *
     * @param result outcome
     * @param screen the new screen, {@code null} on failure
     */
    public record CreateResult(OpResult result, Screen screen) {
    }

    private final ScreenRegistry registry;
    private final PermissionService permissions;
    private final Broadcaster broadcaster;
    private final TrackingService tracking;
    private final SessionManager sessions;
    private final ScreenPersistence persistence;
    private final Supplier<ServerConfig> config;
    private final LimitResolver limits;

    /**
     * @param registry    screens
     * @param permissions permission service
     * @param broadcaster broadcaster
     * @param tracking    tracking service
     * @param sessions    sessions
     * @param persistence persistence hook
     * @param config      config supplier
     * @param limits      screen limit resolver
     */
    public ScreenService(ScreenRegistry registry, PermissionService permissions, Broadcaster broadcaster,
                         TrackingService tracking, SessionManager sessions, ScreenPersistence persistence,
                         Supplier<ServerConfig> config, LimitResolver limits) {
        this.registry = registry;
        this.permissions = permissions;
        this.broadcaster = broadcaster;
        this.tracking = tracking;
        this.sessions = sessions;
        this.persistence = persistence;
        this.config = config;
        this.limits = limits;
    }

    private OpResult require(Screen s, Actor a, int bit) {
        if (Bits.has(permissions.mask(s, a), bit)) {
            return null;
        }
        return OpResult.fail(permissions.denialReason(s, a, bit));
    }

    /** @return the effective limit of the actor ({@link LimitResolver#UNLIMITED} for the console) */
    public int limitOf(Actor actor) {
        if (actor.console() || permissions.isAdmin(actor)) {
            return LimitResolver.UNLIMITED;
        }
        return limits.limitFor(actor.uuid());
    }

    /** @return whether the actor reached the screen limit */
    public boolean atLimit(Actor actor) {
        int limit = limitOf(actor);
        return limit != LimitResolver.UNLIMITED && registry.countOwnedBy(actor.uuid()) >= limit;
    }

    private static boolean validName(String name) {
        return !name.isBlank() && name.length() <= Protocol.MAX_NAME && name.strip().equals(name)
                && name.chars().noneMatch(Character::isISOControl);
    }

    /** @return a free name like {@code screen-3} */
    public String generateName() {
        for (int i = registry.size() + 1; ; i++) {
            String name = "screen-" + i;
            if (registry.byName(name) == null) {
                return name;
            }
        }
    }

    /**
     * Creates a screen after the caller validated the blocks.
     *
     * @param owner  owner
     * @param name   requested name or {@code null}
     * @param world  dimension key
     * @param bounds box
     * @param facing   facing
     * @param rotation initial picture rotation, 0..3 (see {@link FacingResolver#defaultRotation})
     * @return result and screen
     */
    public CreateResult create(Actor owner, String name, String world, Cuboid bounds, Facing facing,
                               int rotation) {
        String finalName = name == null || name.isBlank() ? generateName() : name;
        if (!validName(finalName)) {
            return new CreateResult(OpResult.fail(ReasonKeys.INVALID_NAME), null);
        }
        if (registry.byName(finalName) != null) {
            return new CreateResult(OpResult.fail(ReasonKeys.NAME_TAKEN), null);
        }
        if (atLimit(owner)) {
            return new CreateResult(OpResult.fail(ReasonKeys.SEL_LIMIT), null);
        }
        String ownerName = owner.name().length() > Protocol.MAX_PLAYER_NAME
                ? owner.name().substring(0, Protocol.MAX_PLAYER_NAME) : owner.name();
        Screen screen = new Screen(UUID.randomUUID(), finalName, owner.uuid(), ownerName, world, bounds, facing,
                config.get().defaultRadius());
        screen.rotation(rotation);
        if (!registry.addIfFree(screen)) {
            return new CreateResult(OpResult.fail(ReasonKeys.SEL_OVERLAP), null);
        }
        persistence.changed(screen, ScreenPersistence.ALL);
        tracking.announce(screen, sessions.all());
        return new CreateResult(OpResult.OK, screen);
    }

    /** Deletes a screen (owner and admins). */
    public OpResult delete(Actor a, Screen s) {
        OpResult denied = require(s, a, Bits.CAN_DELETE);
        if (denied != null) {
            return denied;
        }
        forceDelete(s);
        return OpResult.OK;
    }

    /** Deletes without permission checks (block broken by owner/admin, already checked). */
    public void forceDelete(Screen s) {
        if (registry.remove(s.id()) != null) {
            broadcaster.remove(s.id());
            persistence.deleted(s.id());
        }
    }

    /** SET_NAME. */
    public OpResult rename(Actor a, Screen s, String name) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        if (!validName(name)) {
            return OpResult.fail(ReasonKeys.INVALID_NAME);
        }
        Screen other = registry.byName(name);
        if (other != null && other != s) {
            return OpResult.fail(ReasonKeys.NAME_TAKEN);
        }
        s.name(name);
        metaChanged(s);
        return OpResult.OK;
    }

    /** FLIP. */
    public OpResult flip(Actor a, Screen s) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        synchronized (s) {
            s.facing(s.facing().opposite());
        }
        metaChanged(s);
        return OpResult.OK;
    }

    /** SET_LOCKED. */
    public OpResult setLocked(Actor a, Screen s, boolean locked) {
        OpResult denied = require(s, a, Bits.CAN_LOCK);
        if (denied != null) {
            return denied;
        }
        if (s.locked() == locked) {
            return OpResult.OK;
        }
        s.locked(locked);
        metaChanged(s);
        broadcaster.permissions(s);
        return OpResult.OK;
    }

    /** Adds a trusted player (owner and admins). */
    public OpResult trust(Actor a, Screen s, UUID player) {
        OpResult denied = require(s, a, Bits.CAN_LOCK);
        if (denied != null) {
            return denied;
        }
        if (s.trust(player)) {
            persistence.changed(s, ScreenPersistence.TRUST);
            broadcaster.permissions(s);
        }
        return OpResult.OK;
    }

    /** Removes a trusted player (owner and admins). */
    public OpResult untrust(Actor a, Screen s, UUID player) {
        OpResult denied = require(s, a, Bits.CAN_LOCK);
        if (denied != null) {
            return denied;
        }
        if (s.untrust(player)) {
            persistence.changed(s, ScreenPersistence.TRUST);
            broadcaster.permissions(s);
        }
        return OpResult.OK;
    }

    /** SET_LOOP. */
    public OpResult setLoop(Actor a, Screen s, LoopMode loop) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        s.loop(loop);
        metaChanged(s);
        return OpResult.OK;
    }

    /** SET_SHUFFLE. */
    public OpResult setShuffle(Actor a, Screen s, boolean shuffle) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        s.shuffle(shuffle);
        metaChanged(s);
        return OpResult.OK;
    }

    /** SET_AUTOPLAY. */
    public OpResult setAutoplay(Actor a, Screen s, boolean autoplay) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        s.autoplay(autoplay);
        metaChanged(s);
        return OpResult.OK;
    }

    /** SET_AUDIO_MODE. */
    public OpResult setAudioMode(Actor a, Screen s, AudioMode mode) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        s.audioMode(mode);
        metaChanged(s);
        return OpResult.OK;
    }

    /** SET_RADIUS (0 &lt; r &lt;= maxRadius). */
    public OpResult setRadius(Actor a, Screen s, float radius) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        if (!(radius > 0 && radius <= config.get().maxRadius())) {
            return OpResult.fail(ReasonKeys.INVALID_VALUE);
        }
        s.radius(radius);
        metaChanged(s);
        return OpResult.OK;
    }

    /** SET_FIT. */
    public OpResult setFit(Actor a, Screen s, FitMode fit) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        s.fit(fit);
        metaChanged(s);
        return OpResult.OK;
    }

    /**
     * SET_ROTATION (PROTOCOL.md §11.1).
     *
     * @param quarterTurns clockwise quarter turns, 0..3; anything else is {@code invalid_value}
     */
    public OpResult setRotation(Actor a, Screen s, int quarterTurns) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        if (quarterTurns < 0 || quarterTurns > Protocol.MAX_ROTATION) {
            return OpResult.fail(ReasonKeys.INVALID_VALUE);
        }
        s.rotation(quarterTurns);
        metaChanged(s);
        return OpResult.OK;
    }

    /** {@code /mtv rotate} without an argument: one quarter turn clockwise (PROTOCOL.md §11.1). */
    public OpResult rotateClockwise(Actor a, Screen s) {
        OpResult denied = require(s, a, Bits.CAN_EDIT_SETTINGS);
        if (denied != null) {
            return denied;
        }
        synchronized (s) {
            s.rotation(s.rotation() + 1);
        }
        metaChanged(s);
        return OpResult.OK;
    }

    /** Updates the stored owner name when the owner joins under a new name. */
    public void refreshOwnerName(UUID owner, String name) {
        for (Screen s : registry.ownedBy(owner)) {
            if (!s.ownerName().equals(name)) {
                s.ownerName(name.length() > Protocol.MAX_PLAYER_NAME ? name.substring(0, Protocol.MAX_PLAYER_NAME)
                        : name);
                metaChanged(s);
            }
        }
    }

    private void metaChanged(Screen s) {
        persistence.changed(s, ScreenPersistence.META);
        broadcaster.full(s);
    }
}
