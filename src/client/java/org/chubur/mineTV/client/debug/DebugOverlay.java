package org.chubur.mineTV.client.debug;

import java.util.List;
import java.util.UUID;
import net.minecraft.client.DeltaTracker;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.network.chat.Component;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.client.MineTVClient;
import org.chubur.mineTV.client.player.ScreenPlayers;
import org.jspecify.annotations.Nullable;

/**
 * {@code /mtvclient debug} (MOD_PROMPT §8): a HUD panel for the screen the player is looking at with source,
 * codecs, decode rate, dropped frames, A/V offset, drift to the server timeline, rate compensation, clock
 * offset and RTT, buffer levels, play state and revision. The values come from {@link ScreenPlayers#debugLines}.
 */
public final class DebugOverlay {

    /** How far the look ray reaches. */
    private static final double REACH = 128;
    private static final int TEXT = 0xFFFFFFFF;
    private static final int BACKDROP = 0x90000000;

    private final ScreenPlayers players;
    private boolean enabled;

    public DebugOverlay(ScreenPlayers players) {
        this.players = players;
    }

    /** @return the new state */
    public boolean toggle() {
        enabled = !enabled;
        return enabled;
    }

    public boolean enabled() {
        return enabled;
    }

    /** @return the screen under the crosshair, or {@code null} */
    public @Nullable UUID lookedAt(Minecraft mc) {
        var player = mc.player;
        if (player == null) {
            return null;
        }
        Vec3 eye = player.getEyePosition();
        Vec3 dir = player.getViewVector(1f);
        return players.screenAt(eye, dir, REACH);
    }

    /**
     * HUD element callback. An invalid wand selection is reported to players only by the server's detailed
     * message (PROTOCOL.md §10.1); this panel adds the raw {@code Selection.problem} key for debugging.
     */
    public void extract(GuiGraphicsExtractor graphics, DeltaTracker delta) {
        if (!enabled) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return; // (the HUD is not drawn at all while F1 hides the GUI)
        }
        Font font = mc.font;
        UUID id = lookedAt(mc);
        var session = MineTVClient.session();
        List<String> lines = new java.util.ArrayList<>(id == null
                ? List.of(Component.translatable("minetv.debug.no_screen").getString())
                : players.debugLines(id, session));
        var sel = session == null ? null : session.selection();
        if (sel != null && !sel.valid() && !sel.problem().isEmpty()) {
            lines.add("selection: " + sel.problem());
        }
        int y = 4;
        for (String line : lines) {
            int w = font.width(line);
            graphics.fill(2, y - 1, 6 + w, y + font.lineHeight, BACKDROP);
            graphics.text(font, line, 4, y, TEXT, false);
            y += font.lineHeight + 1;
        }
    }
}
