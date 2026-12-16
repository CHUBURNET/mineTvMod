package org.chubur.mineTV.client.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import org.chubur.mineTV.client.config.MineTvSettings;
import org.chubur.mineTV.config.ClientConfig;
import org.jspecify.annotations.Nullable;

/**
 * Global client defaults (MOD_PROMPT §7): preferred quality, audio and subtitle language, hardware decoding,
 * decode cap, render distance, active screens, live latency (a minimum), MineTV volume and the FFmpeg path.
 * Opened with {@code /mtvclient options} or from ModMenu; "Done" saves {@code config/minetv/client.json}.
 */
public final class MineTvOptionsScreen extends Screen {

    private static final String[] QUALITIES = {"auto", "2160p", "1440p", "1080p", "720p", "480p", "360p", "240p", "144p"};
    private static final int LABEL = 0xFFA0A0A0;
    private static final int ERROR = 0xFFFF5555;

    private final @Nullable Screen parent;
    private final ClientConfig edit;
    private final List<Label> labels = new ArrayList<>();
    private @Nullable EditBox audioLang;
    private @Nullable EditBox subtitleLang;
    private Component error = Component.empty();

    private record Label(Component text, int x, int y) {
    }

    public MineTvOptionsScreen(@Nullable Screen parent) {
        super(Component.translatable("minetv.options.title"));
        this.parent = parent;
        this.edit = MineTvSettings.config().copy();
    }

