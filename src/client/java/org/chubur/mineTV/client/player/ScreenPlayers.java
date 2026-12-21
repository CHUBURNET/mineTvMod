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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.SubmitNodeCollector;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.client.audio.OpenAlAudioOutput;
import org.chubur.mineTV.client.config.MineTvSettings;
import org.chubur.mineTV.config.ClientConfig;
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
import org.chubur.mineTV.media.resolve.AdaptiveQuality;
import org.chubur.mineTV.media.resolve.Http;
import org.chubur.mineTV.media.resolve.LiveLatency;
import org.chubur.mineTV.media.resolve.PlaybackPlan;
import org.chubur.mineTV.media.resolve.ResolveException;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.media.resolve.ResolverService;
import org.chubur.mineTV.media.subtitle.SubtitleLoader;
import org.chubur.mineTV.media.subtitle.SubtitlePick;
import org.chubur.mineTV.media.subtitle.SubtitleTimeline;
import org.chubur.mineTV.config.PersonalSettings;
import org.chubur.mineTV.protocol.type.ClientSettingKey;
import org.chubur.mineTV.protocol.LocalSettingValues;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.protocol.type.SourceType;
import org.chubur.mineTV.render.ActivityPlanner;
import org.chubur.mineTV.render.AudioFalloff;
import org.chubur.mineTV.render.FitLayout;
import org.chubur.mineTV.render.SmoothedPoint;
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
    /** A player that has shown no picture this long after it started gets an error on the screen. */
    static final long NO_PICTURE_NANOS = Long.getLong("minetv.noPictureMs", 20_000) * 1_000_000L;
    /** A switch candidate that is not in sync after this long is dropped (the old player keeps playing). */
    static final long CANDIDATE_TIMEOUT_NANOS = 20_000_000_000L;
    /**
     * A candidate is swapped in when its drift stays within this for {@value #CANDIDATE_SYNC_TICKS} ticks: the
     * dead band of the {@link DriftController}, i.e. the same tolerance the running player is held to.
     */
    static final long CANDIDATE_SYNC_US = DriftController.DEAD_BAND_US;
    static final int CANDIDATE_SYNC_TICKS = 3;
    /** The replaced player keeps running this long, muted, while the gains cross-fade (50 ms ramps). */
    static final long RETIRE_NANOS = 150_000_000L;
    /** Re-resolutions after HTTP 403/410 per playback. */
    static final int MAX_RE_RESOLVES = 3;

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
        /** null while the URL is being resolved, or after a resolve error */
        @Nullable MediaPlayer player;
        @Nullable CompletableFuture<ResolvedMedia> resolving;
        @Nullable ResolvedMedia media;
        @Nullable PlaybackPlan plan;
        /** user-facing error of the resolver (translation key) and its detail */
        @Nullable String errorKey;
        String errorDetail = "";
        boolean live;
        long liveEpochMs;
        int reResolves;
        String quality = "auto";
        String audioTrack = "default";
        final VideoTexture texture;
        final Identifier textureId;
        final DriftController drift = new DriftController();
        final AvSyncStats.Total total = new AvSyncStats.Total();
        final long openedNanos = System.nanoTime();
        long revision;
        long lastStatsNanos = System.nanoTime();
        long lastClockUs = SmoothedClock.NONE;
        boolean uploaded;
        /** when the current player was created ({@link System#nanoTime()}), 0 without one */
        long playerStartNanos;
        boolean noPictureLogged;
        /** the live latency chosen for this player ({@link #liveLatencyMs(Playback)}), 0 before the choice */
        long liveLatencyMs;
        /** the minimum it was chosen with ({@link #liveLatencyMinimum}) */
        long liveLatencyTarget;
        /** the screen is in LOCAL mode (only there the client's own {@code liveLatencyTarget} applies) */
        boolean localMode;
        int renderFrames;
        int uploads;
        /** frames uploaded since the player was opened (M7 measurements) */
        long uploadsTotal;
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
        /** a second player on a new quality / audio track, swapped in once it plays in sync */
        @Nullable Candidate candidate;
        /** the replaced player, muted, closed at {@link #retireAtNanos} */
        @Nullable MediaPlayer retiring;
        long retireAtNanos;
        int switches;
        long lastSwitchDriftUs = DriftController.NONE;
        /** {@code [SWITCH-TRACE]} logging: from a switch request until this time (verbose logs only) */
        long switchTraceStartNanos;
        long switchTraceUntilNanos;
        /** SPATIAL source position, smoothed */
        final SmoothedPoint spatialPoint = new SmoothedPoint();
        /** current subtitle source: "off", "ext:<url>" or "emb:<stream index>" */
        String subtitleKey = "off";
        @Nullable SubtitleLoader subtitleLoader;
        @Nullable SubtitleTimeline subtitleCues;
        volatile long subtitleClockUs;

        Playback(PlaybackTarget target, VideoTexture texture, Identifier textureId) {
            this.opened = target;
            this.texture = texture;
            this.textureId = textureId;
            this.revision = target.revision();
        }
    }

    /**
     * A player opened on a new plan (quality or audio track change, MOD_PROMPT §4 "seamless switch"): it plays
     * muted next to the current player, is kept on the same target (the server timeline, the live PDT target, or
     * the current player's own position in LOCAL mode) by its own {@link DriftController}, and replaces the
     * current player once its drift stays within {@value #CANDIDATE_SYNC_US} µs; the audio then cross-fades over
     * the outputs' 50 ms gain ramps and the picture switches on the next frame.
     */
    private static final class Candidate {
        final MediaPlayer player;
        final PlaybackPlan plan;
        final String quality;
        final String audioTrack;
        /** the adaptive "auto" step this candidate makes, null for a switch the player asked for */
        AdaptiveQuality.@Nullable Change adaptive;
        final long startedNanos = System.nanoTime();
        final DriftController drift = new DriftController();
        int inSync;
        int frames;
        long lastDriftUs = DriftController.NONE;

        Candidate(MediaPlayer player, PlaybackPlan plan, String quality, String audioTrack) {
            this.player = player;
            this.plan = plan;
            this.quality = quality;
            this.audioTrack = audioTrack;
        }
    }

    private final Map<UUID, Playback> playbacks = new HashMap<>();
    private final Map<UUID, PlaybackTarget> latest = new HashMap<>();
    private final Map<UUID, LocalState> localStates = new HashMap<>();
    private final ResolverService resolver = new ResolverService();
    /** serverNow − wall clock, for the live feed's PDT synthesis on its own thread */
    private volatile double serverOffsetMs;
    /** live latency chosen per stream URL, kept across reopens ({@link LiveLatency#sticky}) */
    private final Map<String, Long> chosenLiveLatency = new HashMap<>();
    /** adaptive "auto" quality per screen; it outlives one item, a slow connection stays slow */
    private final Map<UUID, AdaptiveQuality> adaptive = new HashMap<>();
    /**
     * The error this client reported per screen: once the server turns the screen to ERROR the playback
     * is released, and the overlay keeps showing the specific reason instead of the generic one.
     */
    private final Map<UUID, ItemError> reportedErrors = new HashMap<>();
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
        if (!Double.isNaN(serverNowMs)) {
            serverOffsetMs = serverNowMs - System.currentTimeMillis();
        }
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
        reportedErrors.entrySet().removeIf(e -> {
            PlaybackTarget t = latest.get(e.getKey());
            return t == null || !t.itemId().equals(e.getValue().itemId());
        });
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
                p = open(t);
                playbacks.put(t.screenId(), p);
            }
            p.localMode = t.mode() == PlaybackMode.LOCAL;
            if (p.player == null) {
                if (!startPlayer(ff, p, t, local)) {
                    tickResolveReports(p, t);
                    continue; // still resolving, or failed (overlay)
                }
            }
            if (reResolveIfExpired(p, t, local, now)) {
                continue;
            }
            if (p.live) {
                tickLive(p, t, now);
            } else if (local != null) {
                tickLocal(p, t, local, now);
            } else {
                tickTimeline(p, t, now);
            }
            p.revision = t.revision();
            tickReports(p, t);
            tickCandidate(p, t, local, now);
            tickRetiring(p, now);
            traceSwitch(p, t, now);
            MediaPlayer mp = p.player;
            if (mp == null) {
                continue;
            }
            mp.setVideoEnabled(t.videoActive()); // MOD_PROMPT §6: audio only out of view / over the limit
            p.bufferingSinceNanos = mp.buffering() ? (p.bufferingSinceNanos == 0 ? now : p.bufferingSinceNanos) : 0;
            tickAdaptive(p, t, mp, now);
            double dist = Math.sqrt(t.geometry().distanceSq(listener.x, listener.y, listener.z));
            float falloff = t.audioMode() == AudioMode.SPATIAL ? AudioFalloff.spatial(dist, t.radius())
                    : AudioFalloff.normal(dist, t.radius());
            mp.setGain(gain(t.screenId(), masterVolume, falloff));
            boolean spatial = t.audioMode() == AudioMode.SPATIAL;
            double[] near = t.geometry().nearestPoint(listener.x, listener.y, listener.z);
            double[] pos = p.spatialPoint.update(near[0], near[1], near[2], now);
            mp.setSpatial(spatial, pos[0], pos[1], pos[2]);
            refreshSubtitles(p, t.screenId());
            logSync(p, t, now);
        }
    }

    /** @return the LOCAL state for {@code t}, created on a new item or a switch to LOCAL */
    private LocalState localState(PlaybackTarget t, @Nullable Playback p, long now) {
        LocalState ls = localStates.get(t.screenId());
        if (ls != null && ls.itemId.equals(t.itemId())) {
            return ls;
        }
        if (p != null && p.player != null && p.opened.itemId().equals(t.itemId())
                && p.player.state() != MediaPlayer.State.FAILED) {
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
        if (Math.abs(mp.speed() - ls.speed) > 1e-6) {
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
        if (Math.abs(mp.speed() - t.speed()) > 1e-6) {
            mp.setSpeed(t.speed(), follow);
            p.seeks++;
        }
        long target = t.timelineUs();
        MediaPlayer.State st = mp.state();
        if (st == MediaPlayer.State.FAILED) {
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
        if (mp == null) {
            return;
        }
        if (mp.state() == MediaPlayer.State.FAILED && !p.errorReported) {
            p.errorReported = true;
            String msg = mp.error() == null ? "playback failed" : mp.error();
            reportedErrors.put(t.screenId(), new ItemError(t.itemId(), "minetv.overlay.error",
                    mp.error() == null ? "" : mp.error()));
            report(t, C2SPacket.Report.error(t.screenId(), t.itemId(),
                    msg.length() > 256 ? msg.substring(0, 256) : msg));
        }
        if (!p.metadataReported && (mp.state() == MediaPlayer.State.PLAYING || mp.state() == MediaPlayer.State.ENDED)
                && (t.title().isEmpty() || t.durationMs() == -1 || t.sourceType() == SourceType.UNKNOWN)) {
            p.metadataReported = true;
            ResolvedMedia m = p.media;
            String title = !t.title().isEmpty() ? t.title()
                    : m != null && !m.title().isEmpty() ? m.title() : MediaTitles.fromUrl(t.url());
            long durationMs = p.live ? ResolvedMedia.LIVE
                    : m != null && m.durationMs() >= 0 ? m.durationMs()
                    : mp.durationUs() > 0 ? mp.durationUs() / 1000 : -1;
            SourceType type = t.sourceType() != SourceType.UNKNOWN ? t.sourceType()
                    : m != null ? m.sourceType() : SourceType.DIRECT;
            if (title.length() > 256) {
                title = title.substring(0, 256);
            }
            report(t, new C2SPacket.Report(t.screenId(), t.itemId(),
                    org.chubur.mineTV.protocol.type.ReportEvent.METADATA, title, durationMs, type));
        }
    }

    /** ERROR report of a resolver failure (once per item). */
    private void tickResolveReports(Playback p, PlaybackTarget t) {
        if (p.errorKey != null && !p.errorReported) {
            p.errorReported = true;
            String msg = "[" + p.errorKey + "] " + p.errorDetail;
            reportedErrors.put(t.screenId(), new ItemError(t.itemId(), p.errorKey, p.errorDetail));
            report(t, C2SPacket.Report.error(t.screenId(), t.itemId(), msg.length() > 256 ? msg.substring(0, 256) : msg));
        }
    }

    private void report(PlaybackTarget t, C2SPacket.Report r) {
        if (!t.clientOnly()) {
            reporter.accept(r);
        }
    }

    /**
     * Output gain (MOD_PROMPT §5): Minecraft master × MineTV volume × personal screen volume × distance
     * falloff; the output clamps the product to 2 (+6 dB).
     */
    static float gain(UUID screenId, float masterVolume, float falloff) {
        return masterVolume * MineTvSettings.config().volume / 100f * MineTvSettings.personal(screenId).volume / 100f
                * falloff * gainScale();
    }

    /** Decode cap ({@code maxDecodeResolution}); {@code -Dminetv.maxDecodeHeight} overrides it in tests. */
    static int maxDecodeHeight() {
        return Integer.getInteger("minetv.maxDecodeHeight", MineTvSettings.config().maxDecodeResolution);
    }

    /**
     * @return the highest quality a plan may pick: the decode cap, and for "auto" also the adaptive limit
     */
    private int planHeight(UUID screenId, String quality) {
        AdaptiveQuality q = adaptive.get(screenId);
        int limit = q == null || !"auto".equals(quality) ? AdaptiveQuality.NO_LIMIT : q.limit();
        return Math.min(maxDecodeHeight(), limit);
    }

    /**
     * Adaptive "auto" quality: stalls while playing move the screen one quality step down, steady playback one
     * step up again ({@link AdaptiveQuality}); the step is a normal seamless switch.
     */
    private void tickAdaptive(Playback p, PlaybackTarget t, MediaPlayer mp, long now) {
        if (!"auto".equals(p.quality) || p.media == null || p.plan == null || p.plan.variant() == null
                || p.candidate != null || t.gamePaused()) {
            return;
        }
        List<Integer> steps = PlaybackPlan.qualitySteps(p.media.variants(), maxDecodeHeight());
        if (steps.isEmpty()) {
            return;
        }
        boolean stalled = mp.state() == MediaPlayer.State.PLAYING && !mp.seeking() && mp.buffering();
        AdaptiveQuality q = adaptive.computeIfAbsent(t.screenId(), k -> new AdaptiveQuality());
        AdaptiveQuality.Change c = q.update(stalled, p.plan.variant().quality(), steps, now);
        if (c == null) {
            return;
        }
        LOG.info("Screen '{}': adaptive quality {}p -> {}p ({})", t.name(), c.fromHeight(), c.toHeight(), c.reason());
        switchPlan(p, t, p.quality, p.audioTrack);
        if (p.candidate != null) {
            p.candidate.adaptive = c;
        }
    }

    /** @return ", adaptive ≤ 480p" for the debug overlay while the adaptive limit holds "auto" down, else "" */
    private String adaptiveNote(UUID screenId, String quality) {
        AdaptiveQuality q = adaptive.get(screenId);
        return q == null || !"auto".equals(quality) || q.limit() == AdaptiveQuality.NO_LIMIT ? ""
                : ", adaptive <= " + q.limit() + "p";
    }

    /** Player options with the decode cap of the client config. */
    private static MediaPlayer.Options options(long startUs, boolean follow, double speed) {
        MediaPlayer.Options d = MediaPlayer.Options.defaults(startUs, follow, speed);
        int h = maxDecodeHeight();
        ClientConfig c = MineTvSettings.config();
        return new MediaPlayer.Options(d.startUs(), d.follow(), d.speed(), (h * 16 + 8) / 9, h, d.formatOptions(),
                c.hardwareDecoding, (long) c.videoResumeKeepMb << 20, c.videoResumeKeepSeconds * 1_000_000L);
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

    /** Creates the playback of a screen and starts resolving its URL. */
    private Playback open(PlaybackTarget t) {
        Identifier id = Identifier.fromNamespaceAndPath("minetv", "screen/" + t.screenId() + "/" + (textureCounter++));
        VideoTexture texture = new VideoTexture("MineTV " + t.name());
        Minecraft.getInstance().getTextureManager().register(id, texture);
        Playback p = new Playback(t, texture, id);
        p.resolving = resolver.resolve(t.url(), false);
        LOG.info("Screen '{}' ({}) resolving {}", t.name(), t.mode(), t.url());
        return p;
    }

    /**
     * Creates the player once the resolution is done.
     *
     * @return whether a player runs now
     */
    private boolean startPlayer(Ffmpeg ff, Playback p, PlaybackTarget t, @Nullable LocalState local) {
        CompletableFuture<ResolvedMedia> f = p.resolving;
        if (f == null || !f.isDone()) {
            return false;
        }
        p.resolving = null;
        ResolvedMedia m;
        try {
            m = f.join();
        } catch (CompletionException | java.util.concurrent.CancellationException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            p.errorKey = c instanceof ResolveException re ? re.key() : ResolveException.FAILED;
            p.errorDetail = c.getMessage() == null ? c.toString() : c.getMessage();
            return false;
        }
        p.quality = MineTvSettings.quality(t.screenId());
        p.audioTrack = MineTvSettings.audioTrack(t.screenId());
        PlaybackPlan plan = PlaybackPlan.choose(m, p.quality, p.audioTrack, planHeight(t.screenId(), p.quality));
        if (plan == null && PlaybackPlan.undecodable(m)) {
            p.errorKey = ResolveException.UNSUPPORTED_CODEC;
            p.errorDetail = "no decoder for " + m.variants().stream().map(v -> v.codec()).distinct().toList();
            LOG.warn("Screen '{}': {} has only undecodable video ({})", t.name(), Http.shorten(t.url()),
                    p.errorDetail);
            return false;
        }
        if (plan == null) {
            p.errorKey = ResolveException.NOTHING_PLAYABLE;
            p.errorDetail = m.isPlaylist() ? "a playlist URL: add it with the playlist import" : "no playable stream";
            return false;
        }
        p.media = m;
        p.liveLatencyMs = 0; // chosen again for the new resolve, the stream's earlier choice is sticky
        p.plan = plan;
        p.live = plan.live();
        if (p.live) {
            // media time 0 = a whole hour before now: positive, small timestamps on the PDT timeline
            double now = Double.isNaN(serverNowMs) ? System.currentTimeMillis() : serverNowMs;
            p.liveEpochMs = ((long) now / 3_600_000L - 1) * 3_600_000L;
        }
        MediaPlayer.Options options = startOptions(p, t, local, false);
        p.player = new MediaPlayer(ff, source(p, plan), options, OpenAlAudioOutput::open);
        p.playerStartNanos = System.nanoTime();
        p.noPictureLogged = false;
        LOG.info("Screen '{}' ({}) opening {} [{}{}{}] at {} ms", t.name(), t.mode(), Http.shorten(t.url()),
                plan.variant() == null ? "audio only" : plan.variant().label(),
                plan.audio() == null ? "" : ", audio " + plan.audio().name() + " [" + plan.audio().language() + "]",
                p.live ? ", live, latency " + liveLatencyMs(p) + " ms" : "",
                options.startUs() / 1000);
        return true;
    }

    /**
     * @param switching whether the options are for a switch candidate (LOCAL: follow the running position)
     * @return where a player of {@code p} starts now
     */
    private MediaPlayer.Options startOptions(Playback p, PlaybackTarget t, @Nullable LocalState local,
                                             boolean switching) {
        if (p.live) {
            return options(Math.max(0, liveTargetUs(p)), true, 1.0);
        }
        if (local != null) {
            long pos = switching && p.player != null ? p.player.positionUs(System.nanoTime()) : local.positionUs;
            return options(pos, switching && !local.paused && !t.gamePaused(), local.speed);
        }
        boolean follow = !t.timelinePaused() && !t.gamePaused();
        return options(Math.max(0, t.timelineUs()), follow, t.speed());
    }

    private MediaPlayer.Source source(Playback p, PlaybackPlan plan) {
        if (p.live) {
            return new MediaPlayer.Source(plan.videoUrl(), plan.audioUrl(), true, p.liveEpochMs,
                    () -> (long) (System.currentTimeMillis() + serverOffsetMs), plan.headers());
        }
        return new MediaPlayer.Source(plan.videoUrl(), plan.audioUrl(), false, 0, null, plan.headers());
    }

    /** @return the live position everybody shows now: PDT {@code serverNow − liveLatencyTarget}, in media µs */
    private long liveTargetUs(Playback p) {
        double now = Double.isNaN(serverNowMs) ? System.currentTimeMillis() + serverOffsetMs : serverNowMs;
        return Math.round((now - liveLatencyMs(p) - p.liveEpochMs) * 1000.0);
    }

    /**
     * The latency this live stream is shown at ({@link LiveLatency}): the minimum ({@link #liveLatencyMinimum}),
     * raised to three segment durations for streams with long segments (YouTube live:
     * 5 s segments whose newest one ends up to ~6 s before now) and behind the playlist edge for streams that
     * publish segments late (some Twitch channels: ~25 s after their PDT, so {@code now − 8 s} was never in the
     * playlist and no frame was ever shown). Segment duration and publication delay come from the resolve.
     */
    private long liveLatencyMs(Playback p) {
        long target = liveLatencyMinimum(p.localMode);
        if (p.liveLatencyMs == 0 || p.liveLatencyTarget != target) {
            p.liveLatencyTarget = target;
            p.liveLatencyMs = chooseLiveLatency(p, target);
        }
        return p.liveLatencyMs;
    }

    /**
     * Chooses the latency once per player, the same way on every client: the publication delay is moved from
     * this client's clock to server time, {@link LiveLatency#required} rounds it to its grid, and the value
     * chosen for the stream before wins unless it must grow or can shrink by {@link LiveLatency#SHRINK_MS}
     * ({@link LiveLatency#sticky}). Recomputing it every tick from the clock offset (which moves by a few ms)
     * could flip it to another segment boundary and make the clients diverge.
     */
    private long chooseLiveLatency(Playback p, long target) {
        long seg = p.media == null ? 0 : p.media.liveSegmentMs();
        long delay = p.media == null ? 0 : p.media.livePublishDelayMs();
        if (delay > 0) {
            delay = Math.max(1, delay + Math.round(serverOffsetMs)); // local clock → server time
        }
        long required = LiveLatency.required(target, seg, delay);
        // per minimum too: a latency chosen in LOCAL with the client's own minimum must not stick in SHARED
        String key = (p.opened == null ? "" : p.opened.url()) + "|" + target;
        long chosen = LiveLatency.sticky(chosenLiveLatency.getOrDefault(key, 0L), required);
        if (chosenLiveLatency.size() > 64) {
            chosenLiveLatency.clear();
        }
        chosenLiveLatency.put(key, chosen);
        if (delay > 0) {
            LOG.info("Live latency {} ms for {} (publish delay {} ms on server time, segment {} ms, required {} ms)",
                    chosen, Http.shorten(key), delay, seg, required);
        }
        return chosen;
    }

    /**
     * The minimum live latency: on SHARED and BROADCAST screens {@link ClientConfig#DEFAULT_LIVE_LATENCY_MS} for
     * every client (their own {@code liveLatencyTarget} would put them seconds apart; the server does not choose
     * one yet, docs/PROTOCOL_BACKLOG.md), on LOCAL screens the client's {@code liveLatencyTarget}. The developer
     * property {@code -Dminetv.liveLatencyMs} overrides both.
     */
    static long liveLatencyMinimum(boolean local) {
        Long override = Long.getLong("minetv.liveLatencyMs");
        if (override != null) {
            return override;
        }
        return local ? MineTvSettings.config().liveLatencyTarget : ClientConfig.DEFAULT_LIVE_LATENCY_MS;
    }

    /**
     * Live (MOD_PROMPT §4): no pause or speed; the drift to PDT {@code serverNow − liveLatencyTarget} is
     * corrected by the same controller as the timeline (rate compensation, a following seek — a feed restart —
     * when large).
     */
    private void tickLive(Playback p, PlaybackTarget t, long now) {
        MediaPlayer mp = p.player;
        mp.setPaused(t.gamePaused());
        MediaPlayer.State st = mp.state();
        if (st == MediaPlayer.State.FAILED) {
            p.lastDriftUs = DriftController.NONE;
            return;
        }
        if (st == MediaPlayer.State.ENDED) {
            mp.setCompensation(1.0);
            p.drift.reset();
            if (!p.endReported) {
                p.endReported = true;
                report(t, C2SPacket.Report.ended(t.screenId(), t.itemId()));
                LOG.info("Screen '{}': the live stream {} ended", t.name(), t.url());
            }
            p.lastDriftUs = DriftController.NONE;
            return;
        }
        long target = liveTargetUs(p);
        long drift = DriftController.NONE;
        if (!t.gamePaused()) {
            long clock = mp.clockUs(now);
            if (clock != SmoothedClock.NONE && !mp.buffering()) {
                drift = clock - target;
            }
        }
        p.lastDriftUs = drift;
        DriftController.Decision d = p.drift.update(drift, !t.gamePaused(), now);
        p.lastDecision = d;
        if (d.action() == DriftController.Action.SEEK) {
            mp.seek(target, true);
            p.seeks++;
        }
        mp.setCompensation(t.gamePaused() ? 1.0 : d.ratio());
    }

    /**
     * Stream URLs expire (MOD_PROMPT §3): a player that failed with HTTP 403/410 is reopened from a fresh
     * resolution at the same position, without reporting an error (at most {@value #MAX_RE_RESOLVES} times).
     *
     * @return whether the playback was restarted
     */
    private boolean reResolveIfExpired(Playback p, PlaybackTarget t, @Nullable LocalState local, long now) {
        MediaPlayer mp = p.player;
        if (mp == null || mp.state() != MediaPlayer.State.FAILED || p.reResolves >= MAX_RE_RESOLVES) {
            return false;
        }
        int status = mp.httpStatus();
        boolean expired = status == 403 || status == 410
                || p.media != null && p.media.expiresAtMs() > 0 && System.currentTimeMillis() > p.media.expiresAtMs();
        if (!expired) {
            return false;
        }
        p.reResolves++;
        if (local != null && !p.live) {
            local.positionUs = Math.max(local.positionUs, 0);
        }
        LOG.info("Screen '{}': {} returned HTTP {} — re-resolving (attempt {})", t.name(), Http.shorten(t.url()),
                status, p.reResolves);
        reopen(p, true);
        return true;
    }

    /** Drops the player of {@code p} and resolves again; the next tick opens at the then current position. */
    private void reopen(Playback p, boolean fresh) {
        dropCandidate(p, null);
        MediaPlayer old = p.player;
        if (old != null) {
            p.total.add(old.drainStats());
            old.close();
        }
        p.player = null;
        p.plan = null;
        p.drift.reset();
        p.lastDecision = null;
        p.lastDriftUs = DriftController.NONE;
        p.resolving = resolver.resolve(p.opened.url(), fresh);
    }

    private void release(Playback p) {
        logTotal(p);
        if (p.player != null) {
            p.player.close();
        }
        dropCandidate(p, null);
        if (p.retiring != null) {
            p.retiring.close();
            p.retiring = null;
        }
        closeSubtitles(p);
        if (p.resolving != null) {
            p.resolving = null; // the result stays in the resolver cache for a quick reopen
        }
        Minecraft.getInstance().getTextureManager().release(p.textureId);
        ScreenRenderer.forget(p.textureId);
    }

    // ================================================================== LOCAL control (ClientSetting)

    /**
     * Applies a {@code ClientSetting} from the server (PROTOCOL.md §10.2). {@code LOCAL_*} act on a LOCAL
     * screen's own position; the personal settings (volume, quality, subtitles, audio track) are stored per
     * server and screen and applied at once: quality and audio track through the seamless switch.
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
            case VOLUME, QUALITY, SUBTITLES, AUDIO_TRACK -> {
                if (id == null) {
                    return;
                }
                PersonalSettings.Entry e = MineTvSettings.personal(id);
                if (!PersonalSettings.apply(e, setting.key(), setting.value())) {
                    notifier.accept("minetv.denied.invalid_value");
                    return;
                }
                MineTvSettings.setPersonal(id, e);
                LOG.info("Screen {}: personal {} = {}", id, setting.key(), setting.value());
                applyPersonal(id);
            }
        }
    }

    /**
     * Applies the stored personal settings of a screen to its running playback (menu, ClientSetting): volume
     * and subtitles take effect on the next tick, a changed quality or audio track starts a seamless switch.
     */
    public void applyPersonal(UUID id) {
        Playback p = playbacks.get(id);
        PlaybackTarget t = latest.get(id);
        if (p == null || t == null || p.media == null || p.player == null) {
            return; // a player that opens later reads the settings itself
        }
        String quality = MineTvSettings.quality(id);
        String audio = MineTvSettings.audioTrack(id);
        Candidate c = p.candidate;
        String curQuality = c != null ? c.quality : p.quality;
        String curAudio = c != null ? c.audioTrack : p.audioTrack;
        if (curQuality.equals(quality) && curAudio.equals(audio)) {
            return;
        }
        switchPlan(p, t, quality, audio);
    }

    /**
     * Moves the playback of {@code p} to the plan of a new quality / audio track. When the stream URLs stay the
     * same only the labels change; otherwise a {@link Candidate} starts (a failed player is reopened instead).
     */
    private void switchPlan(Playback p, PlaybackTarget t, String quality, String audio) {
        PlaybackPlan next = PlaybackPlan.choose(p.media, quality, audio, planHeight(t.screenId(), quality));
        PlaybackPlan current = p.plan;
        if (next == null || current == null) {
            return;
        }
        if (java.util.Objects.equals(next.videoUrl(), current.videoUrl())
                && java.util.Objects.equals(next.audioUrl(), current.audioUrl())) {
            dropCandidate(p, null);
            p.quality = quality;
            p.audioTrack = audio;
            p.plan = next;
            return;
        }
        Ffmpeg ff = NativeFfmpeg.get();
        if (ff == null || p.player == null) {
            return;
        }
        if (p.player.state() == MediaPlayer.State.FAILED || p.player.state() == MediaPlayer.State.ENDED) {
            LocalState ls = localStates.get(t.screenId());
            if (ls != null) {
                ls.positionUs = p.player.positionUs(System.nanoTime());
            }
            reopen(p, false);
            return;
        }
        dropCandidate(p, null);
        LocalState local = t.mode() == PlaybackMode.LOCAL ? localStates.get(t.screenId()) : null;
        MediaPlayer.Options o = startOptions(p, t, local, true);
        MediaPlayer mp = new MediaPlayer(ff, source(p, next), o, OpenAlAudioOutput::open);
        mp.setGain(0f);
        p.candidate = new Candidate(mp, next, quality, audio);
        p.switchTraceStartNanos = System.nanoTime();
        p.switchTraceUntilNanos = Long.MAX_VALUE; // until 3 s after the swap
        LOG.info("Screen '{}': switching to [{}{}] at {} ms (seamless)", t.name(),
                next.variant() == null ? "audio only" : next.variant().label(),
                next.audio() == null ? "" : ", audio " + next.audio().name() + " [" + next.audio().language() + "]",
                o.startUs() / 1000);
    }

    /**
     * Keeps the switch candidate on the playback's target and swaps it in once it plays in sync. Uses the
     * same drift rule as the current player, so the swap happens at |drift| ≤ {@value #CANDIDATE_SYNC_US} µs.
     */
    private void tickCandidate(Playback p, PlaybackTarget t, @Nullable LocalState local, long now) {
        Candidate c = p.candidate;
        MediaPlayer cur = p.player;
        if (c == null) {
            return;
        }
        MediaPlayer mp = c.player;
        if (cur == null) {
            dropCandidate(p, null);
            return;
        }
        if (mp.state() == MediaPlayer.State.FAILED || mp.state() == MediaPlayer.State.ENDED
                || now - c.startedNanos > CANDIDATE_TIMEOUT_NANOS) {
            dropCandidate(p, mp.state() == MediaPlayer.State.FAILED ? String.valueOf(mp.error()) : "not in sync in time");
            AdaptiveQuality q = adaptive.get(t.screenId());
            if (c.adaptive != null && q != null) {
                q.switchFailed(c.adaptive, now); // nobody asked for it: no message, and no new try for a while
            } else {
                notifier.accept("minetv.switch.failed");
            }
            return;
        }
        mp.setGain(0f);
        if (t.gamePaused()) {
            // the singleplayer pause menu stops the players but not the server timeline: wait, re-sync on resume
            mp.setPaused(true);
            c.inSync = 0;
            c.drift.reset();
            return;
        }
        boolean hold;
        long target;
        double speed;
        if (p.live) {
            hold = t.gamePaused();
            target = liveTargetUs(p);
            speed = 1.0;
        } else if (local != null) {
            hold = local.paused || t.gamePaused();
            target = cur.positionUs(now);
            speed = local.speed;
        } else {
            hold = t.timelinePaused() || t.gamePaused();
            target = t.timelineUs();
            speed = t.speed();
        }
        mp.setPaused(hold);
        if (Math.abs(mp.speed() - speed) > 1e-6) {
            mp.setSpeed(speed, !hold);
        }
        if (mp.state() != MediaPlayer.State.PLAYING || mp.hasVideo() && c.frames == 0) {
            return;
        }
        long drift = DriftController.NONE;
        if (hold) {
            if (!mp.seeking()) {
                drift = mp.positionUs(now) - target;
                if (Math.abs(drift) > 100_000) {
                    mp.seek(target, false);
                    c.inSync = 0;
                    return;
                }
            }
        } else {
            long clock = mp.clockUs(now);
            if (clock != SmoothedClock.NONE && !mp.buffering()) {
                drift = clock - target;
            }
            DriftController.Decision d = c.drift.update(drift, true, now);
            if (d.action() == DriftController.Action.SEEK) {
                mp.seek(target, true);
                c.inSync = 0;
                return;
            }
            mp.setCompensation(d.ratio());
        }
        c.lastDriftUs = drift;
        c.inSync = drift != DriftController.NONE && Math.abs(drift) <= CANDIDATE_SYNC_US ? c.inSync + 1 : 0;
        if (c.inSync >= CANDIDATE_SYNC_TICKS) {
            swap(p, t, c, now);
        }
    }

    /** Puts the candidate in place of the current player; the old one fades out and closes shortly after. */
    private void swap(Playback p, PlaybackTarget t, Candidate c, long now) {
        MediaPlayer old = p.player;
        long oldDrift = DriftController.NONE;
        if (old != null) {
            long clock = old.clockUs(now);
            long cand = c.player.clockUs(now);
            if (clock != SmoothedClock.NONE && cand != SmoothedClock.NONE) {
                oldDrift = cand - clock;
            }
            p.total.add(old.drainStats());
            old.setGain(0f);
            if (p.retiring != null) {
                p.retiring.close();
            }
            p.retiring = old;
            p.retireAtNanos = now + RETIRE_NANOS;
        }
        p.player = c.player;
        p.plan = c.plan;
        p.quality = c.quality;
        p.audioTrack = c.audioTrack;
        p.candidate = null;
        p.drift.reset();
        p.lastDecision = null;
        p.lastDecoded = c.player.decodedVideoFrames();
        p.lastDroppedTotal = c.player.droppedFrames();
        p.switches++;
        p.lastSwitchDriftUs = c.lastDriftUs;
        p.switchTraceUntilNanos = now + 3_000_000_000L;
        if (p.subtitleKey.startsWith("emb:")) {
            closeSubtitles(p); // stream indexes belong to the old container
        }
        LOG.info("[SWITCH] screen={} to={} quality={} audio={} afterMs={} candidateDriftMs={} newMinusOldMs={}",
                t.name(), c.plan.variant() == null ? "audio" : c.plan.variant().label(), c.quality, c.audioTrack,
                (now - c.startedNanos) / 1_000_000,
                c.lastDriftUs == DriftController.NONE ? "NONE" : String.format(Locale.ROOT, "%.1f", c.lastDriftUs / 1000.0),
                oldDrift == DriftController.NONE ? "NONE" : String.format(Locale.ROOT, "%.1f", oldDrift / 1000.0));
    }

    /**
     * One {@code [SWITCH-TRACE]} line per tick while a switch runs and for 3 s after the swap (verbose logs):
     * the drift of the player on screen and of the candidate, so the sync test sees the whole transition rather
     * than one sample per second.
     */
    private void traceSwitch(Playback p, PlaybackTarget t, long now) {
        if (p.switchTraceStartNanos == 0 || !verbose()) {
            return;
        }
        if (now > p.switchTraceUntilNanos || p.candidate == null && p.switchTraceUntilNanos == Long.MAX_VALUE) {
            p.switchTraceStartNanos = 0; // done, or the candidate was dropped
            return;
        }
        Candidate c = p.candidate;
        LOG.info(String.format(Locale.ROOT, "[SWITCH-TRACE] screen=%s t=%d phase=%s drift=%s cand=%s wallMs=%d",
                t.name(), (now - p.switchTraceStartNanos) / 1_000_000, c != null ? "warmup" : "swapped",
                p.lastDriftUs == DriftController.NONE ? "NONE" : String.format(Locale.ROOT, "%.1f", p.lastDriftUs / 1000.0),
                c == null || c.lastDriftUs == DriftController.NONE ? "NONE"
                        : String.format(Locale.ROOT, "%.1f", c.lastDriftUs / 1000.0), System.currentTimeMillis()));
    }

    private void tickRetiring(Playback p, long now) {
        if (p.retiring != null && now >= p.retireAtNanos) {
            p.retiring.close();
            p.retiring = null;
        }
    }

    /** Closes the switch candidate, if any; {@code reason} non-null logs why it was abandoned. */
    private void dropCandidate(Playback p, @Nullable String reason) {
        Candidate c = p.candidate;
        if (c == null) {
            return;
        }
        p.candidate = null;
        c.player.close();
        if (reason != null) {
            LOG.warn("Screen '{}': quality/audio switch abandoned ({}), keeping the current stream", p.opened.name(),
                    reason);
        }
    }

    // ================================================================== subtitles

    /**
     * Follows the subtitle preference of a screen (MOD_PROMPT §6): the resolver's tracks first (YouTube
     * captions, HLS subtitle renditions), else a text subtitle stream inside the container.
     */
    private void refreshSubtitles(Playback p, UUID id) {
        MediaPlayer mp = p.player;
        ResolvedMedia m = p.media;
        if (mp == null || m == null) {
            return;
        }
        p.subtitleClockUs = p.lastClockUs == SmoothedClock.NONE ? mp.positionUs(System.nanoTime()) : p.lastClockUs;
        String pref = MineTvSettings.subtitles(id);
        String key = "off";
        ResolvedMedia.SubtitleTrack ext = null;
        MediaPlayer.EmbeddedSubtitle emb = null;
        if (!pref.equals("off")) {
            ext = SubtitlePick.choose(m.subtitles(), pref, ResolvedMedia.SubtitleTrack::language,
                    ResolvedMedia.SubtitleTrack::autoGenerated);
            if (ext != null) {
                key = "ext:" + ext.url();
            } else {
                emb = SubtitlePick.choose(mp.embeddedSubtitles(), pref, MediaPlayer.EmbeddedSubtitle::language,
                        e -> false);
                if (emb != null) {
                    key = "emb:" + emb.index();
                }
            }
        }
        if (key.equals(p.subtitleKey)) {
            return;
        }
        closeSubtitles(p);
        p.subtitleKey = key;
        if (ext != null) {
            Map<String, String> headers = p.plan != null ? p.plan.headers() : Map.of();
            SubtitleLoader loader = new SubtitleLoader(ext.url(), ext.format(), headers, () -> p.subtitleClockUs,
                    () -> {
                        MediaPlayer cur = p.player;
                        return cur == null ? null : cur.streamStartUs();
                    });
            p.subtitleLoader = loader;
            p.subtitleCues = loader.timeline();
            LOG.info("Screen '{}': subtitles {} [{}]{}", p.opened.name(), ext.name(), ext.language(),
                    ext.autoGenerated() ? " (auto-generated)" : "");
        } else if (emb != null) {
            p.subtitleCues = mp.embeddedCues(emb.index());
            LOG.info("Screen '{}': subtitles from stream {} ({}, {})", p.opened.name(), emb.index(), emb.codec(),
                    emb.language());
        }
    }

    private static void closeSubtitles(Playback p) {
        if (p.subtitleLoader != null) {
            p.subtitleLoader.close();
            p.subtitleLoader = null;
        }
        p.subtitleCues = null;
        p.subtitleKey = "off";
    }

    /** @return the subtitle languages a screen can show now (menu), resolver tracks and embedded streams */
    public List<String> subtitleLanguages(UUID id) {
        Playback p = playbacks.get(id);
        List<String> out = new ArrayList<>();
        if (p == null) {
            return out;
        }
        if (p.media != null) {
            for (ResolvedMedia.SubtitleTrack s : p.media.subtitles()) {
                if (!s.language().isEmpty() && !out.contains(s.language())) {
                    out.add(s.language());
                }
            }
        }
        if (p.player != null) {
            for (MediaPlayer.EmbeddedSubtitle e : p.player.embeddedSubtitles()) {
                if (!e.language().isEmpty() && !out.contains(e.language())) {
                    out.add(e.language());
                }
            }
        }
        return out;
    }

    /** @return the quality labels of a screen's media, best first (menu) */
    public List<String> qualities(UUID id) {
        Playback p = playbacks.get(id);
        List<String> out = new ArrayList<>();
        if (p == null || p.media == null) {
            return out;
        }
        p.media.variants().stream()
                .sorted(java.util.Comparator.comparingInt(ResolvedMedia.VideoVariant::quality)
                        .thenComparingDouble(ResolvedMedia.VideoVariant::fps).reversed())
                .forEach(v -> {
                    if (v.quality() > 0 && !out.contains(v.label())) {
                        out.add(v.label());
                    }
                });
        return out;
    }

    /** @return the audio track languages of a screen's media (menu) */
    public List<ResolvedMedia.AudioTrack> audioTracks(UUID id) {
        Playback p = playbacks.get(id);
        return p == null || p.media == null ? List.of() : p.media.audioTracks();
    }

    /**
     * @return the streams in use (menu): {quality label, audio language, switch target or ""}, or null without
     *         a player
     */
    public String @Nullable [] currentStreams(UUID id) {
        Playback p = playbacks.get(id);
        if (p == null || p.plan == null) {
            return null;
        }
        Candidate c = p.candidate;
        String switching = c == null ? "" : (c.plan.variant() == null ? "" : c.plan.variant().label())
                + (c.plan.audio() == null ? "" : " / " + c.plan.audio().language());
        return new String[] {p.plan.variant() == null ? "" : p.plan.variant().label(),
                p.plan.audio() == null ? "" : p.plan.audio().language(), switching};
    }

    /**
     * A LOCAL-mode control from the menu: the same path as a server {@code ClientSetting LOCAL_*}
     * (PROTOCOL.md §10.2 value formats).
     */
    public void localAction(ClientSession session, UUID id, ClientSettingKey key, String value) {
        localControl(session, id, new S2CPacket.ClientSetting(id, key, value));
    }

    /**
     * @return the position the player shows on a screen (ms), -1 when nothing plays there; for the menu's seek
     *         bar in LOCAL mode, where the server timeline does not apply
     */
    public long shownPositionMs(UUID id) {
        LocalState ls = localStates.get(id);
        Playback p = playbacks.get(id);
        if (p != null && p.player != null && p.player.state() != MediaPlayer.State.FAILED) {
            return p.player.positionUs(System.nanoTime()) / 1000;
        }
        return ls != null ? ls.positionUs / 1000 : -1;
    }

    /** @return whether a LOCAL screen is paused locally */
    public boolean locallyPaused(UUID id) {
        LocalState ls = localStates.get(id);
        return ls != null && ls.paused;
    }

    /** @return the local speed of a LOCAL screen (1 when unknown) */
    public double localSpeed(UUID id) {
        LocalState ls = localStates.get(id);
        return ls != null ? ls.speed : 1.0;
    }

    /** @return the duration the player found (ms), -1 if unknown */
    public long playerDurationMs(UUID id) {
        Playback p = playbacks.get(id);
        return p != null && p.player != null && p.player.durationUs() > 0 ? p.player.durationUs() / 1000 : -1;
    }

    /** Resolves a URL for the menu (queue add, playlist import); the result is cached for the player. */
    public CompletableFuture<ResolvedMedia> resolveForMenu(String url) {
        return resolver.resolve(url, false);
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
        if (p != null && (!p.opened.itemId().equals(pb.itemId()) || p.player == null)) {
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
            Candidate c = p.candidate;
            if (c != null) {
                // keep the candidate's decoder at its clock: its frames are presented (and dropped) unseen
                VideoFrame cf = c.player.pollFrame(now);
                if (cf != null) {
                    c.frames++;
                    c.player.releaseFrame(cf);
                }
            }
            if (p.player == null) {
                continue;
            }
            VideoFrame f = p.player.pollFrame(now);
            p.renderFrames++;
            if (f != null) {
                long t0 = System.nanoTime();
                p.texture.upload(f.pixels(), f.width(), f.height(), f.layout().stridePixels());
                long dt = System.nanoTime() - t0;
                p.uploads++;
                p.uploadsTotal++;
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
        if (p.player == null) {
            return;
        }
        long clock = p.player.clockUs(now);
        DriftController.Decision d = p.lastDecision;
        long[] buf = p.player.bufferLevels();
        String line = String.format(Locale.ROOT,
                "[SYNC] screen=%s mode=%s state=%s rev=%d serverNow=%.0f target=%.1f clock=%s drift=%s filt=%s "
                        + "comp=%.4f speed=%.2f player=%s seeks=%d seekLat=%d followRes=%.1f lead=%.1f out=%.2f wallMs=%d "
                        + "pdt=%s latency=%d",
                t.name(), t.mode(), t.state(), t.revision(), serverNowMs,
                p.live ? liveTargetUs(p) / 1000.0 : t.mode() == PlaybackMode.LOCAL ? -1.0 : t.timelineUs() / 1000.0,
                clock == SmoothedClock.NONE ? "NONE" : String.format(Locale.ROOT, "%.1f", clock / 1000.0),
                p.lastDriftUs == DriftController.NONE ? "NONE"
                        : String.format(Locale.ROOT, "%.1f", p.lastDriftUs / 1000.0),
                d == null || d.filteredDriftUs() == DriftController.NONE ? "NONE"
                        : String.format(Locale.ROOT, "%.1f", d.filteredDriftUs() / 1000.0),
                p.player.compensation(), p.player.speed(), p.player.state(), p.seeks,
                p.player.lastSeekLatencyUs() / 1000, p.player.lastFollowResidualUs() / 1000.0,
                MediaPlayer.followLeadUs() / 1000.0, buf[2] / 1e6, System.currentTimeMillis(),
                // live: the PDT on screen, so clients can be compared whatever latency each chose
                p.live && clock != SmoothedClock.NONE ? String.valueOf(p.liveEpochMs + clock / 1000) : "NONE",
                p.live ? liveLatencyMs(p) : 0);
        if (verbose()) {
            LOG.info(line);
        } else {
            LOG.debug(line);
        }
    }

    private void logTotal(Playback p) {
        if (p.player != null) {
            p.total.add(p.player.drainStats());
        }
        if (p.total.frames() > 0) {
            LOG.info("[A/V] '{}' TOTAL {} ({})", p.opened.name(), p.total.format(), p.opened.url());
        }
    }

    /** Submits the quads and overlays of all screens. */
    public void submit(SubmitNodeCollector collector, PoseStack poseStack, Vec3 camera) {
        long now = System.nanoTime();
        for (PlaybackTarget t : latest.values()) {
            ActivityPlanner.Reason reason = t.activity().reason();
            if (reason == ActivityPlanner.Reason.TOO_FAR || reason == ActivityPlanner.Reason.OUT_OF_VIEW) {
                continue; // distance / frustum culling: only its audio plays
            }
            Playback p = playbacks.get(t.screenId());
            List<Component> overlay = overlayFor(t, p, now);
            if (p != null && p.uploaded && t.videoActive()) {
                FitLayout fit = FitLayout.compute(t.fit(), t.geometry().width(), t.geometry().height(),
                        p.texture.width(), p.texture.height());
                ScreenRenderer.submit(collector, poseStack, camera, t.geometry(), fit.withUScale(p.texture.contentU()),
                        p.textureId);
                SubtitleTimeline cues = p.subtitleCues;
                if (cues != null && p.lastClockUs != SmoothedClock.NONE && overlay.isEmpty()) {
                    ScreenOverlay.submitSubtitles(collector, poseStack, camera, t.geometry(), fit,
                            cues.linesAt(p.lastClockUs));
                }
            } else if (p != null || !overlay.isEmpty()) {
                ScreenRenderer.submit(collector, poseStack, camera, t.geometry(),
                        new FitLayout(0, 0, 1, 1, 0, 0, 1, 1), null);
            }
            ScreenOverlay.submit(collector, poseStack, camera, t.geometry(), overlay);
        }
    }

    /** An error this client reported for an item: its translation key and the technical detail. */
    private record ItemError(UUID itemId, String key, String detail) {
    }

    private static List<Component> errorLines(String key, String detail) {
        if (detail.isEmpty()) {
            return List.of(Component.translatable(key));
        }
        return List.of(Component.translatable(key),
                Component.literal(detail.length() > 80 ? detail.substring(0, 80) + "…" : detail));
    }

    private List<Component> overlayFor(PlaybackTarget t, @Nullable Playback p, long now) {
        if (t.state() == PlayState.ERROR) {
            ItemError own = reportedErrors.get(t.screenId());
            if (own != null && own.itemId().equals(t.itemId())) {
                return errorLines(own.key(), own.detail());
            }
            if (p != null && p.errorKey != null) {
                return errorLines(p.errorKey, p.errorDetail);
            }
            return List.of(Component.translatable("minetv.overlay.server_error"));
        }
        if (t.activity().reason() == ActivityPlanner.Reason.OVER_LIMIT) {
            return List.of(Component.translatable("minetv.overlay.inactive"),
                    Component.translatable("minetv.overlay.inactive_hint", MineTvSettings.config().maxActiveScreens));
        }
        if (p == null) {
            return NativeFfmpeg.done() ? List.of() : List.of(Component.translatable("minetv.overlay.loading"));
        }
        if (p.errorKey != null) {
            return errorLines(p.errorKey, p.errorDetail);
        }
        MediaPlayer mp = p.player;
        if (mp == null) {
            return List.of(Component.translatable("minetv.overlay.loading"));
        }
        if (mp.state() == MediaPlayer.State.FAILED) {
            return errorLines("minetv.overlay.error", mp.error() == null ? "" : mp.error());
        }
        if (noPicture(t, p, mp, now)) {
            return List.of(Component.translatable(p.live ? "minetv.overlay.no_picture_live"
                    : "minetv.overlay.no_picture"), Component.translatable("minetv.overlay.no_picture_hint"));
        }
        LocalState ls = localStates.get(t.screenId());
        if (t.mode() == PlaybackMode.LOCAL && ls != null && ls.ended) {
            return List.of(Component.translatable("minetv.overlay.waiting_next"));
        }
        if (mp.state() == MediaPlayer.State.OPENING && !p.uploaded || mp.resumingVideo() && !p.uploaded) {
            return List.of(Component.translatable("minetv.overlay.loading"));
        }
        if (p.bufferingSinceNanos != 0 && now - p.bufferingSinceNanos >= OVERLAY_DELAY_NANOS) {
            return List.of(Component.translatable("minetv.overlay.buffering"));
        }
        // A live stream has no badge on the screen: its status is shown in the menu and in /mtvclient debug.
        return List.of();
    }

    /**
     * Whether a player that should show video has shown no picture for {@link #NO_PICTURE_NANOS}: the screen then
     * says so instead of staying black or "loading" forever (a live target outside the playlist, a stream the
     * decoder cannot read, a server that stopped sending). Media without video (radio, audio only) is exempt.
     */
    private boolean noPicture(PlaybackTarget t, Playback p, MediaPlayer mp, long now) {
        if (p.uploaded || !t.videoActive() || p.playerStartNanos == 0 || now - p.playerStartNanos < NO_PICTURE_NANOS
                || mp.state() != MediaPlayer.State.OPENING && !mp.hasVideo()) {
            return false;
        }
        if (!p.noPictureLogged) {
            p.noPictureLogged = true;
            LOG.warn("Screen '{}': no picture {} s after opening {} (state {}, {})", t.name(),
                    (now - p.playerStartNanos) / 1_000_000_000L, Http.shorten(t.url()), mp.state(),
                    p.live ? "live, latency " + liveLatencyMs(p) + " ms" : "video");
        }
        return true;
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
        out.add(String.format(Locale.ROOT, "MineTV '%s' | %s | %s rev %d | speed %.2f | %s%s", t.name(), t.mode(),
                t.state(), t.revision(), t.speed(), t.activity().activity(),
                t.activity().reason() == ActivityPlanner.Reason.NONE ? "" : " (" + t.activity().reason() + ")"));
        if (p == null || p.player == null) {
            ItemError own = reportedErrors.get(screenId);
            out.add(t.state() == PlayState.ERROR ? "server: playback error"
                    + (own != null && own.itemId().equals(t.itemId()) ? " (" + own.key() + " " + own.detail() + ")" : "")
                    : p != null && p.errorKey != null ? "resolve error: " + p.errorKey + " " + p.errorDetail
                    : p != null ? "resolving…" : "player: not running");
            return out;
        }
        MediaPlayer mp = p.player;
        PlaybackPlan plan = p.plan;
        ResolvedMedia m = p.media;
        String variant = plan == null || plan.variant() == null ? "audio only"
                : m != null && m.variants().size() == 1 && plan.variant().height() == 0 ? "direct (single quality)"
                : plan.variant().label() + " of " + (m == null ? 0 : m.variants().size()) + " (" + p.quality
                + adaptiveNote(p.opened.screenId(), p.quality) + ")";
        String audio = plan == null || plan.audio() == null ? "muxed"
                : plan.audio().name() + " [" + plan.audio().language() + "] separate";
        out.add(String.format(Locale.ROOT, "source %s, %s | video %s %dx%d | audio %s %s | %s%s",
                m != null ? m.sourceType() : t.sourceType(), variant,
                mp.videoCodec().isEmpty() ? "-" : mp.videoCodec(), mp.videoWidth(), mp.videoHeight(),
                mp.audioCodec().isEmpty() ? "-" : mp.audioCodec(), audio,
                mp.videoDecoder().isEmpty() ? "software decoding" : mp.videoDecoder().startsWith("software")
                        ? mp.videoDecoder() + " decoding" : mp.videoDecoder() + " (GPU) decoding",
                p.live ? " | LIVE, " + liveLatencyText(p) : ""));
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
        Candidate c = p.candidate;
        out.add(String.format(Locale.ROOT, "switches %d%s%s | subtitles %s%s | volume %d %% × %d %%, %s",
                p.switches,
                p.lastSwitchDriftUs == DriftController.NONE ? ""
                        : String.format(Locale.ROOT, " (last at drift %+.1f ms)", p.lastSwitchDriftUs / 1000.0),
                c == null ? "" : String.format(Locale.ROOT, " | switching to %s/%s: drift %s",
                        c.quality, c.audioTrack, c.lastDriftUs == DriftController.NONE ? "-"
                                : String.format(Locale.ROOT, "%+.1f ms", c.lastDriftUs / 1000.0)),
                p.subtitleKey.equals("off") ? "off" : p.subtitleKey.startsWith("emb:") ? "embedded" : "external",
                p.subtitleCues == null ? "" : " (" + p.subtitleCues.size() + " cues)",
                MineTvSettings.config().volume, MineTvSettings.personal(screenId).volume, t.audioMode()));
        long clock = p.lastClockUs;
        out.add(String.format(Locale.ROOT, "player %s%s | position %s / %s",
                mp.state(), mp.paused() ? " (paused)" : mp.buffering() ? " (buffering)" : "",
                clock == SmoothedClock.NONE ? "-" : String.format(Locale.ROOT, "%.3f s", clock / 1e6),
                mp.durationUs() > 0 ? String.format(Locale.ROOT, "%.1f s", mp.durationUs() / 1e6) : "?"));
        return out;
    }

    /**
     * @return "latency 9.8 s (minimum 8.0 s)": the actual distance of the shown picture behind the live edge
     *         (server now − PDT of the shown frame) and the target it is held at
     */
    private String liveLatencyText(Playback p) {
        long clock = p.lastClockUs;
        String actual = clock == SmoothedClock.NONE || Double.isNaN(serverNowMs) ? "-"
                : String.format(Locale.ROOT, "%.1f s", (serverNowMs - p.liveEpochMs - clock / 1000.0) / 1000.0);
        return String.format(Locale.ROOT, "latency %s (target %.1f s, minimum %.1f s)", actual,
                liveLatencyMs(p) / 1000.0, liveLatencyMinimum(p.localMode) / 1000.0);
    }

    /**
     * Totals for the M7 measurements: {targets decoding video, targets audio only, running players, frames uploaded
     * since the players were opened, players decoding on the GPU, frames decoded in the last second, frames dropped
     * as late in the last second}.
     */
    public long[] summary() {
        long video = 0;
        long audio = 0;
        for (PlaybackTarget t : latest.values()) {
            if (t.videoActive()) {
                video++;
            } else {
                audio++;
            }
        }
        long players = 0;
        long uploads = 0;
        long gpu = 0;
        long decoded = 0;
        long dropped = 0;
        for (Playback p : playbacks.values()) {
            MediaPlayer mp = p.player;
            if (mp != null) {
                players++;
                uploads += p.uploadsTotal;
                decoded += Math.round(p.decodeFps);
                dropped += p.droppedPerSecond;
                if (!mp.videoDecoder().isEmpty() && !mp.videoDecoder().startsWith("software")) {
                    gpu++;
                }
            }
        }
        return new long[] {video, audio, players, uploads, gpu, decoded, dropped};
    }

    /** @return state of each screen's player, for {@code /mtvclient status} */
    public List<String> describe() {
        List<String> out = new ArrayList<>();
        for (Playback p : playbacks.values()) {
            MediaPlayer mp = p.player;
            if (mp == null) {
                out.add(p.opened.name() + ": " + (p.errorKey != null ? "ERROR " + p.errorKey + " " + p.errorDetail
                        : "RESOLVING"));
                continue;
            }
            out.add(p.opened.name() + ": " + mp.state() + (mp.error() != null ? " " + mp.error() : "")
                    + " " + mp.videoWidth() + "x" + mp.videoHeight() + (p.live ? " LIVE" : ""));
        }
        return out;
    }

    /** @return whether no player is open */
    public boolean isEmpty() {
        return playbacks.isEmpty();
    }

    /**
     * Stops everything (disconnect, world change, exit). Client thread only: closing the GPU textures elsewhere
     * fails (TextureManager only logs it) and leaks them. Callers on other threads must not queue this with
     * {@code Minecraft.execute}: {@code Minecraft.disconnect()} drops queued tasks; the client hooks request it
     * for the next client tick instead.
     */
    public void closeAll() {
        if (!Minecraft.getInstance().isSameThread()) {
            throw new IllegalStateException("ScreenPlayers.closeAll() off the client thread");
        }
        for (Playback p : playbacks.values()) {
            release(p);
        }
        playbacks.clear();
        latest.clear();
        localStates.clear();
        adaptive.clear(); // a new server, maybe a new connection
        reportedErrors.clear();
        warnedUnavailable = false;
    }
}
