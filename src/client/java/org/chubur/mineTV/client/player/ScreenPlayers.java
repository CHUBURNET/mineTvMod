package org.chubur.mineTV.client.player;

import com.mojang.blaze3d.vertex.PoseStack;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.client.audio.OpenAlAudioOutput;
import org.chubur.mineTV.client.ffmpeg.NativeFfmpeg;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.client.render.ScreenOverlay;
import org.chubur.mineTV.client.render.ScreenRenderer;
import org.chubur.mineTV.client.render.VideoTexture;
import org.chubur.mineTV.client.state.ClientScreen;
import org.chubur.mineTV.media.MediaTitles;
import org.chubur.mineTV.media.ffmpeg.Ffmpeg;
import org.chubur.mineTV.media.player.AvSyncStats;
import org.chubur.mineTV.media.player.MediaPlayer;
import org.chubur.mineTV.media.player.SmoothedClock;
import org.chubur.mineTV.media.player.VideoFrame;
import org.chubur.mineTV.protocol.LocalSettingValues;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.render.AudioFalloff;
import org.chubur.mineTV.render.FitLayout;
import org.chubur.mineTV.sync.DriftController;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Owns one {@link MediaPlayer} + {@link VideoTexture} per playing screen and keeps each on its timeline
 * (MOD_PROMPT §4, PROTOCOL.md §8):
 *
 * <ul>
 *   <li><b>SHARED / BROADCAST</b>: every client tick, {@code drift = player clock − server timeline} goes
 *       through a {@link DriftController} (nothing below 30 ms, rate compensation up to ±4 % below 1 s, an
 *       in-place following seek above). A new playback revision (somebody seeked) that leaves the player more
 *       than {@value #REVISION_SEEK_US} µs off seeks at once instead of slowly compensating. PAUSED holds at
 *       the anchor and re-seeks beyond 100 ms. Speed follows the timeline. The singleplayer pause menu pauses
 *       the output; the controller resynchronises on resume.</li>
 *   <li><b>LOCAL</b>: the item comes from the server, position / pause / speed are local
 *       ({@code ClientSetting LOCAL_*}). A new item starts at {@code anchorPositionMs}; the same item keeps its
 *       position (also across a SHARED → LOCAL switch). At the end the client reports ENDED and shows
 *       "Waiting for the next video…" until the server switches the item.</li>
 * </ul>
 *
 * Reports: ENDED (end of item), ERROR (player failed), METADATA (title or duration missing in the queue).
 * All methods run on the client (= render) thread: {@link #update} from the client tick, {@link #uploadFrames}
 * from the level extraction hook (outside render passes), {@link #submit} from the submit-collection hook.
 */
public final class ScreenPlayers {

    private static final Logger LOG = LoggerFactory.getLogger("MineTV/sync");
    /** A new revision that leaves the player this far off the timeline seeks immediately. */
    static final long REVISION_SEEK_US = 200_000;
    /** Buffering shorter than this shows no overlay (a local seek takes ~10 ms). */
    private static final long OVERLAY_DELAY_NANOS = 300_000_000L;

    /** LOCAL-mode state of one screen; survives the player being closed when the screen is out of range. */
    private static final class LocalState {
        final UUID itemId;
        long positionUs;
        boolean paused;
        double speed;
        boolean ended;

        LocalState(UUID itemId, long positionUs, boolean paused, double speed) {
            this.itemId = itemId;
            this.positionUs = positionUs;
            this.paused = paused;
            this.speed = speed;
        }
    }

    private static final class Playback {
        final PlaybackTarget opened;
        final MediaPlayer player;
        final VideoTexture texture;
        final Identifier textureId;
        final DriftController drift = new DriftController();
        final AvSyncStats.Total total = new AvSyncStats.Total();
        final long openedNanos = System.nanoTime();
        long revision;
        long lastStatsNanos = System.nanoTime();
        long lastClockUs = SmoothedClock.NONE;
        boolean uploaded;
        int renderFrames;
        int uploads;
        long uploadNanos;
        long uploadMaxNanos;
        long lastDecoded;
        double decodeFps;
        int renderFps;
        long lastDroppedTotal;
        long droppedPerSecond;
        AvSyncStats.Window lastWindow;
        DriftController.Decision lastDecision;
        long lastDriftUs = DriftController.NONE;
        long bufferingSinceNanos;
        long lastSyncLogSecond = Long.MIN_VALUE;
        int seeks;
        boolean endReported;
        boolean errorReported;
        boolean metadataReported;

        Playback(PlaybackTarget target, MediaPlayer player, VideoTexture texture, Identifier textureId) {
            this.opened = target;
            this.player = player;
            this.texture = texture;
            this.textureId = textureId;
            this.revision = target.revision();
        }
    }

    private final Map<UUID, Playback> playbacks = new HashMap<>();
    private final Map<UUID, PlaybackTarget> latest = new HashMap<>();
    private final Map<UUID, LocalState> localStates = new HashMap<>();
    private Consumer<C2SPacket> reporter = p -> { };
    private Consumer<String> notifier = key -> { };
    private boolean warnedUnavailable;
    private int textureCounter;
    private double serverNowMs = Double.NaN;

    /** @param reporter sends Report packets to the server */
    public void setReporter(Consumer<C2SPacket> reporter) {
        this.reporter = reporter;
    }

    /** @param notifier shows a translation key to the player (action bar) */
    public void setNotifier(Consumer<String> notifier) {
        this.notifier = notifier;
    }

    /** @return whether FFmpeg is unavailable and the user should be told (once per session) */
    public boolean takeUnavailableWarning(boolean anyWanted) {
        if (anyWanted && !warnedUnavailable && NativeFfmpeg.done() && NativeFfmpeg.get() == null) {
            warnedUnavailable = true;
            return true;
        }
        return false;
    }

    // ================================================================== tick

    /**
     * Reconciles the running players with what the screens should play and keeps them in sync.
     *
     * @param targets      wanted playback per screen
     * @param serverNowMs  server time the targets were computed at ({@code NaN} without a session)
     * @param listener     listener (camera) position for the distance gain
     * @param masterVolume Minecraft master volume
     */
    public void update(List<PlaybackTarget> targets, double serverNowMs, Vec3 listener, float masterVolume) {
        this.serverNowMs = serverNowMs;
        latest.clear();
        for (PlaybackTarget t : targets) {
            latest.put(t.screenId(), t);
        }
        for (Iterator<Map.Entry<UUID, Playback>> it = playbacks.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<UUID, Playback> e = it.next();
            PlaybackTarget t = latest.get(e.getKey());
            Playback p = e.getValue();
            if (t == null || t.state() == PlayState.ERROR || !t.itemId().equals(p.opened.itemId())
                    || !t.url().equals(p.opened.url())) {
                release(p);
                it.remove();
            }
        }
        localStates.entrySet().removeIf(e -> {
            PlaybackTarget t = latest.get(e.getKey());
            return t != null && (t.mode() != PlaybackMode.LOCAL || !t.itemId().equals(e.getValue().itemId));
        });
        Ffmpeg ff = NativeFfmpeg.get();
        long now = System.nanoTime();
        for (PlaybackTarget t : targets) {
            if (t.state() == PlayState.ERROR) {
                continue; // overlay only
            }
            Playback p = playbacks.get(t.screenId());
            LocalState local = t.mode() == PlaybackMode.LOCAL ? localState(t, p, now) : null;
            if (p == null) {
                if (ff == null) {
                    continue;
                }
                p = open(ff, t, local);
                playbacks.put(t.screenId(), p);
            }
            if (local != null) {
                tickLocal(p, t, local, now);
            } else {
                tickTimeline(p, t, now);
            }
            p.revision = t.revision();
            tickReports(p, t);
            p.bufferingSinceNanos = p.player.buffering() ? (p.bufferingSinceNanos == 0 ? now : p.bufferingSinceNanos)
                    : 0;
            double dist = Math.sqrt(t.geometry().distanceSq(listener.x, listener.y, listener.z));
            float falloff = t.audioMode() == AudioMode.SPATIAL ? AudioFalloff.spatial(dist, t.radius())
                    : AudioFalloff.normal(dist, t.radius());
            p.player.setGain(masterVolume * falloff * gainScale());
            logSync(p, t, now);
        }
    }

    /** @return the LOCAL state for {@code t}, created on a new item or a switch to LOCAL */
    private LocalState localState(PlaybackTarget t, @Nullable Playback p, long now) {
        LocalState ls = localStates.get(t.screenId());
        if (ls != null && ls.itemId.equals(t.itemId())) {
            return ls;
        }
        if (p != null && p.opened.itemId().equals(t.itemId()) && p.player.state() != MediaPlayer.State.FAILED) {
            // SHARED/BROADCAST → LOCAL with the same item: keep playing where we are (PROTOCOL.md §10.3).
            ls = new LocalState(t.itemId(), p.player.positionUs(now), t.timelinePaused(), p.player.speed());
        } else {
            ls = new LocalState(t.itemId(), Math.max(0, t.anchorUs()), t.timelinePaused(), 1.0);
        }
        localStates.put(t.screenId(), ls);
        return ls;
    }

    private void tickLocal(Playback p, PlaybackTarget t, LocalState ls, long now) {
        MediaPlayer mp = p.player;
        mp.setCompensation(1.0);
        p.drift.reset();
        p.lastDecision = null;
        mp.setPaused(ls.paused || t.gamePaused());
        if (!t.live() && Math.abs(mp.speed() - ls.speed) > 1e-6) {
            mp.setSpeed(ls.speed, false);
        }
        if (mp.state() != MediaPlayer.State.FAILED) {
            ls.positionUs = mp.positionUs(now);
        }
        boolean ended = mp.state() == MediaPlayer.State.ENDED;
        if (ended && !ls.ended) {
            report(t, C2SPacket.Report.ended(t.screenId(), t.itemId()));
            LOG.info("Screen '{}' (LOCAL) reached the end of {}", t.name(), t.url());
        }
        ls.ended = ended;
        p.lastDriftUs = DriftController.NONE;
    }

    private void tickTimeline(Playback p, PlaybackTarget t, long now) {
        MediaPlayer mp = p.player;
        boolean hold = t.timelinePaused() || t.gamePaused();
        boolean follow = !hold;
        mp.setPaused(hold);
        if (!t.live() && Math.abs(mp.speed() - t.speed()) > 1e-6) {
            mp.setSpeed(t.speed(), follow);
            p.seeks++;
        }
        long target = t.timelineUs();
        MediaPlayer.State st = mp.state();
        if (st == MediaPlayer.State.FAILED || t.live()) {
            p.lastDriftUs = DriftController.NONE;
            return;
        }
        if (st == MediaPlayer.State.ENDED) {
            mp.setCompensation(1.0);
            p.drift.reset();
            long dur = mp.durationUs();
            if (dur > 0 && target < dur - 1_000_000) {
                // The timeline went back into the item (seek, LoopMode.ONE restart): play again.
                mp.seek(target, follow);
                p.seeks++;
                p.endReported = false;
            } else if (!t.timelinePaused() && !p.endReported) {
                p.endReported = true;
                report(t, C2SPacket.Report.ended(t.screenId(), t.itemId()));
                LOG.info("Screen '{}' reached the end of {}", t.name(), t.url());
            }
            p.lastDriftUs = DriftController.NONE;
            return;
        }
        p.endReported = false;
        long drift = DriftController.NONE;
        if (!t.gamePaused()) {
            long clock = mp.clockUs(now);
            if (clock != SmoothedClock.NONE && !mp.buffering()) {
                drift = clock - target;
            }
        }
        p.lastDriftUs = drift;
        if (drift != DriftController.NONE && t.revision() != p.revision && Math.abs(drift) >= REVISION_SEEK_US) {
            mp.seek(target, follow);
            p.seeks++;
            p.drift.reset();
            mp.setCompensation(1.0);
            return;
        }
        DriftController.Decision d = p.drift.update(drift, !t.timelinePaused(), now);
        p.lastDecision = d;
        if (d.action() == DriftController.Action.SEEK) {
            mp.seek(target, follow);
            p.seeks++;
        }
        mp.setCompensation(hold ? 1.0 : d.ratio());
    }

    private void tickReports(Playback p, PlaybackTarget t) {
        MediaPlayer mp = p.player;
        if (mp.state() == MediaPlayer.State.FAILED && !p.errorReported) {
            p.errorReported = true;
            String msg = mp.error() == null ? "playback failed" : mp.error();
            report(t, C2SPacket.Report.error(t.screenId(), t.itemId(),
                    msg.length() > 256 ? msg.substring(0, 256) : msg));
        }
        if (!p.metadataReported && (mp.state() == MediaPlayer.State.PLAYING || mp.state() == MediaPlayer.State.ENDED)
                && (t.title().isEmpty() || t.durationMs() == -1)) {
            p.metadataReported = true;
            String title = t.title().isEmpty() ? MediaTitles.fromUrl(t.url()) : t.title();
            long durationMs = mp.durationUs() > 0 ? mp.durationUs() / 1000 : -1;
            SourceType type = t.sourceType() == SourceType.UNKNOWN ? SourceType.DIRECT : t.sourceType();
            report(t, new C2SPacket.Report(t.screenId(), t.itemId(),
                    org.chubur.mineTV.protocol.type.ReportEvent.METADATA, title, durationMs, type));
        }
    }

    private void report(PlaybackTarget t, C2SPacket.Report r) {
        if (!t.clientOnly()) {
            reporter.accept(r);
        }
    }

    private static float gainScale() {
        String g = System.getProperty("minetv.autotest.gain");
        if (g == null) {
            return 1f;
        }
        try {
            return Float.parseFloat(g);
        } catch (NumberFormatException e) {
            return 1f;
        }
    }

    private Playback open(Ffmpeg ff, PlaybackTarget t, @Nullable LocalState local) {
        Identifier id = Identifier.fromNamespaceAndPath("minetv", "screen/" + t.screenId() + "/" + (textureCounter++));
        VideoTexture texture = new VideoTexture("MineTV " + t.name());
        Minecraft.getInstance().getTextureManager().register(id, texture);
        MediaPlayer.Options options;
        if (local != null) {
            options = MediaPlayer.Options.defaults(local.positionUs, false, local.speed);
        } else {
            boolean follow = !t.timelinePaused() && !t.gamePaused();
            options = MediaPlayer.Options.defaults(Math.max(0, t.timelineUs()), follow, t.speed());
        }
        MediaPlayer player = new MediaPlayer(ff, t.url(), options, OpenAlAudioOutput::open);
        LOG.info("Screen '{}' ({}) opening {} at {} ms", t.name(), t.mode(), t.url(), options.startUs() / 1000);
        return new Playback(t, player, texture, id);
    }

    private void release(Playback p) {
        logTotal(p);
        p.player.close();
        Minecraft.getInstance().getTextureManager().release(p.textureId);
        ScreenRenderer.forget(p.textureId);
    }

    // ================================================================== LOCAL control (ClientSetting)

    /**
     * Applies a {@code ClientSetting} from the server (PROTOCOL.md §10.2). {@code LOCAL_*} act on a LOCAL
     * screen's own position; the personal settings (volume, quality, subtitles, audio track) belong to the
     * per-screen settings of M6 and are logged.
     *
     * @param session  current session (screen modes and items)
     * @param setting  the packet
     * @param lookedAt screen the player looks at, for packets without a screen id
     */
    public void onClientSetting(ClientSession session, S2CPacket.ClientSetting setting, @Nullable UUID lookedAt) {
        UUID id = setting.screenId() != null ? setting.screenId() : lookedAt;
        switch (setting.key()) {
            case LOCAL_PLAY, LOCAL_PAUSE, LOCAL_SEEK, LOCAL_SPEED -> {
                if (setting.screenId() == null) {
                    return; // §10.2: LOCAL_* always carry the screen id
                }
                localControl(session, id, setting);
            }
            default -> LOG.debug("ClientSetting {}={} for {}: personal settings arrive with the menu (M6)",
                    setting.key(), setting.value(), id);
        }
    }

    private void localControl(ClientSession session, UUID id, S2CPacket.ClientSetting setting) {
        ClientScreen screen = session.screens().get(id);
        if (screen == null || screen.data().mode() != PlaybackMode.LOCAL) {
            return; // §10.2: ignored unless the screen is in LOCAL mode
        }
        PlaybackState pb = screen.playback();
        if (pb.itemId() == null) {
            return;
        }
        QueueItem item = null;
        for (QueueItem q : screen.queue()) {
            if (q.itemId().equals(pb.itemId())) {
                item = q;
            }
        }
        if (item != null && item.isLive() && setting.key() != org.chubur.mineTV.protocol.type.ClientSettingKey.LOCAL_PLAY) {
            notifier.accept("minetv.denied.live");
            return;
        }
        long now = System.nanoTime();
        Playback p = playbacks.get(id);
        if (p != null && !p.opened.itemId().equals(pb.itemId())) {
            p = null;
        }
        LocalState ls = localStates.get(id);
        if (ls == null || !ls.itemId.equals(pb.itemId())) {
            ls = new LocalState(pb.itemId(), p != null ? p.player.positionUs(now) : pb.anchorPositionMs() * 1000,
                    false, p != null ? p.player.speed() : 1.0);
            localStates.put(id, ls);
        }
        switch (setting.key()) {
            case LOCAL_PLAY -> {
                ls.paused = false;
                if (p != null && p.player.state() == MediaPlayer.State.ENDED) {
                    p.player.seek(0, false); // play again from the start
                    ls.positionUs = 0;
                }
            }
            case LOCAL_PAUSE -> ls.paused = true;
            case LOCAL_SEEK -> {
                long current = (p != null ? p.player.positionUs(now) : ls.positionUs) / 1000;
                long durationMs = p != null && p.player.durationUs() > 0 ? p.player.durationUs() / 1000
                        : item != null ? item.durationMs() : -1;
                OptionalLong target = LocalSettingValues.seekTarget(setting.value(), current, durationMs);
                if (target.isEmpty()) {
                    notifier.accept("minetv.denied.invalid_value");
                    return;
                }
                ls.positionUs = target.getAsLong() * 1000;
                ls.ended = false;
                if (p != null) {
                    p.player.seek(ls.positionUs, false);
                }
            }
            case LOCAL_SPEED -> {
                OptionalDouble speed = LocalSettingValues.speed(setting.value());
                if (speed.isEmpty()) {
                    notifier.accept("minetv.denied.invalid_value");
                    return;
                }
                ls.speed = speed.getAsDouble();
            }
            default -> {
            }
        }
        LOG.info("Screen {} LOCAL {} {} → {} at {} ms, speed {}{}", screen.data().name(), setting.key(),
                setting.value(), ls.paused ? "paused" : "playing", ls.positionUs / 1000, ls.speed,
                p == null ? " (player not running)" : "");
    }

    // ================================================================== render thread

    /** Pulls the newest due frame of every player into its texture. Render thread, outside render passes. */
    public void uploadFrames() {
        if (playbacks.isEmpty() && latest.isEmpty()) {
            return;
        }
        ScreenRenderer.ensureBlack();
        long now = System.nanoTime();
        for (Playback p : playbacks.values()) {
            VideoFrame f = p.player.pollFrame(now);
            p.renderFrames++;
            if (f != null) {
                long t0 = System.nanoTime();
                p.texture.upload(f.pixels(), f.width(), f.height());
                long dt = System.nanoTime() - t0;
                p.uploads++;
                p.uploadNanos += dt;
                p.uploadMaxNanos = Math.max(p.uploadMaxNanos, dt);
                p.player.releaseFrame(f);
                p.uploaded = true;
            }
            p.lastClockUs = p.player.clockUs(now);
            if (now - p.lastStatsNanos >= 1_000_000_000L) {
                double secs = (now - p.lastStatsNanos) / 1e9;
                p.lastStatsNanos = now;
                long decoded = p.player.decodedVideoFrames();
                p.decodeFps = (decoded - p.lastDecoded) / secs;
                p.lastDecoded = decoded;
                long droppedTotal = p.player.droppedFrames();
                p.droppedPerSecond = droppedTotal - p.lastDroppedTotal;
                p.lastDroppedTotal = droppedTotal;
                logWindow(p);
            }
        }
    }

    static boolean verbose() {
        return Boolean.getBoolean("minetv.syncLog") || System.getProperty("minetv.autotest") != null;
    }

    private void logWindow(Playback p) {
        AvSyncStats.Window w = p.player.drainStats();
        p.total.add(w);
        p.lastWindow = w;
        p.renderFps = p.renderFrames;
        double uploadAvg = p.uploads == 0 ? 0 : p.uploadNanos / 1e6 / p.uploads;
        double uploadMax = p.uploadMaxNanos / 1e6;
        p.renderFrames = 0;
        p.uploads = 0;
        p.uploadNanos = 0;
        p.uploadMaxNanos = 0;
        if (!verbose() && !LOG.isDebugEnabled()) {
            return;
        }
        long[] buf = p.player.bufferLevels();
        String line = String.format(Locale.ROOT,
                "[A/V] '%s' t=%.1fs clock=%.2fs %s | fps=%d upload avg=%.2fms max=%.2fms | buffers video=%.1fs audio=%.1fs out=%.2fs%s",
                p.opened.name(), (System.nanoTime() - p.openedNanos) / 1e9,
                p.lastClockUs == SmoothedClock.NONE ? -1.0 : p.lastClockUs / 1e6, w.format(), p.renderFps, uploadAvg,
                uploadMax, buf[0] / 1e6, buf[1] / 1e6, buf[2] / 1e6,
                p.player.decoderTooSlow() ? " DECODER TOO SLOW" : "");
        if (verbose()) {
            LOG.info(line);
        } else {
            LOG.debug(line);
        }
    }

    /**
     * Logs one {@code [SYNC]} line per server second (aligned to whole server seconds, so the lines of
     * several clients can be matched): timeline target, player clock, drift and compensation.
     */
    private void logSync(Playback p, PlaybackTarget t, long now) {
        if (Double.isNaN(serverNowMs) || !verbose() && !LOG.isDebugEnabled()) {
            return;
        }
        long second = (long) Math.floor(serverNowMs / 1000.0);
        if (second == p.lastSyncLogSecond) {
            return;
        }
        p.lastSyncLogSecond = second;
        long clock = p.player.clockUs(now);
        DriftController.Decision d = p.lastDecision;
        long[] buf = p.player.bufferLevels();
        String line = String.format(Locale.ROOT,
                "[SYNC] screen=%s mode=%s state=%s rev=%d serverNow=%.0f target=%.1f clock=%s drift=%s filt=%s "
                        + "comp=%.4f speed=%.2f player=%s seeks=%d seekLat=%d followRes=%.1f lead=%.1f out=%.2f wallMs=%d",
                t.name(), t.mode(), t.state(), t.revision(), serverNowMs,
                t.mode() == PlaybackMode.LOCAL ? -1.0 : t.timelineUs() / 1000.0,
                clock == SmoothedClock.NONE ? "NONE" : String.format(Locale.ROOT, "%.1f", clock / 1000.0),
                p.lastDriftUs == DriftController.NONE ? "NONE"
                        : String.format(Locale.ROOT, "%.1f", p.lastDriftUs / 1000.0),
                d == null || d.filteredDriftUs() == DriftController.NONE ? "NONE"
                        : String.format(Locale.ROOT, "%.1f", d.filteredDriftUs() / 1000.0),
                p.player.compensation(), p.player.speed(), p.player.state(), p.seeks,
                p.player.lastSeekLatencyUs() / 1000, p.player.lastFollowResidualUs() / 1000.0,
                MediaPlayer.followLeadUs() / 1000.0, buf[2] / 1e6, System.currentTimeMillis());
        if (verbose()) {
            LOG.info(line);
        } else {
            LOG.debug(line);
        }
    }

    private void logTotal(Playback p) {
        p.total.add(p.player.drainStats());
        if (p.total.frames() > 0) {
            LOG.info("[A/V] '{}' TOTAL {} ({})", p.opened.name(), p.total.format(), p.opened.url());
        }
    }

    /** Submits the quads and overlays of all screens. */
    public void submit(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera) {
        long now = System.nanoTime();
        for (PlaybackTarget t : latest.values()) {
            Playback p = playbacks.get(t.screenId());
            List<Component> overlay = overlayFor(t, p, now);
            if (p != null && p.uploaded) {
                FitLayout fit = FitLayout.compute(t.fit(), t.geometry().width(), t.geometry().height(),
                        p.texture.width(), p.texture.height());
                ScreenRenderer.submit(collector, poseStack, camera, t.geometry(), fit, p.textureId);
            } else if (p != null || !overlay.isEmpty()) {
                ScreenRenderer.submit(collector, poseStack, camera, t.geometry(),
                        new FitLayout(0, 0, 1, 1, 0, 0, 1, 1), null);
            }
            ScreenOverlay.submit(collector, poseStack, camera, t.geometry(), overlay);
        }
    }

    private List<Component> overlayFor(PlaybackTarget t, @Nullable Playback p, long now) {
        if (t.state() == PlayState.ERROR) {
            return List.of(Component.translatable("minetv.overlay.server_error"));
        }
        if (p == null) {
            return NativeFfmpeg.done() ? List.of() : List.of(Component.translatable("minetv.overlay.loading"));
        }
        MediaPlayer mp = p.player;
        if (mp.state() == MediaPlayer.State.FAILED) {
            String e = mp.error() == null ? "" : mp.error();
            return List.of(Component.translatable("minetv.overlay.error"),
                    Component.literal(e.length() > 80 ? e.substring(0, 80) + "…" : e));
        }
        LocalState ls = localStates.get(t.screenId());
        if (t.mode() == PlaybackMode.LOCAL && ls != null && ls.ended) {
            return List.of(Component.translatable("minetv.overlay.waiting_next"));
        }
        if (mp.state() == MediaPlayer.State.OPENING && !p.uploaded) {
            return List.of(Component.translatable("minetv.overlay.loading"));
        }
        if (p.bufferingSinceNanos != 0 && now - p.bufferingSinceNanos >= OVERLAY_DELAY_NANOS) {
            return List.of(Component.translatable("minetv.overlay.buffering"));
        }
        return List.of();
    }

    // ================================================================== debug

    /**
     * @return the id of the nearest screen hit by the ray (camera position, unit view direction) within
     *         {@code maxDistance}, or {@code null}
     */
    public @Nullable UUID screenAt(Vec3 eye, Vec3 dir, double maxDistance) {
        UUID best = null;
        double bestDist = maxDistance;
        for (PlaybackTarget t : latest.values()) {
            double d = t.geometry().rayHit(eye.x, eye.y, eye.z, dir.x, dir.y, dir.z);
            if (d >= 0 && d < bestDist) {
                bestDist = d;
                best = t.screenId();
            }
        }
        return best;
    }

    /** @return the debug overlay lines (MOD_PROMPT §8) for one screen */
    public List<String> debugLines(UUID screenId, @Nullable ClientSession session) {
        List<String> out = new ArrayList<>();
        PlaybackTarget t = latest.get(screenId);
        if (t == null) {
            return out;
        }
        Playback p = playbacks.get(screenId);
        out.add(String.format(Locale.ROOT, "MineTV '%s' | %s | %s rev %d | speed %.2f", t.name(), t.mode(),
                t.state(), t.revision(), t.speed()));
        if (p == null) {
            out.add(t.state() == PlayState.ERROR ? "server: playback error" : "player: not running");
            return out;
        }
        MediaPlayer mp = p.player;
        out.add(String.format(Locale.ROOT, "source %s, direct (single quality) | video %s %dx%d | audio %s | %s",
                t.sourceType(), mp.videoCodec().isEmpty() ? "-" : mp.videoCodec(), mp.videoWidth(), mp.videoHeight(),
                mp.audioCodec().isEmpty() ? "-" : mp.audioCodec(), "software decoding"));
        out.add(String.format(Locale.ROOT, "decode %.1f fps | render %d fps | dropped/late %d (+%d/s)%s",
                p.decodeFps, p.renderFps, mp.droppedFrames(), p.droppedPerSecond,
                mp.decoderTooSlow() ? " | DECODER TOO SLOW (skipping non-ref frames)" : ""));
        AvSyncStats.Window w = p.lastWindow;
        out.add(w == null || w.frames() == 0 ? "A/V offset: -" : String.format(Locale.ROOT,
                "A/V offset: mean %+.1f ms, p95 %.1f ms, max %.1f ms (last s, %d frames)",
                w.meanUs() / 1000.0, w.p95AbsUs() / 1000.0, w.maxAbsUs() / 1000.0, w.frames()));
        if (t.mode() == PlaybackMode.LOCAL) {
            LocalState ls = localStates.get(screenId);
            out.add("drift to timeline: - (LOCAL)" + (ls != null && ls.paused ? " | locally paused" : ""));
        } else {
            DriftController.Decision d = p.lastDecision;
            out.add(String.format(Locale.ROOT, "drift to timeline: %s (filtered %s) | compensation %+.2f %% | seeks %d, last seek %d ms",
                    p.lastDriftUs == DriftController.NONE ? "-" : String.format(Locale.ROOT, "%+.1f ms", p.lastDriftUs / 1000.0),
                    d == null || d.filteredDriftUs() == DriftController.NONE ? "-"
                            : String.format(Locale.ROOT, "%+.1f ms", d.filteredDriftUs() / 1000.0),
                    (mp.compensation() - 1) * 100, p.seeks, mp.lastSeekLatencyUs() / 1000));
        }
        if (session != null && session.clock().isSynced()) {
            double wallOffset = session.clock().offsetMs()
                    - (System.currentTimeMillis() - org.chubur.mineTV.sync.ClockSync.monotonicMs());
            out.add(String.format(Locale.ROOT, "clock offset %+.1f ms | RTT %.1f ms", wallOffset,
                    session.clock().bestRttMs()));
        } else {
            out.add("clock: not synchronised");
        }
        long[] buf = mp.bufferLevels();
        out.add(String.format(Locale.ROOT, "buffers: video %.1f s | audio %.1f s | output %.2f s",
                buf[0] / 1e6, buf[1] / 1e6, buf[2] / 1e6));
        long clock = p.lastClockUs;
        out.add(String.format(Locale.ROOT, "player %s%s | position %s / %s",
                mp.state(), mp.paused() ? " (paused)" : mp.buffering() ? " (buffering)" : "",
                clock == SmoothedClock.NONE ? "-" : String.format(Locale.ROOT, "%.3f s", clock / 1e6),
                mp.durationUs() > 0 ? String.format(Locale.ROOT, "%.1f s", mp.durationUs() / 1e6) : "?"));
        return out;
    }

    /** @return state of each screen's player, for {@code /mtvclient status} */
    public List<String> describe() {
        List<String> out = new ArrayList<>();
        for (Playback p : playbacks.values()) {
            out.add(p.opened.name() + ": " + p.player.state() + (p.player.error() != null ? " " + p.player.error() : "")
                    + " " + p.player.videoWidth() + "x" + p.player.videoHeight());
        }
        return out;
    }

    /** Stops everything (disconnect, world change, exit). */
    public void closeAll() {
        for (Playback p : playbacks.values()) {
            release(p);
        }
        playbacks.clear();
        latest.clear();
        localStates.clear();
        warnedUnavailable = false;
    }
}