    @Override
    protected void init() {
        labels.clear();
        int colW = 150;
        int x0 = width / 2 - colW - 4;
        int x1 = width / 2 + 4;
        int y = 34; // the rows fit a 240-unit-high screen (GUI scale 3 at 720p)
        List<String> qualities = new ArrayList<>(List.of(QUALITIES));
        if (!qualities.contains(edit.preferredQuality)) {
            qualities.add(edit.preferredQuality);
        }
        addRenderableWidget(CycleButton.builder((String v) -> v.equals("auto") ? Component.translatable("minetv.menu.auto")
                        : Component.literal(v), edit.preferredQuality)
                .withValues(qualities)
                .withTooltip(v -> Tooltip.create(Component.translatable("minetv.options.quality.tooltip")))
                .create(x0, y, colW, 20, Component.translatable("minetv.options.quality"),
                        (b, v) -> edit.preferredQuality = v));
        List<Integer> res = new ArrayList<>();
        for (int r : ClientConfig.DECODE_RESOLUTIONS) {
            res.add(r);
        }
        addRenderableWidget(CycleButton.builder((Integer v) -> Component.literal(v + "p"), edit.maxDecodeResolution)
                .withValues(res)
                .withTooltip(v -> Tooltip.create(Component.translatable("minetv.options.max_decode.tooltip")))
                .create(x1, y, colW, 20, Component.translatable("minetv.options.max_decode"),
                        (b, v) -> edit.maxDecodeResolution = v));
        y += 24 + 10;
        labels.add(new Label(Component.translatable("minetv.options.audio_language"), x0, y - 10));
        audioLang = new EditBox(font, x0, y, colW, 20, Component.translatable("minetv.options.audio_language"));
        audioLang.setValue(edit.preferredAudioLanguage);
        audioLang.setTooltip(Tooltip.create(Component.translatable("minetv.options.audio_language.tooltip")));
        addRenderableWidget(audioLang);
        labels.add(new Label(Component.translatable("minetv.options.subtitle_language"), x1, y - 10));
        subtitleLang = new EditBox(font, x1, y, colW, 20, Component.translatable("minetv.options.subtitle_language"));
        subtitleLang.setValue(edit.preferredSubtitleLanguage);
        subtitleLang.setTooltip(Tooltip.create(Component.translatable("minetv.options.subtitle_language.tooltip")));
        addRenderableWidget(subtitleLang);
        y += 24;
        addRenderableWidget(CycleButton.onOffBuilder(edit.hardwareDecoding)
                .withTooltip(v -> Tooltip.create(Component.translatable("minetv.options.hardware.tooltip")))
                .create(x0, y, colW, 20, Component.translatable("minetv.options.hardware"),
                        (b, v) -> edit.hardwareDecoding = v));
        addRenderableWidget(new IntSlider(x1, y, colW, 0, 100, 5, edit.volume,
                v -> Component.translatable("minetv.options.volume", v), v -> edit.volume = v));
        y += 24;
        addRenderableWidget(new IntSlider(x0, y, colW, ClientConfig.MIN_RENDER_DISTANCE, ClientConfig.MAX_RENDER_DISTANCE, 8,
                edit.maxRenderDistance, v -> Component.translatable("minetv.options.render_distance", v),
                v -> edit.maxRenderDistance = v));
        addRenderableWidget(new IntSlider(x1, y, colW, 1, ClientConfig.MAX_ACTIVE_SCREENS, 1, edit.maxActiveScreens,
                v -> Component.translatable("minetv.options.active_screens", v), v -> edit.maxActiveScreens = v));
        y += 24;
        IntSlider latency = new IntSlider(x0, y, colW * 2 + 8, ClientConfig.MIN_LIVE_LATENCY_MS / 1000,
                ClientConfig.MAX_LIVE_LATENCY_MS / 1000, 1, edit.liveLatencyTarget / 1000,
                v -> Component.translatable("minetv.options.live_latency", v), v -> edit.liveLatencyTarget = v * 1000);
        latency.setTooltip(Tooltip.create(Component.translatable("minetv.options.live_latency.tooltip")));
        addRenderableWidget(latency);
        y += 24;
        IntSlider keepMb = new IntSlider(x0, y, colW, 0, ClientConfig.MAX_VIDEO_RESUME_KEEP_MB, 8,
                edit.videoResumeKeepMb, v -> Component.translatable("minetv.options.resume_keep_mb", v),
                v -> edit.videoResumeKeepMb = v);
        keepMb.setTooltip(Tooltip.create(Component.translatable("minetv.options.resume_keep.tooltip")));
        addRenderableWidget(keepMb);
        IntSlider keepSec = new IntSlider(x1, y, colW, 0, ClientConfig.MAX_VIDEO_RESUME_KEEP_SECONDS, 1,
                edit.videoResumeKeepSeconds, v -> Component.translatable("minetv.options.resume_keep_seconds", v),
                v -> edit.videoResumeKeepSeconds = v);
        keepSec.setTooltip(Tooltip.create(Component.translatable("minetv.options.resume_keep.tooltip")));
        addRenderableWidget(keepSec);
        y += 24 + 10;
        labels.add(new Label(Component.translatable("minetv.options.ffmpeg_path"), x0, y - 10));
        EditBox path = new EditBox(font, x0, y, colW * 2 + 8, 20, Component.translatable("minetv.options.ffmpeg_path"));
        path.setMaxLength(1024);
        path.setValue(edit.ffmpegLibraryPath);
        path.setHint(Component.translatable("minetv.options.ffmpeg_path.hint"));
        path.setTooltip(Tooltip.create(Component.translatable("minetv.options.ffmpeg_path.tooltip")));
        path.setResponder(v -> edit.ffmpegLibraryPath = v);
        addRenderableWidget(path);
        addRenderableWidget(Button.builder(CommonComponents.GUI_DONE, b -> save())
                .bounds(width / 2 - 154, height - 22, 150, 20).build());
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose())
                .bounds(width / 2 + 4, height - 22, 150, 20).build());
    }

    private void save() {
        String a = audioLang == null ? edit.preferredAudioLanguage : audioLang.getValue().strip().toLowerCase(Locale.ROOT);
        String s = subtitleLang == null ? edit.preferredSubtitleLanguage
                : subtitleLang.getValue().strip().toLowerCase(Locale.ROOT);
        if (!ClientConfig.validLanguage(a, "default")) {
            error = Component.translatable("minetv.options.bad_language", a);
            return;
        }
        if (!ClientConfig.validLanguage(s, "off")) {
            error = Component.translatable("minetv.options.bad_language", s);
            return;
        }
        edit.preferredAudioLanguage = a;
        edit.preferredSubtitleLanguage = s;
        MineTvSettings.setConfig(edit);
        onClose();
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(parent);
    }

    @Override
    public void extractRenderState(GuiGraphicsExtractor g, int mouseX, int mouseY, float a) {
        super.extractRenderState(g, mouseX, mouseY, a);
        g.centeredText(font, title, width / 2, 12, 0xFFFFFFFF);
        for (Label l : labels) {
            g.text(font, l.text(), l.x(), l.y(), LABEL);
        }
        if (!error.getString().isEmpty()) {
            g.centeredText(font, error, width / 2, 23, ERROR);
        }
    }

    /** An integer slider with a step. */
    private static final class IntSlider extends AbstractSliderButton {
        private final int min;
        private final int max;
        private final int step;
        private final IntFunction<Component> label;
        private final IntConsumer apply;

        IntSlider(int x, int y, int w, int min, int max, int step, int initial, IntFunction<Component> label,
                  IntConsumer apply) {
            super(x, y, w, 20, Component.empty(), (double) (Math.clamp(initial, min, max) - min) / (max - min));
            this.min = min;
            this.max = max;
            this.step = step;
            this.label = label;
            this.apply = apply;
            updateMessage();
        }

        private int current() {
            int v = (int) Math.round(min + value * (max - min));
            return Math.clamp(Math.round((float) v / step) * step, min, max);
        }

        @Override
        protected void updateMessage() {
            setMessage(label.apply(current()));
        }

        @Override
        protected void applyValue() {
            apply.accept(current());
        }
    }
}
