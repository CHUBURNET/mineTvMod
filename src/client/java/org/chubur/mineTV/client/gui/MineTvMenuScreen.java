package org.chubur.mineTV.client.gui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.Consumer;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.components.tabs.MenuTabBar;
import net.minecraft.client.gui.components.tabs.Tab;
import net.minecraft.client.gui.components.tabs.TabManager;
import net.minecraft.client.gui.components.toasts.SystemToast;
import net.minecraft.client.gui.layouts.GridLayout;
import net.minecraft.client.gui.layouts.Layout;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.gui.screens.ConfirmScreen;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.input.MouseButtonEvent;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.chubur.mineTV.client.config.MineTvSettings;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.chubur.mineTV.client.net.ClientSession;
import org.chubur.mineTV.client.player.ScreenPlayers;
import org.chubur.mineTV.client.state.ClientScreen;
import org.chubur.mineTV.config.PersonalSettings;
import org.chubur.mineTV.media.resolve.ResolveException;
import org.chubur.mineTV.media.resolve.ResolvedMedia;
import org.chubur.mineTV.protocol.Batching;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.data.ScreenData;
import org.chubur.mineTV.protocol.packet.C2SPacket;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.ClientSettingKey;
import org.chubur.mineTV.protocol.type.ControlAction;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlayState;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.ui.MenuRules;
import org.jspecify.annotations.Nullable;

/**
 * The screen menu (MOD_PROMPT §7), opened by the server's {@code OpenMenu}: tabs Playback, Queue, Video, Audio
 * and Screen. Controls the player may not use (permission bitmask, mode, live item) are disabled with a tooltip
 * that says why. Server-side changes go out as {@code Control} / {@code QueueEdit}; the menu rebuilds when the
 * server's answer changes the screen. Personal settings (volume, quality, subtitles, audio track) are stored
 * locally and applied at once.
 */
public final class MineTvMenuScreen extends Screen {
    private static final Logger LOG = LoggerFactory.getLogger("MineTV/menu");


    private static final int COLUMN = 310;
    private static final int ROW = 24;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int DIM = 0xFFA0A0A0;
    private static final int LIVE_RED = 0xFFFF5555;
    private static final SystemToast.SystemToastId DENIED_TOAST = new SystemToast.SystemToastId(3000L);
    /** last selected tab, kept across rebuilds and re-openings */
    private static int lastTab;

    private final UUID screenId;
    private final ClientSession session;
    private final ScreenPlayers players;
    private final TabManager tabManager;
    private final List<Tab> tabs = new ArrayList<>();
    private @Nullable MenuTabBar tabBar;
    private Object signature = "";
    // state kept across rebuilds
    private String urlText = "";
    private String nameText;
    private @Nullable UUID selectedItem;
    private @Nullable CompletableFuture<ResolvedMedia> resolving;
    private boolean resolvingPlayNow;
    private String resolvingUrl = "";
    private @Nullable ResolvedMedia pendingPlaylist;
    private Component status = Component.empty();
    // widgets read every frame
    private @Nullable SeekSlider seekSlider;
    private @Nullable Button playPause;
    private @Nullable Button speedButton;
    private int contentTop;
    private int left;

    public MineTvMenuScreen(UUID screenId, ClientSession session, ScreenPlayers players) {
        super(Component.translatable("minetv.menu.title"));
        this.screenId = screenId;
        this.session = session;
        this.players = players;
        ClientScreen s = session.screens().get(screenId);
        this.nameText = s == null ? "" : s.data().name();
        this.tabManager = new TabManager(this::addRenderableWidget, this::removeWidget,
                tab -> lastTab = Math.max(0, tabs.indexOf(tab)), tab -> { });
    }

    /** @return whether a MineTV menu is open (Denied then shows as a toast, PROTOCOL.md §10.1) */
    public static boolean isOpen() {
        return Minecraft.getInstance().gui.screen() instanceof MineTvMenuScreen;
    }

    /** Shows a {@code Denied} reason as a toast while the menu is open. */
    public static void toast(Component reason) {
        SystemToast.addOrUpdate(Minecraft.getInstance().gui.toastManager(), DENIED_TOAST,
                Component.translatable("minetv.menu.denied"), reason);
    }

    // ================================================================== auto-test hooks

    /** @return the screen this menu belongs to */
    public UUID screenId() {
        return screenId;
    }

    /** Selects a tab (0 Playback … 4 Screen), as a click on it would (auto-test menu tour). */
    public void selectTab(int index) {
        if (tabBar != null) {
            tabBar.selectTab(Math.clamp(index, 0, tabs.size() - 1), false);
        }
    }

    /** Types a URL and presses "Add to queue" (auto-test menu tour). */
    public void submitForTest(String url) {
        urlText = url;
        submitUrl(false);
    }

    /** @return whether a resolved playlist waits for "Replace" / "Append" */
    public boolean playlistPending() {
        return pendingPlaylist != null;
    }

    /** Presses "Append" (false) or "Replace queue" (true) for the pending playlist (auto-test menu tour). */
    public void importForTest(boolean replace) {
        importPlaylist(replace);
    }

    /** Changes this screen's personal settings as the Video/Audio tabs do (auto-test menu tour). */
    public void personalForTest(Consumer<PersonalSettings.Entry> change) {
        personal(change);
        rebuildWidgets();
    }

    // ================================================================== state

    private @Nullable ClientScreen screen() {
        return session.screens().get(screenId);
    }

    private int permissions() {
        ClientScreen s = screen();
        return s == null ? 0 : s.data().permissions();
    }

    private @Nullable QueueItem currentItem(ClientScreen s) {
        UUID id = s.playback().itemId();
        if (id == null) {
            return null;
        }
        for (QueueItem q : s.queue()) {
            if (q.itemId().equals(id)) {
                return q;
            }
        }
        return null;
    }

    /** What the widgets depend on: a change rebuilds them (the seek bar and labels update every frame). */
    private Object currentSignature() {
        ClientScreen s = screen();
        if (s == null) {
            return "gone";
        }
        ScreenData d = s.data();
        PlaybackState pb = s.playback();
        boolean localPaused = d.mode() == PlaybackMode.LOCAL && players.locallyPaused(screenId);
        return List.of(d.name(), d.mode(), d.loop(), d.shuffle(), d.autoplay(), d.audioMode(), d.radius(), d.fit(),
                d.locked(), d.facing(), d.permissions(), String.valueOf(pb.itemId()), pb.state(), pb.speed(),
                s.queue(), localPaused, players.localSpeed(screenId), players.qualities(screenId),
                players.subtitleLanguages(screenId), players.audioTracks(screenId).size(),
                pendingPlaylist == null ? "" : pendingPlaylist.title(), resolving == null);
    }

    // ================================================================== layout

    @Override
    protected void init() {
        tabs.clear();
        seekSlider = null;
        playPause = null;
        speedButton = null;
        ClientScreen s = screen();
        if (s == null) {
            return;
        }
        left = (width - COLUMN) / 2;
        contentTop = 24 + 22; // tab bar + screen name line
        tabs.add(new WidgetTab(Component.translatable("minetv.menu.tab.playback"), playbackWidgets(s)));
        tabs.add(new WidgetTab(Component.translatable("minetv.menu.tab.queue"), queueWidgets(s)));
        tabs.add(new WidgetTab(Component.translatable("minetv.menu.tab.video"), videoWidgets(s)));
        tabs.add(new WidgetTab(Component.translatable("minetv.menu.tab.audio"), audioWidgets(s)));
        tabs.add(new WidgetTab(Component.translatable("minetv.menu.tab.screen"), screenWidgets(s)));
        MenuTabBar.Builder b = MenuTabBar.builder(tabManager, width);
        for (Tab t : tabs) {
            b.addTab(t);
        }
        tabBar = b.build();
        addRenderableWidget(tabBar);
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, btn -> onClose())
                .bounds(width / 2 - 100, height - 26, 200, 20).build());
        tabBar.arrangeElements(width);
        tabBar.selectTab(Math.min(lastTab, tabs.size() - 1), false);
        signature = currentSignature();
    }

    @Override
    protected void setInitialFocus() {
    }

    /** The shared timeline keeps running on the server: the menu must not pause a singleplayer game. */
    @Override
    public boolean isPauseScreen() {
        return false;
    }

    @Override
    public void tick() {
        super.tick();
        ClientScreen s = screen();
        if (s == null || !session.isActive()) {
            LOG.debug("Menu closed: {}", s == null ? "screen " + screenId + " is gone" : "the session ended");
            onClose(); // the screen was deleted, or the connection ended
            return;
        }
        pollResolve(s);
        Object sig = currentSignature();
        if (!sig.equals(signature)) {
            rebuildWidgets();
        }
        updateLiveLabels(s);
    }

    private int row(int n) {
        return contentTop + n * ROW;
    }

    /** Disables a widget when {@code reason} is non-null, with the translated reason as its tooltip. */
    private static <T extends AbstractWidget> T gate(T w, @Nullable String reason) {
        if (reason != null) {
            w.active = false;
            w.setTooltip(Tooltip.create(Component.translatableWithFallback(reason, reason)));
        }
        return w;
    }

    private void send(C2SPacket p) {
        session.send(p);
    }

    private void control(ControlAction action) {
        send(C2SPacket.Control.simple(screenId, action));
    }

    // ================================================================== Playback tab

    private List<AbstractWidget> playbackWidgets(ClientScreen s) {
        List<AbstractWidget> w = new ArrayList<>();
        ScreenData d = s.data();
        PlaybackState pb = s.playback();
        QueueItem item = currentItem(s);
        int perms = d.permissions();
        String queueBlock = MenuRules.queueBlock(perms);
        boolean live = item != null && item.isLive();

        EditBox url = new EditBox(font, left, row(0), COLUMN, 20, Component.translatable("minetv.menu.url"));
        url.setMaxLength(Protocol.MAX_URL);
        url.setHint(Component.translatable("minetv.menu.url.hint"));
        url.setValue(urlText);
        url.setResponder(v -> urlText = v);
        w.add(gate(url, queueBlock));
        if (pendingPlaylist != null) {
            w.addAll(playlistChoice(row(1)));
        } else {
            w.add(gate(Button.builder(Component.translatable("minetv.menu.play_now"), b -> submitUrl(true))
                    .bounds(left, row(1), COLUMN / 2 - 2, 20).build(), resolving != null ? "minetv.menu.resolving" : queueBlock));
            w.add(gate(Button.builder(Component.translatable("minetv.menu.add_to_queue"), b -> submitUrl(false))
                    .bounds(left + COLUMN / 2 + 2, row(1), COLUMN / 2 - 2, 20).build(),
                    resolving != null ? "minetv.menu.resolving" : queueBlock));
        }

        // row 2: title (drawn); row 3: seek bar; row 4: transport
        boolean hasItem = item != null;
        long duration = item != null && item.durationMs() > 0 ? item.durationMs() : players.playerDurationMs(screenId);
        seekSlider = new SeekSlider(left, row(3), COLUMN, duration);
        w.add(gate(seekSlider, duration <= 0 && hasItem && !live ? "minetv.menu.unknown_duration"
                : MenuRules.timelineBlock(perms, d.mode(), hasItem, live, true)));

        int bw = (COLUMN - 12) / 4;
        // PROTOCOL.md §11.3: PREV restarts the current item; in LOCAL that is this player's own playback.
        boolean local = d.mode() == PlaybackMode.LOCAL;
        w.add(gate(Button.builder(Component.translatable("minetv.menu.restart"), b -> previous())
                .bounds(left, row(4), bw, 20).build(), MenuRules.restartBlock(perms, d.mode(), hasItem, live)));
        boolean playing = isPlaying(s);
        playPause = Button.builder(Component.translatable(playing ? "minetv.menu.pause" : "minetv.menu.play"),
                b -> togglePlay()).bounds(left + bw + 4, row(4), bw, 20).build();
        w.add(gate(playPause, MenuRules.timelineBlock(perms, d.mode(), hasItem || !s.queue().isEmpty(), live, playing)));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.next"), b -> control(ControlAction.NEXT))
                .bounds(left + 2 * (bw + 4), row(4), bw, 20).build(),
                MenuRules.nextBlock(perms, s.queue().size(), item == null ? -1 : s.queue().indexOf(item), d.loop())));
        speedButton = Button.builder(speedLabel(s), b -> nextSpeed())
                .bounds(left + 3 * (bw + 4), row(4), bw, 20).build();
        w.add(gate(speedButton, MenuRules.timelineBlock(perms, d.mode(), hasItem, live, true)));
        return w;
    }

    private boolean isPlaying(ClientScreen s) {
        if (s.data().mode() == PlaybackMode.LOCAL) {
            return s.playback().itemId() != null && !players.locallyPaused(screenId);
        }
        return s.playback().state() == PlayState.PLAYING;
    }

    private float currentSpeed(ClientScreen s) {
        return s.data().mode() == PlaybackMode.LOCAL ? (float) players.localSpeed(screenId) : s.playback().speed();
    }

    private Component speedLabel(ClientScreen s) {
        return Component.translatable("minetv.menu.speed", MenuRules.speed(currentSpeed(s)));
    }

    private void previous() {
        ClientScreen s = screen();
        if (s != null && s.data().mode() == PlaybackMode.LOCAL) {
            players.localAction(session, screenId, ClientSettingKey.LOCAL_SEEK, "0");
        } else {
            control(ControlAction.PREV);
        }
    }

    private void togglePlay() {
        ClientScreen s = screen();
        if (s == null) {
            return;
        }
        boolean playing = isPlaying(s);
        if (s.data().mode() == PlaybackMode.LOCAL) {
            players.localAction(session, screenId, playing ? ClientSettingKey.LOCAL_PAUSE : ClientSettingKey.LOCAL_PLAY, "");
        } else {
            control(playing ? ControlAction.PAUSE : ControlAction.PLAY);
        }
    }

    private void nextSpeed() {
        ClientScreen s = screen();
        if (s == null) {
            return;
        }
        float next = MenuRules.nextSpeed(currentSpeed(s));
        if (s.data().mode() == PlaybackMode.LOCAL) {
            players.localAction(session, screenId, ClientSettingKey.LOCAL_SPEED,
                    String.format(Locale.ROOT, "%.2f", next));
        } else {
            send(C2SPacket.Control.withFloat(screenId, ControlAction.SET_SPEED, next));
        }
    }

    private void seekTo(long ms) {
        ClientScreen s = screen();
        if (s == null) {
            return;
        }
        if (s.data().mode() == PlaybackMode.LOCAL) {
            players.localAction(session, screenId, ClientSettingKey.LOCAL_SEEK, Long.toString(ms));
        } else {
            send(C2SPacket.Control.seek(screenId, ms));
        }
    }

    /** @return the position shown on the screen now (ms), -1 when unknown */
    private long positionMs(ClientScreen s) {
        if (s.playback().itemId() == null) {
            return -1;
        }
        if (s.data().mode() == PlaybackMode.LOCAL) {
            return players.shownPositionMs(screenId);
        }
        return session.clock().isSynced() ? Math.max(0, s.playback().positionAt((long) session.clock().serverNowMs())) : -1;
    }

    private void updateLiveLabels(ClientScreen s) {
        if (playPause != null) {
            playPause.setMessage(Component.translatable(isPlaying(s) ? "minetv.menu.pause" : "minetv.menu.play"));
        }
        if (speedButton != null) {
            speedButton.setMessage(speedLabel(s));
        }
    }

    // ================================================================== URL / playlist import

    private void submitUrl(boolean playNow) {
        String url = urlText.strip();
        if (url.isEmpty()) {
            return;
        }
        if (!(url.startsWith("http://") || url.startsWith("https://")) || url.length() > Protocol.MAX_URL) {
            status = Component.translatable("minetv.denied.invalid_url");
            return;
        }
        resolvingUrl = url;
        resolvingPlayNow = playNow;
        resolving = players.resolveForMenu(url);
        status = Component.translatable("minetv.menu.resolving");
        rebuildWidgets();
    }

    private void pollResolve(ClientScreen s) {
        CompletableFuture<ResolvedMedia> f = resolving;
        if (f == null || !f.isDone()) {
            return;
        }
        resolving = null;
        ResolvedMedia m;
        try {
            m = f.join();
        } catch (CompletionException | java.util.concurrent.CancellationException e) {
            Throwable c = e.getCause() != null ? e.getCause() : e;
            String key = c instanceof ResolveException re ? re.key() : ResolveException.FAILED;
            status = Component.translatable(key);
            return;
        }
        if (m.isPlaylist()) {
            pendingPlaylist = m;
            int n = Math.min(m.playlist().size(), playlistLimit());
            status = Component.translatable("minetv.menu.playlist_found", m.title().isEmpty() ? resolvingUrl : m.title(), n);
            return;
        }
        QueueItem item = MenuRules.singleItem(resolvingUrl, m);
        int insert = resolvingPlayNow && s.playback().queueIndex() >= 0 ? s.playback().queueIndex() + 1 : -1;
        send(C2SPacket.QueueEdit.add(screenId, insert, List.of(item)));
        if (resolvingPlayNow) {
            send(C2SPacket.Control.jumpTo(screenId, insert >= 0 ? insert : s.queue().size()));
        }
        status = Component.translatable(resolvingPlayNow ? "minetv.menu.playing_now" : "minetv.menu.added",
                item.title().isEmpty() ? resolvingUrl : item.title());
        urlText = "";
    }

    private int playlistLimit() {
        var ack = session.helloAck();
        return ack == null ? 200 : Math.max(1, ack.playlistImportLimit());
    }

    private List<AbstractWidget> playlistChoice(int y) {
        String queueBlock = MenuRules.queueBlock(permissions());
        int bw = (COLUMN - 8) / 3;
        List<AbstractWidget> w = new ArrayList<>();
        w.add(gate(Button.builder(Component.translatable("minetv.menu.playlist.replace"), b -> importPlaylist(true))
                .bounds(left, y, bw, 20).build(), queueBlock));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.playlist.append"), b -> importPlaylist(false))
                .bounds(left + bw + 4, y, bw, 20).build(), queueBlock));
        w.add(Button.builder(CommonComponents.GUI_CANCEL, b -> {
            pendingPlaylist = null;
            status = Component.empty();
            rebuildWidgets();
        }).bounds(left + 2 * (bw + 4), y, bw, 20).build());
        return w;
    }

    /** "Replace queue with playlist" / "Append playlist": ADD batches within the 32 000-byte limit. */
    private void importPlaylist(boolean replace) {
        ResolvedMedia m = pendingPlaylist;
        if (m == null) {
            return;
        }
        List<QueueItem> items = MenuRules.playlistItems(m.playlist(), playlistLimit());
        List<C2SPacket.QueueEdit> batches = Batching.addBatches(screenId, -1, items, replace);
        batches.forEach(this::send);
        status = Component.translatable(replace ? "minetv.menu.playlist.replaced" : "minetv.menu.playlist.appended",
                items.size());
        pendingPlaylist = null;
        urlText = "";
        rebuildWidgets();
    }

    // ================================================================== Queue tab

    private List<AbstractWidget> queueWidgets(ClientScreen s) {
        List<AbstractWidget> w = new ArrayList<>();
        String queueBlock = MenuRules.queueBlock(s.data().permissions());
        int listBottom = height - 34 - 2 * ROW - 4;
        EditBox url = new EditBox(font, left, row(0), COLUMN - 104, 20, Component.translatable("minetv.menu.url"));
        url.setMaxLength(Protocol.MAX_URL);
        url.setHint(Component.translatable("minetv.menu.playlist.hint"));
        url.setValue(urlText);
        url.setResponder(v -> urlText = v);
        w.add(gate(url, queueBlock));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.add_to_queue"), b -> submitUrl(false))
                .bounds(left + COLUMN - 100, row(0), 100, 20).build(),
                resolving != null ? "minetv.menu.resolving" : queueBlock));
        int listTop = row(1);
        if (pendingPlaylist != null) {
            w.addAll(playlistChoice(row(1)));
            listTop = row(2);
        }
        QueueList list = new QueueList(minecraft, COLUMN, Math.max(30, listBottom - listTop), listTop, s);
        list.updateSizeAndPosition(COLUMN, Math.max(30, listBottom - listTop), left, listTop);
        w.add(list);
        int by = listBottom + 4;
        int bw = (COLUMN - 16) / 5;
        QueueItem sel = selected(s);
        int idx = sel == null ? -1 : s.queue().indexOf(sel);
        String noSel = sel == null ? "minetv.menu.select_item" : null;
        w.add(gate(Button.builder(Component.literal("↑"), b -> move(-1)).bounds(left, by, bw, 20)
                .tooltip(Tooltip.create(Component.translatable("minetv.menu.move_up"))).build(),
                queueBlock != null ? queueBlock : noSel != null ? noSel : idx <= 0 ? "minetv.menu.at_top" : null));
        w.add(gate(Button.builder(Component.literal("↓"), b -> move(1)).bounds(left + bw + 4, by, bw, 20)
                .tooltip(Tooltip.create(Component.translatable("minetv.menu.move_down"))).build(),
                queueBlock != null ? queueBlock : noSel != null ? noSel
                        : idx >= s.queue().size() - 1 ? "minetv.menu.at_bottom" : null));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.jump"), b -> jump())
                .bounds(left + 2 * (bw + 4), by, bw, 20).build(), queueBlock != null ? queueBlock : noSel));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.remove"), b -> removeSelected())
                .bounds(left + 3 * (bw + 4), by, bw, 20).build(), queueBlock != null ? queueBlock : noSel));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.clear"), b -> confirmClear())
                .bounds(left + 4 * (bw + 4), by, bw, 20).build(),
                queueBlock != null ? queueBlock : s.queue().isEmpty() ? MenuRules.QUEUE_EMPTY : null));
        return w;
    }

    private @Nullable QueueItem selected(ClientScreen s) {
        for (QueueItem q : s.queue()) {
            if (q.itemId().equals(selectedItem)) {
                return q;
            }
        }
        return null;
    }

    private void move(int delta) {
        ClientScreen s = screen();
        QueueItem sel = s == null ? null : selected(s);
        if (sel == null) {
            return;
        }
        int from = s.queue().indexOf(sel);
        int idx = from + delta;
        if (idx < 0 || idx >= s.queue().size()) {
            return;
        }
        QueueItem current = currentItem(s);
        int currentIndex = current == null ? -1 : s.queue().indexOf(current);
        int playNow = MenuRules.playNowAfterMove(from, idx, currentIndex);
        if (playNow < 0) {
            send(C2SPacket.QueueEdit.move(screenId, sel.itemId(), idx));
            return;
        }
        // Another item ends up above the playing one (moved up past it, or the playing one moved down):
        // it would only play after the whole queue, so offer to switch to it now.
        UUID itemId = sel.itemId();
        minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            if (yes) {
                send(C2SPacket.QueueEdit.move(screenId, itemId, idx));
                send(C2SPacket.Control.jumpTo(screenId, playNow));
            }
            minecraft.gui.setScreen(this);
        }, Component.translatable("minetv.menu.play_now_move.title"),
                Component.translatable("minetv.menu.play_now_move.message")));
    }

    private void jump() {
        ClientScreen s = screen();
        QueueItem sel = s == null ? null : selected(s);
        if (sel != null) {
            send(C2SPacket.Control.jumpTo(screenId, s.queue().indexOf(sel)));
        }
    }

    private void removeSelected() {
        ClientScreen s = screen();
        QueueItem sel = s == null ? null : selected(s);
        if (sel != null) {
            send(C2SPacket.QueueEdit.remove(screenId, sel.itemId()));
            selectedItem = null;
        }
    }

    private void confirmClear() {
        minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            if (yes) {
                send(C2SPacket.QueueEdit.clear(screenId));
            }
            minecraft.gui.setScreen(this);
        }, Component.translatable("minetv.menu.clear.title"), Component.translatable("minetv.menu.clear.message")));
    }

    /** @return the name of whoever added an item: online player, the screen owner, or "console" */
    private String adder(ClientScreen s, UUID id) {
        if (id.getMostSignificantBits() == 0 && id.getLeastSignificantBits() == 0) {
            return Component.translatable("minetv.menu.console").getString();
        }
        if (id.equals(s.data().owner())) {
            return s.data().ownerName();
        }
        var conn = minecraft.getConnection();
        PlayerInfo info = conn == null ? null : conn.getPlayerInfo(id);
        return info != null ? info.getProfile().name() : id.toString().substring(0, 8);
    }

    private final class QueueList extends ObjectSelectionList<QueueEntry> {
        QueueList(Minecraft mc, int w, int h, int y, ClientScreen s) {
            super(mc, w, h, y, 20);
            centerListVertically = false;
            UUID current = s.playback().itemId();
            int i = 0;
            for (QueueItem q : s.queue()) {
                QueueEntry e = new QueueEntry(q, i++, q.itemId().equals(current), adder(s, q.addedBy()));
                addEntry(e);
                if (q.itemId().equals(selectedItem)) {
                    setSelected(e);
                }
            }
        }

        @Override
        public int getRowWidth() {
            return width - 12;
        }

        @Override
        public void setSelected(@Nullable QueueEntry entry) {
            super.setSelected(entry);
            UUID id = entry == null ? null : entry.item.itemId();
            if (!Objects.equals(id, selectedItem)) {
                selectedItem = id;
                minecraft.execute(MineTvMenuScreen.this::rebuildWidgets); // button states depend on the selection
            }
        }
    }

    private final class QueueEntry extends ObjectSelectionList.Entry<QueueEntry> {
        final QueueItem item;
        final int index;
        final boolean current;
        final String adder;

        QueueEntry(QueueItem item, int index, boolean current, String adder) {
            this.item = item;
            this.index = index;
            this.current = current;
            this.adder = adder;
        }

        private String title() {
            return item.title().isEmpty() ? item.url() : item.title();
        }

        @Override
        public Component getNarration() {
            return Component.literal((index + 1) + ". " + title());
        }

        @Override
        public void extractContent(GuiGraphicsExtractor g, int mouseX, int mouseY, boolean hovered, float a) {
            int x = getContentX();
            int y = getContentY();
            int w = getContentWidth();
            String dur = item.isLive() ? Component.translatable("minetv.menu.live").getString()
                    : MenuRules.time(item.durationMs());
            String right = dur + "  " + adder;
            int rightW = font.width(right);
            String prefix = (current ? "▶ " : "") + (index + 1) + ". ";
            String t = font.plainSubstrByWidth(prefix + title(), w - rightW - 8);
            g.text(font, t, x + 2, y + 5, current ? 0xFF55FF55 : TEXT);
            g.text(font, right, x + w - rightW - 2, y + 5, DIM);
        }

        @Override
        public boolean mouseClicked(MouseButtonEvent event, boolean doubleClick) {
            if (doubleClick && MenuRules.queueBlock(permissions()) == null) {
                send(C2SPacket.Control.jumpTo(screenId, index));
            }
            return true;
        }
    }

    // ================================================================== Video tab

    private List<AbstractWidget> videoWidgets(ClientScreen s) {
        List<AbstractWidget> w = new ArrayList<>();
        // quality: "auto" + the resolved variants
        List<String> qualities = new ArrayList<>();
        qualities.add("auto");
        qualities.addAll(players.qualities(screenId));
        String q = MineTvSettings.quality(screenId);
        if (!qualities.contains(q)) {
            qualities.add(q);
        }
        w.add(CycleButton.builder((String v) -> v.equals("auto") ? Component.translatable("minetv.menu.auto")
                        : Component.literal(v), q)
                .withValues(qualities)
                .create(left, row(0), COLUMN, 20, Component.translatable("minetv.menu.quality"),
                        (b, v) -> personal(e -> e.quality = v)));
        // subtitles: "off" + languages of the tracks
        List<String> subs = new ArrayList<>();
        subs.add("off");
        subs.addAll(players.subtitleLanguages(screenId));
        String sub = MineTvSettings.subtitles(screenId);
        if (!subs.contains(sub)) {
            subs.add(sub);
        }
        w.add(CycleButton.builder((String v) -> v.equals("off") ? CommonComponents.OPTION_OFF : language(v), sub)
                .withValues(subs)
                .create(left, row(1), COLUMN, 20, Component.translatable("minetv.menu.subtitles"),
                        (b, v) -> personal(e -> e.subtitles = v)));
        // audio track / dub language
        Map<String, String> audio = new LinkedHashMap<>();
        audio.put("default", "");
        for (ResolvedMedia.AudioTrack t : players.audioTracks(screenId)) {
            if (!t.language().isEmpty()) {
                String base = t.language().toLowerCase(Locale.ROOT);
                audio.putIfAbsent(base, t.name() == null ? "" : t.name());
            }
        }
        String a = MineTvSettings.audioTrack(screenId);
        audio.putIfAbsent(a, "");
        CycleButton<String> audioButton = CycleButton.builder((String v) -> v.equals("default")
                        ? Component.translatable("minetv.menu.audio.default")
                        : audio.get(v).isEmpty() ? language(v) : Component.literal(audio.get(v)), a)
                .withValues(new ArrayList<>(audio.keySet()))
                .create(left, row(2), COLUMN, 20, Component.translatable("minetv.menu.audio_track"),
                        (b, v) -> personal(e -> e.audioTrack = v));
        w.add(gate(audioButton, audio.size() <= 1 ? "minetv.menu.single_audio" : null));
        // fit (screen setting)
        w.add(gate(CycleButton.builder((FitMode f) -> Component.translatable("minetv.fit." + f.name().toLowerCase(Locale.ROOT)),
                        s.data().fit())
                .withValues(FitMode.values())
                .create(left, row(3), COLUMN, 20, Component.translatable("minetv.menu.fit"),
                        (b, v) -> send(C2SPacket.Control.withEnum(screenId, ControlAction.SET_FIT, v))),
                MenuRules.settingsBlock(s.data().permissions())));
        return w;
    }

    private static Component language(String tag) {
        Locale ui = Locale.forLanguageTag(Minecraft.getInstance().getLanguageManager().getSelected().replace('_', '-'));
        String name = Locale.forLanguageTag(tag).getDisplayName(ui);
        if (name.isEmpty() || name.equalsIgnoreCase(tag)) {
            return Component.literal(tag);
        }
        return Component.literal(Character.toUpperCase(name.charAt(0)) + name.substring(1) + " (" + tag + ")");
    }

    /** Changes, saves and applies this screen's personal settings. */
    private void personal(Consumer<PersonalSettings.Entry> change) {
        PersonalSettings.Entry e = MineTvSettings.personal(screenId);
        change.accept(e);
        MineTvSettings.setPersonal(screenId, e);
        LOG.info("Menu: personal settings of screen {} = quality {}, audio {}, subtitles {}, volume {}", screenId,
                e.quality, e.audioTrack, e.subtitles, e.volume);
        players.applyPersonal(screenId);
    }

    // ================================================================== Audio tab

    private List<AbstractWidget> audioWidgets(ClientScreen s) {
        List<AbstractWidget> w = new ArrayList<>();
        w.add(new VolumeSlider(left, row(0), COLUMN, MineTvSettings.personal(screenId).volume));
        String settingsBlock = MenuRules.settingsBlock(s.data().permissions());
        w.add(gate(CycleButton.builder((AudioMode m) -> Component.translatable("minetv.audio_mode." + m.name().toLowerCase(Locale.ROOT)),
                        s.data().audioMode())
                .withValues(AudioMode.values())
                .withTooltip(m -> Tooltip.create(Component.translatable("minetv.audio_mode." + m.name().toLowerCase(Locale.ROOT) + ".tooltip")))
                .create(left, row(1), COLUMN, 20, Component.translatable("minetv.menu.audio_mode"),
                        (b, v) -> send(C2SPacket.Control.withEnum(screenId, ControlAction.SET_AUDIO_MODE, v))),
                settingsBlock));
        var ack = session.helloAck();
        float maxRadius = ack == null ? 64 : Math.max(1, ack.maxRadius());
        w.add(gate(new RadiusSlider(left, row(2), COLUMN, s.data().radius(), maxRadius), settingsBlock));
        return w;
    }

    // ================================================================== Screen tab

    private List<AbstractWidget> screenWidgets(ClientScreen s) {
        List<AbstractWidget> w = new ArrayList<>();
        ScreenData d = s.data();
        int perms = d.permissions();
        String settingsBlock = MenuRules.settingsBlock(perms);
        EditBox name = new EditBox(font, left, row(0), COLUMN - 104, 20, Component.translatable("minetv.menu.name"));
        name.setMaxLength(Protocol.MAX_NAME);
        name.setValue(nameText);
        name.setResponder(v -> nameText = v);
        w.add(gate(name, settingsBlock));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.rename"),
                        b -> send(C2SPacket.Control.setName(screenId, nameText.strip())))
                .bounds(left + COLUMN - 100, row(0), 100, 20).build(), settingsBlock));
        int half = COLUMN / 2 - 2;
        w.add(gate(CycleButton.builder((PlaybackMode m) -> Component.translatable("minetv.mode." + m.name().toLowerCase(Locale.ROOT)), d.mode())
                .withValues(PlaybackMode.values())
                .withTooltip(m -> Tooltip.create(Component.translatable("minetv.mode." + m.name().toLowerCase(Locale.ROOT) + ".tooltip")))
                .create(left, row(1), half, 20, Component.translatable("minetv.menu.mode"),
                        (b, v) -> setMode(v)), settingsBlock));
        w.add(gate(CycleButton.builder((LoopMode m) -> Component.translatable("minetv.loop." + m.name().toLowerCase(Locale.ROOT)), d.loop())
                .withValues(LoopMode.values())
                .create(left + half + 4, row(1), half, 20, Component.translatable("minetv.menu.loop"),
                        (b, v) -> send(C2SPacket.Control.withEnum(screenId, ControlAction.SET_LOOP, v))), settingsBlock));
        w.add(gate(CycleButton.onOffBuilder(d.shuffle())
                .create(left, row(2), half, 20, Component.translatable("minetv.menu.shuffle"),
                        (b, v) -> send(C2SPacket.Control.withBool(screenId, ControlAction.SET_SHUFFLE, v))), settingsBlock));
        w.add(gate(CycleButton.onOffBuilder(d.autoplay())
                .create(left + half + 4, row(2), half, 20, Component.translatable("minetv.menu.autoplay"),
                        (b, v) -> send(C2SPacket.Control.withBool(screenId, ControlAction.SET_AUTOPLAY, v))), settingsBlock));
        w.add(gate(CycleButton.booleanBuilder(Component.translatable("minetv.menu.locked.on"),
                        Component.translatable("minetv.menu.locked.off"), d.locked())
                .create(left, row(3), half, 20, Component.translatable("minetv.menu.locked"),
                        (b, v) -> send(C2SPacket.Control.withBool(screenId, ControlAction.SET_LOCKED, v))),
                MenuRules.lockBlock(perms)));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.flip"), b -> control(ControlAction.FLIP))
                .bounds(left + half + 4, row(3), half, 20)
                .tooltip(Tooltip.create(Component.translatable("minetv.menu.flip.tooltip"))).build(), settingsBlock));
        // PROTOCOL.md §11.1: quarter turns clockwise, shown in degrees
        w.add(gate(CycleButton.builder((Integer r) -> Component.literal(r * 90 + "°"), Math.floorMod(d.rotation(), 4))
                .withValues(0, 1, 2, 3)
                .withTooltip(r -> Tooltip.create(Component.translatable("minetv.menu.rotation.tooltip")))
                .create(left + half + 4, row(4), half, 20, Component.translatable("minetv.menu.rotation"),
                        (b, v) -> send(C2SPacket.Control.rotation(screenId, v))), settingsBlock));
        w.add(gate(Button.builder(Component.translatable("minetv.menu.delete").withStyle(net.minecraft.ChatFormatting.RED),
                        b -> confirmDelete())
                .bounds(left, row(5), COLUMN, 20).build(), MenuRules.deleteBlock(perms)));
        return w;
    }

    /**
     * SET_MODE (PROTOCOL.md §11.2): leaving LOCAL sends this player's own position of the current item, so
     * the shared timeline continues where they were; any other switch sends -1.
     */
    private void setMode(PlaybackMode target) {
        ClientScreen s = screen();
        long position = -1;
        if (s != null && s.data().mode() == PlaybackMode.LOCAL && target != PlaybackMode.LOCAL) {
            QueueItem item = currentItem(s);
            if (item != null && !item.isLive()) {
                position = Math.max(-1, players.shownPositionMs(screenId));
            }
        }
        LOG.info("Menu: mode of screen {} -> {} (local position {} ms)", screenId, target, position);
        send(C2SPacket.Control.setMode(screenId, target, position));
    }

    /**
     * Deleting has no protocol packet: the menu runs the server's own {@code /mtv delete} and {@code /mtv confirm}
     * after its confirmation dialog, so the server checks the permission as for the command.
     */
    private void confirmDelete() {
        ClientScreen s = screen();
        String name = s == null ? "" : s.data().name();
        minecraft.gui.setScreen(new ConfirmScreen(yes -> {
            if (yes && minecraft.getConnection() != null) {
                minecraft.getConnection().sendCommand("mtv delete --screen " + screenId);
                minecraft.getConnection().sendCommand("mtv confirm");
                minecraft.gui.setScreen(null);
            } else {
                minecraft.gui.setScreen(this);
            }
        }, Component.translatable("minetv.menu.delete.title"), Component.translatable("minetv.menu.delete.message", name)));
    }

    // ================================================================== render

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
        super.extractRenderState(g, mouseX, mouseY, a);
        ClientScreen s = screen();
        if (s == null) {
            return;
        }
        ScreenData d = s.data();
        String header = d.name() + " — " + Component.translatable("minetv.mode." + d.mode().name().toLowerCase(Locale.ROOT)).getString()
                + (d.locked() ? " — " + Component.translatable("minetv.menu.locked.on").getString() : "");
        g.centeredText(font, header, width / 2, 24 + 7, TEXT);
        if (!status.getString().isEmpty()) {
            g.centeredText(font, status, width / 2, height - 26 - 12, DIM);
        }
        int tab = tabs.indexOf(tabManager.getCurrentTab());
        if (tab == 0) {
            drawPlayback(g, s);
        } else if (tab == 2) {
            String[] streams = players.currentStreams(screenId);
            if (streams != null) {
                Component now = Component.translatable("minetv.menu.now_playing_stream",
                        streams[0].isEmpty() ? "—" : streams[0], streams[1].isEmpty() ? "—" : streams[1]);
                if (!streams[2].isEmpty()) {
                    now = now.copy().append(" ").append(Component.translatable("minetv.menu.switching", streams[2]));
                }
                g.textWithWordWrap(font, now, left, row(4) + 6, COLUMN, DIM);
                g.textWithWordWrap(font, Component.translatable("minetv.menu.personal_note"), left, row(4) + 30, COLUMN, DIM);
            }
        } else if (tab == 3) {
            g.textWithWordWrap(font, Component.translatable("minetv.menu.volume.note"), left, row(3) + 6, COLUMN, DIM);
        } else if (tab == 4) {
            // the left half of row 4; the rotation button takes the right half
            g.textWithWordWrap(font, Component.translatable("minetv.menu.owner", d.ownerName()), left, row(4) + 6,
                    COLUMN / 2 - 6, DIM);
        }
    }

    private void drawPlayback(GuiGraphicsExtractor g, ClientScreen s) {
        QueueItem item = currentItem(s);
        int y = row(2) + 6;
        if (item == null) {
            g.text(font, Component.translatable("minetv.menu.nothing_playing"), left, y, DIM);
            return;
        }
        String title = item.title().isEmpty() ? item.url() : item.title();
        int liveW = 0;
        if (item.isLive()) {
            String live = Component.translatable("minetv.overlay.live").getString();
            liveW = font.width(live) + 6;
            g.text(font, live, left + COLUMN - liveW + 6, y, LIVE_RED);
        }
        g.text(font, font.plainSubstrByWidth(title, COLUMN - liveW), left, y, TEXT);
        SeekSlider seek = seekSlider;
        if (seek != null && !item.isLive()) {
            long pos = positionMs(s);
            seek.follow(pos);
        }
    }

    // ================================================================== widgets

    /** A slider that previews the position while dragged and sends one SEEK on release. */
    private final class SeekSlider extends AbstractSliderButton {
        private final long durationMs;
        private boolean dragging;

        SeekSlider(int x, int y, int w, long durationMs) {
            super(x, y, w, 20, Component.empty(), 0);
            this.durationMs = durationMs;
            updateMessage();
        }

        /** Moves the handle with playback unless the user holds it. */
        void follow(long positionMs) {
            if (!dragging && durationMs > 0 && positionMs >= 0) {
                value = Math.clamp((double) positionMs / durationMs, 0, 1);
                updateMessage();
            } else if (positionMs < 0) {
                setMessage(Component.literal(MenuRules.time(-1) + " / " + MenuRules.time(durationMs)));
            }
        }

        @Override
        protected void updateMessage() {
            long pos = MenuRules.seekTarget(value, durationMs);
            setMessage(Component.literal(MenuRules.time(durationMs > 0 ? pos : -1) + " / " + MenuRules.time(durationMs)));
        }

        @Override
        protected void applyValue() {
            if (!dragging) {
                seekTo(MenuRules.seekTarget(value, durationMs)); // keyboard arrows
            }
        }

        @Override
        public void onClick(MouseButtonEvent event, boolean doubleClick) {
            dragging = true;
            super.onClick(event, doubleClick);
        }

        @Override
        public void onRelease(MouseButtonEvent event) {
            super.onRelease(event);
            if (dragging) {
                dragging = false;
                seekTo(MenuRules.seekTarget(value, durationMs));
            }
        }
    }

    /** Personal volume 0–200 % (MOD_PROMPT §5), applied while dragging, saved on release. */
    private final class VolumeSlider extends AbstractSliderButton {
        VolumeSlider(int x, int y, int w, int volume) {
            super(x, y, w, 20, Component.empty(), volume / 200.0);
            updateMessage();
        }

        private int volume() {
            return (int) Math.round(value * 40) * 5;
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable("minetv.menu.volume", volume()));
        }

        @Override
        protected void applyValue() {
            PersonalSettings.Entry e = MineTvSettings.personal(screenId);
            e.volume = volume();
            MineTvSettings.setPersonal(screenId, e, false);
        }

        @Override
        public void onRelease(MouseButtonEvent event) {
            super.onRelease(event);
            MineTvSettings.setPersonal(screenId, MineTvSettings.personal(screenId), true);
        }
    }

    /** Audio radius (screen setting), sent once on release. */
    private final class RadiusSlider extends AbstractSliderButton {
        private final float max;

        RadiusSlider(int x, int y, int w, float radius, float max) {
            super(x, y, w, 20, Component.empty(), Math.clamp((radius - 1) / Math.max(1e-3, max - 1), 0, 1));
            this.max = max;
            updateMessage();
        }

        private float radius() {
            return Math.round(1 + value * (max - 1));
        }

        @Override
        protected void updateMessage() {
            setMessage(Component.translatable("minetv.menu.radius", (int) radius()));
        }

        @Override
        protected void applyValue() {
        }

        @Override
        public void onRelease(MouseButtonEvent event) {
            super.onRelease(event);
            send(C2SPacket.Control.withFloat(screenId, ControlAction.SET_RADIUS, radius()));
        }
    }

    /** A tab whose widgets are placed by the screen (absolute positions, rebuilt on resize). */
    private static final class WidgetTab implements Tab {
        private final Component title;
        private final List<AbstractWidget> widgets;
        private final GridLayout layout = new GridLayout();

        WidgetTab(Component title, List<AbstractWidget> widgets) {
            this.title = title;
            this.widgets = widgets;
        }

        @Override
        public Component getTabTitle() {
            return title;
        }

        @Override
        public Component getTabExtraNarration() {
            return Component.empty();
        }

        @Override
        public void visitChildren(Consumer<AbstractWidget> consumer) {
            widgets.forEach(consumer);
        }

        @Override
        public void doLayout(ScreenRectangle area) {
        }

        @Override
        public Layout getLayout() {
            return layout;
        }
    }
}
