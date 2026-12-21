package org.chubur.mineTV.platform.fabric.server;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.mojang.brigadier.tree.LiteralCommandNode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.function.Supplier;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.Vec3;
import org.chubur.mineTV.protocol.Protocol;
import org.chubur.mineTV.protocol.data.PlaybackState;
import org.chubur.mineTV.protocol.data.QueueItem;
import org.chubur.mineTV.protocol.packet.S2CPacket;
import org.chubur.mineTV.protocol.type.AudioMode;
import org.chubur.mineTV.protocol.type.ClientSettingKey;
import org.chubur.mineTV.protocol.type.Facing;
import org.chubur.mineTV.protocol.type.FitMode;
import org.chubur.mineTV.protocol.type.LoopMode;
import org.chubur.mineTV.protocol.type.PlaybackMode;
import org.chubur.mineTV.server.command.CommandFlags;
import org.chubur.mineTV.server.command.ConfirmationManager;
import org.chubur.mineTV.server.command.SettingValues;
import org.chubur.mineTV.server.command.TimeParser;
import org.chubur.mineTV.server.config.ServerConfig;
import org.chubur.mineTV.server.core.Actor;
import org.chubur.mineTV.server.core.LimitResolver;
import org.chubur.mineTV.server.core.MineTVCore;
import org.chubur.mineTV.server.core.OpResult;
import org.chubur.mineTV.server.core.ReasonKeys;
import org.chubur.mineTV.server.permission.Nodes;
import org.chubur.mineTV.server.playback.PlaybackEngine;
import org.chubur.mineTV.server.screen.Cuboid;
import org.chubur.mineTV.server.screen.FacingResolver;
import org.chubur.mineTV.server.screen.Screen;
import org.chubur.mineTV.server.screen.ScreenService;
import org.chubur.mineTV.server.selection.Selection;
import org.chubur.mineTV.server.selection.SelectionValidator;
import org.chubur.mineTV.server.session.PlayerSession;
import org.chubur.mineTV.server.source.YouTubeLinks;

/**
 * {@code /minetv} ({@code /mtv}) on vanilla Brigadier: a line-by-line port of the plugin's
 * {@code MineTVCommand} with the same syntax, permissions, suggestions and messages. Every command that acts
 * on a screen accepts {@code --screen <id|name>}; without it the screen the player looks at (ray-cast up to
 * 64 blocks) is used. Queue indexes are 1-based. Non-player sources act as the console, which has every
 * permission when it has op level 2 (console, RCON, command blocks, functions).
 */
public final class MtvCommand {

    /** Ray-cast distance for "the screen the player is looking at". */
    public static final double LOOK_DISTANCE = 64;

    private static final List<String> QUALITIES = List.of("auto", "2160p", "1440p", "1080p", "720p", "480p", "360p",
            "240p", "144p");
    private static final List<String> LANGS = List.of("en", "ru", "uk", "de", "fr", "es", "it", "pt", "pl", "ja",
            "ko", "zh");

    /** Action on a resolved screen. */
    @FunctionalInterface
    private interface ScreenAction {
        void run(CommandContext<CommandSourceStack> ctx, CommandSourceStack sender, Actor actor, Screen screen);
    }

    private MtvCommand() {
    }

    private static ServerRuntime rt() {
        ServerRuntime r = ServerBootstrap.runtime();
        if (r == null) {
            throw new IllegalStateException("MineTV is not running");
        }
        return r;
    }

    private static MineTVCore core() {
        return rt().core();
    }

    /** @return the messages in the language of the source's player (the configured one for the console) */
    private static Messages msg(CommandSourceStack source) {
        return rt().messages().of(source);
    }

    /** @return the messages in the player's client language */
    private static Messages msg(ServerPlayer player) {
        return rt().messages().of(player);
    }

    /** Registers {@code /minetv} and the alias {@code /mtv}. */
    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        LiteralCommandNode<CommandSourceStack> node = dispatcher.register(build());
        dispatcher.register(Commands.literal("mtv").requires(node.getRequirement())
                .executes(MtvCommand::help).redirect(node));
    }

    // ================================================================== tree

    private static LiteralArgumentBuilder<CommandSourceStack> build() {
        LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("minetv")
                .requires(perm(Nodes.USE).or(perm(Nodes.CREATE)).or(perm(Nodes.ADMIN)).or(perm(Nodes.RELOAD)))
                .executes(MtvCommand::help);
        root.then(Commands.literal("help").executes(MtvCommand::help));

        root.then(Commands.literal("wand").requires(perm(Nodes.CREATE)).executes(MtvCommand::wand)
                .then(Commands.literal("clear").executes(MtvCommand::wandClear)));
        root.then(Commands.literal("deselect").requires(perm(Nodes.CREATE)).executes(MtvCommand::wandClear));
        root.then(Commands.literal("create").requires(perm(Nodes.CREATE))
                .executes(ctx -> create(ctx, null))
                .then(Commands.argument("name", StringArgumentType.greedyString())
                        .executes(ctx -> create(ctx, StringArgumentType.getString(ctx, "name")))));
        root.then(screenCommand("delete", Nodes.USE, MtvCommand::delete));
        root.then(Commands.literal("confirm").executes(MtvCommand::confirm));
        root.then(Commands.literal("list").requires(perm(Nodes.USE))
                .executes(ctx -> list(ctx, null))
                .then(Commands.argument("player", StringArgumentType.word()).suggests(MtvCommand::suggestPlayers)
                        .executes(ctx -> list(ctx, StringArgumentType.getString(ctx, "player")))));
        root.then(screenCommand("info", Nodes.USE, MtvCommand::info));
        root.then(greedyScreenCommand("rename", "name", Nodes.USE, (ctx, s, a, screen, text) ->
                result(s, core().screens().rename(a, screen, text), "cmd.renamed", Messages.text("name", text))));
        root.then(screenCommand("flip", Nodes.USE, (ctx, s, a, screen) ->
                result(s, core().screens().flip(a, screen), "cmd.flipped",
                        Messages.text("facing", msg(s).value("facing", screen.facing())))));
        root.then(screenCommand("rotate", Nodes.USE, (ctx, s, a, screen) ->
                rotated(s, screen, core().screens().rotateClockwise(a, screen)))
                .then(Commands.argument("degrees", IntegerArgumentType.integer())
                        .suggests((c, b) -> suggest(b, List.of("0", "90", "180", "270")))
                        .executes(ctx -> withScreen(ctx, null, MtvCommand::rotate))
                        .then(screenFlag(MtvCommand::rotate))));
        root.then(screenCommand("lock", Nodes.USE, (ctx, s, a, screen) ->
                result(s, core().screens().setLocked(a, screen, true), "cmd.locked")));
        root.then(screenCommand("unlock", Nodes.USE, (ctx, s, a, screen) ->
                result(s, core().screens().setLocked(a, screen, false), "cmd.unlocked")));
        root.then(playerScreenCommand("trust", true));
        root.then(playerScreenCommand("untrust", false));

        root.then(greedyScreenCommand("url", "url", Nodes.USE, (ctx, s, a, screen, url) ->
                addUrl(s, a, screen, url, true)));
        root.then(queueCommand());

        root.then(screenCommand("play", Nodes.USE, (ctx, s, a, screen) -> timeline(s, a, screen,
                ClientSettingKey.LOCAL_PLAY, "", () -> core().engine().play(a, screen), "cmd.played", false)));
        root.then(screenCommand("pause", Nodes.USE, (ctx, s, a, screen) -> timeline(s, a, screen,
                ClientSettingKey.LOCAL_PAUSE, "", () -> core().engine().pause(a, screen), "cmd.paused", true)));
        root.then(screenCommand("next", Nodes.USE, (ctx, s, a, screen) ->
                result(s, core().engine().next(a, screen), "cmd.next")));
        // PROTOCOL.md §11.3: PREV restarts the item; in LOCAL that is the sender's own playback.
        root.then(screenCommand("prev", Nodes.USE, (ctx, s, a, screen) ->
                timeline(s, a, screen, ClientSettingKey.LOCAL_SEEK, "0",
                        () -> core().engine().prev(a, screen), "cmd.prev", false)));
        root.then(greedyScreenCommand("seek", "time", Nodes.USE, MtvCommand::seek));
        root.then(argScreenCommand("speed", Commands.argument("speed",
                FloatArgumentType.floatArg(Protocol.MIN_SPEED, Protocol.MAX_SPEED)).suggests((c, b) ->
                suggest(b, List.of("0.25", "0.5", "0.75", "1", "1.25", "1.5", "2"))), Nodes.USE,
                (ctx, s, a, screen) -> {
                    float speed = FloatArgumentType.getFloat(ctx, "speed");
                    timeline(s, a, screen, ClientSettingKey.LOCAL_SPEED, Float.toString(speed),
                            () -> core().engine().setSpeed(a, screen, speed), "cmd.speed", true,
                            Messages.text("speed", speed));
                }));

        root.then(enumCommand("mode", PlaybackMode.class, (ctx, s, a, screen, v) ->
                result(s, core().engine().setMode(a, screen, v, -1), "cmd.mode", Messages.text("value", lower(v)))));
        root.then(enumCommand("loop", LoopMode.class, (ctx, s, a, screen, v) ->
                result(s, core().screens().setLoop(a, screen, v), "cmd.loop", Messages.text("value", lower(v)))));
        root.then(toggleCommand("shuffle", (s, a, screen, v) -> result(s,
                core().screens().setShuffle(a, screen, v), v ? "cmd.shuffle-on" : "cmd.shuffle-off")));
        root.then(toggleCommand("autoplay", (s, a, screen, v) -> result(s,
                core().screens().setAutoplay(a, screen, v), v ? "cmd.autoplay-on" : "cmd.autoplay-off")));
        root.then(enumCommand("audio", AudioMode.class, (ctx, s, a, screen, v) ->
                result(s, core().screens().setAudioMode(a, screen, v), "cmd.audio",
                        Messages.text("value", lower(v)))));
        root.then(argScreenCommand("radius", Commands.argument("blocks", FloatArgumentType.floatArg(0.5f, 4096f)),
                Nodes.USE, (ctx, s, a, screen) -> {
                    float r = FloatArgumentType.getFloat(ctx, "blocks");
                    result(s, core().screens().setRadius(a, screen, r), "cmd.radius", Messages.text("value", r),
                            Messages.text("max", core().config().maxRadius()));
                }));
        root.then(enumCommand("fit", FitMode.class, (ctx, s, a, screen, v) ->
                result(s, core().screens().setFit(a, screen, v), "cmd.fit", Messages.text("value", lower(v)))));

        root.then(clientSettingCommand("volume", Commands.argument("value", IntegerArgumentType.integer(0, 200)),
                ClientSettingKey.VOLUME, ctx -> String.valueOf(IntegerArgumentType.getInteger(ctx, "value"))));
        root.then(clientSettingCommand("quality", Commands.argument("value", StringArgumentType.word())
                        .suggests((c, b) -> suggest(b, QUALITIES)), ClientSettingKey.QUALITY,
                ctx -> SettingValues.quality(StringArgumentType.getString(ctx, "value"))));
        root.then(clientSettingCommand("subtitles", Commands.argument("value", StringArgumentType.word())
                        .suggests((c, b) -> suggest(b, concat("off", LANGS))), ClientSettingKey.SUBTITLES,
                ctx -> SettingValues.language(StringArgumentType.getString(ctx, "value"), "off")));
        root.then(clientSettingCommand("audiotrack", Commands.argument("value", StringArgumentType.word())
                        .suggests((c, b) -> suggest(b, concat("default", LANGS))), ClientSettingKey.AUDIO_TRACK,
                ctx -> SettingValues.language(StringArgumentType.getString(ctx, "value"), "default")));

        root.then(Commands.literal("reload").requires(perm(Nodes.RELOAD)).executes(ctx -> {
            rt().reload();
            ctx.getSource().sendSystemMessage(msg(ctx.getSource()).get("cmd.reloaded"));
            return Command.SINGLE_SUCCESS;
        }));
        return root;
    }

    /**
     * Permission predicate: players through {@link FabricPermissions}; other sources (console, RCON,
     * command blocks) have every node with op level 2, as Bukkit's console has every permission.
     */
    private static Predicate<CommandSourceStack> perm(String node) {
        return src -> {
            ServerRuntime r = ServerBootstrap.runtime();
            if (r == null) {
                return false;
            }
            ServerPlayer player = src.getPlayer();
            if (player != null) {
                return r.permissions().has(player, node);
            }
            return src.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
        };
    }

    private static List<String> concat(String first, List<String> rest) {
        List<String> list = new ArrayList<>(rest.size() + 1);
        list.add(first);
        list.addAll(rest);
        return list;
    }

    private static String lower(Enum<?> e) {
        return e.name().toLowerCase(Locale.ROOT);
    }

    // ================================================================== builders

    /** {@code <name> [--screen <id|name>]}. */
    private static LiteralArgumentBuilder<CommandSourceStack> screenCommand(String name, String node,
                                                                            ScreenAction action) {
        return Commands.literal(name).requires(perm(node))
                .executes(ctx -> withScreen(ctx, null, action))
                .then(screenFlag(action));
    }

    /** {@code <name> <arg> [--screen <id|name>]}. */
    private static LiteralArgumentBuilder<CommandSourceStack> argScreenCommand(String name,
            ArgumentBuilder<CommandSourceStack, ?> argument, String node, ScreenAction action) {
        return Commands.literal(name).requires(perm(node))
                .then(argument.executes(ctx -> withScreen(ctx, null, action)).then(screenFlag(action)));
    }

    private static ArgumentBuilder<CommandSourceStack, ?> screenFlag(ScreenAction action) {
        return Commands.literal(CommandFlags.SCREEN)
                .then(Commands.argument("screen", StringArgumentType.string()).suggests(MtvCommand::suggestScreens)
                        .executes(ctx -> withScreen(ctx, StringArgumentType.getString(ctx, "screen"), action)));
    }

    @FunctionalInterface
    private interface GreedyAction {
        void run(CommandContext<CommandSourceStack> ctx, CommandSourceStack sender, Actor actor, Screen screen,
                 String text);
    }

    /** {@code <name> <text...> [--screen <id|name>]} where the text may contain any character. */
    private static LiteralArgumentBuilder<CommandSourceStack> greedyScreenCommand(String name, String argName,
                                                                                String node, GreedyAction action) {
        return Commands.literal(name).requires(perm(node))
                .then(Commands.argument(argName, StringArgumentType.greedyString())
                        .suggests(MtvCommand::suggestGreedyFlag)
                        .executes(ctx -> {
                            CommandFlags.Parsed parsed = CommandFlags.parse(StringArgumentType.getString(ctx,
                                    argName));
                            if (parsed.main().isEmpty()) {
                                ctx.getSource().sendSystemMessage(msg(ctx.getSource()).get("cmd.missing-argument"));
                                return 0;
                            }
                            return withScreen(ctx, parsed.screen(),
                                    (c, s, a, screen) -> action.run(c, s, a, screen, parsed.main()));
                        }));
    }

    @FunctionalInterface
    private interface EnumAction<E extends Enum<E>> {
        void run(CommandContext<CommandSourceStack> ctx, CommandSourceStack sender, Actor actor, Screen screen,
                 E value);
    }

    private static <E extends Enum<E>> LiteralArgumentBuilder<CommandSourceStack> enumCommand(String name,
            Class<E> type, EnumAction<E> action) {
        List<String> values = Arrays.stream(type.getEnumConstants()).map(MtvCommand::lower).toList();
        return argScreenCommand(name, Commands.argument("value", StringArgumentType.word())
                .suggests((c, b) -> suggest(b, values)), Nodes.USE, (ctx, s, a, screen) -> {
                    String raw = StringArgumentType.getString(ctx, "value");
                    E value;
                    try {
                        value = Enum.valueOf(type, raw.toUpperCase(Locale.ROOT));
                    } catch (IllegalArgumentException e) {
                        s.sendSystemMessage(msg(s).get("cmd.invalid-choice", Messages.text("value", raw),
                                Messages.text("choices", String.join(", ", values))));
                        return;
                    }
                    action.run(ctx, s, a, screen, value);
                });
    }

    @FunctionalInterface
    private interface ToggleAction {
        void run(CommandSourceStack sender, Actor actor, Screen screen, boolean value);
    }

    private static LiteralArgumentBuilder<CommandSourceStack> toggleCommand(String name, ToggleAction action) {
        return argScreenCommand(name, Commands.argument("value", StringArgumentType.word())
                .suggests((c, b) -> suggest(b, List.of("on", "off"))), Nodes.USE, (ctx, s, a, screen) -> {
                    String raw = StringArgumentType.getString(ctx, "value").toLowerCase(Locale.ROOT);
                    Boolean value = switch (raw) {
                        case "on", "true", "yes" -> Boolean.TRUE;
                        case "off", "false", "no" -> Boolean.FALSE;
                        default -> null;
                    };
                    if (value == null) {
                        s.sendSystemMessage(msg(s).get("cmd.invalid-choice", Messages.text("value", raw),
                                Messages.text("choices", "on, off")));
                        return;
                    }
                    action.run(s, a, screen, value);
                });
    }

    private static LiteralArgumentBuilder<CommandSourceStack> playerScreenCommand(String name, boolean trust) {
        return argScreenCommand(name, Commands.argument("player", StringArgumentType.word())
                .suggests(MtvCommand::suggestPlayers), Nodes.USE, (ctx, s, a, screen) -> {
                    String target = StringArgumentType.getString(ctx, "player");
                    rt().lookupPlayer(target, found -> {
                        if (found.isEmpty()) {
                            s.sendSystemMessage(msg(s).get("cmd.unknown-player", Messages.text("player", target)));
                            return;
                        }
                        UUID id = found.get().id();
                        OpResult r = trust ? core().screens().trust(a, screen, id)
                                : core().screens().untrust(a, screen, id);
                        result(s, r, trust ? "cmd.trusted" : "cmd.untrusted",
                                Messages.text("player", found.get().name()), Messages.text("name", screen.name()));
                    });
                });
    }

    @FunctionalInterface
    private interface ValueExtractor {
        String get(CommandContext<CommandSourceStack> ctx);
    }

    /** Per-player settings: sent as {@code ClientSetting}; only meaningful for mod players. */
    private static LiteralArgumentBuilder<CommandSourceStack> clientSettingCommand(String name,
            ArgumentBuilder<CommandSourceStack, ?> argument, ClientSettingKey key, ValueExtractor value) {
        return Commands.literal(name).requires(perm(Nodes.USE))
                .then(argument.executes(ctx -> clientSetting(ctx, key, value.get(ctx), null))
                        .then(Commands.literal(CommandFlags.SCREEN)
                                .then(Commands.argument("screen", StringArgumentType.string())
                                        .suggests(MtvCommand::suggestScreens)
                                        .executes(ctx -> clientSetting(ctx, key, value.get(ctx),
                                                StringArgumentType.getString(ctx, "screen"))))));
    }

    private static LiteralArgumentBuilder<CommandSourceStack> queueCommand() {
        return Commands.literal("queue").requires(perm(Nodes.USE))
                .then(greedyScreenCommand("add", "url", Nodes.USE, (ctx, s, a, screen, url) ->
                        addUrl(s, a, screen, url, false)))
                .then(argScreenCommand("remove", Commands.argument("index", IntegerArgumentType.integer(1)),
                        Nodes.USE, (ctx, s, a, screen) -> {
                            int index = IntegerArgumentType.getInteger(ctx, "index") - 1;
                            List<QueueItem> q = screen.queue();
                            if (index >= q.size()) {
                                fail(s, ReasonKeys.INVALID_INDEX);
                                return;
                            }
                            result(s, core().engine().remove(a, screen, q.get(index).itemId()),
                                    "cmd.queue-removed", Messages.text("index", index + 1));
                        }))
                .then(Commands.literal("move").then(Commands.argument("from", IntegerArgumentType.integer(1))
                        .then(argOnly(Commands.argument("to", IntegerArgumentType.integer(1)),
                                (ctx, s, a, screen) -> {
                                    int from = IntegerArgumentType.getInteger(ctx, "from") - 1;
                                    int to = IntegerArgumentType.getInteger(ctx, "to") - 1;
                                    List<QueueItem> q = screen.queue();
                                    if (from >= q.size()) {
                                        fail(s, ReasonKeys.INVALID_INDEX);
                                        return;
                                    }
                                    result(s, core().engine().move(a, screen, q.get(from).itemId(), to),
                                            "cmd.queue-moved", Messages.text("from", from + 1),
                                            Messages.text("to", to + 1));
                                }))))
                .then(screenCommand("clear", Nodes.USE, (ctx, s, a, screen) ->
                        result(s, core().engine().clear(a, screen), "cmd.queue-cleared")))
                .then(screenCommand("list", Nodes.USE, (ctx, s, a, screen) -> queueList(s, screen)))
                .then(argScreenCommand("jump", Commands.argument("index", IntegerArgumentType.integer(1)), Nodes.USE,
                        (ctx, s, a, screen) -> {
                            int index = IntegerArgumentType.getInteger(ctx, "index");
                            result(s, core().engine().jump(a, screen, index - 1), "cmd.jumped",
                                    Messages.text("index", index));
                        }));
    }

    /** An argument node that executes the action, with an optional {@code --screen}. */
    private static ArgumentBuilder<CommandSourceStack, ?> argOnly(ArgumentBuilder<CommandSourceStack, ?> argument,
                                                                 ScreenAction action) {
        return argument.executes(ctx -> withScreen(ctx, null, action)).then(screenFlag(action));
    }

    // ================================================================== resolution

    private static Actor actor(CommandSourceStack sender) {
        ServerPlayer p = sender.getPlayer();
        return p != null ? ServerRuntime.actor(p) : Actor.CONSOLE;
    }

    private static int withScreen(CommandContext<CommandSourceStack> ctx, String screenArg, ScreenAction action) {
        CommandSourceStack sender = ctx.getSource();
        if (!core().isReady()) {
            fail(sender, ReasonKeys.NOT_READY);
            return 0;
        }
        Screen screen = resolveScreen(sender, screenArg);
        if (screen == null) {
            return 0;
        }
        action.run(ctx, sender, actor(sender), screen);
        return Command.SINGLE_SUCCESS;
    }

    /** Resolves {@code --screen} or the screen the player is looking at; messages the sender on failure. */
    private static Screen resolveScreen(CommandSourceStack sender, String arg) {
        if (arg != null) {
            Screen s = core().registry().resolve(arg);
            if (s == null) {
                sender.sendSystemMessage(msg(sender).get("cmd.screen-not-found", Messages.text("screen", arg)));
            }
            return s;
        }
        ServerPlayer player = sender.getPlayer();
        if (player == null) {
            sender.sendSystemMessage(msg(sender).get("cmd.specify-screen"));
            return null;
        }
        Vec3 eye = player.getEyePosition();
        Vec3 dir = player.getLookAngle();
        Screen s = core().registry().rayCast(ServerRuntime.worldKey(player.level()), eye.x, eye.y, eye.z,
                dir.x, dir.y, dir.z, LOOK_DISTANCE);
        if (s == null) {
            sender.sendSystemMessage(msg(sender).get("cmd.not-looking"));
        }
        return s;
    }

    // ================================================================== output helpers

    private static void fail(CommandSourceStack sender, String reasonKey) {
        ServerConfig c = core().config();
        sender.sendSystemMessage(msg(sender).reason(reasonKey, Messages.text("max_width", c.maxWidth()),
                Messages.text("max_height", c.maxHeight()), Messages.text("max", c.playlistImportLimit())));
    }

    private static void result(CommandSourceStack sender, OpResult r, String successKey,
                               MiniText.Placeholder... placeholders) {
        if (r.success()) {
            sender.sendSystemMessage(msg(sender).get(successKey, placeholders));
        }
        if (!r.reason().isEmpty()) {
            fail(sender, r.reason());
        }
    }

    private static CompletableFuture<Suggestions> suggest(SuggestionsBuilder builder, Collection<String> values) {
        String remaining = builder.getRemainingLowerCase();
        for (String v : values) {
            if (v.toLowerCase(Locale.ROOT).startsWith(remaining)) {
                builder.suggest(v);
            }
        }
        return builder.buildFuture();
    }

    private static CompletableFuture<Suggestions> suggestScreens(CommandContext<CommandSourceStack> ctx,
                                                                 SuggestionsBuilder builder) {
        ServerRuntime r = ServerBootstrap.runtime();
        if (r == null) {
            return builder.buildFuture();
        }
        List<String> names = new ArrayList<>();
        for (Screen s : r.core().registry().all()) {
            String name = s.name();
            names.add(name.matches("[0-9A-Za-z_\\-.+]+") ? name : "\"" + name.replace("\"", "") + "\"");
        }
        return suggest(builder, names);
    }

    private static CompletableFuture<Suggestions> suggestPlayers(CommandContext<CommandSourceStack> ctx,
                                                                 SuggestionsBuilder builder) {
        return suggest(builder, List.of(ctx.getSource().getServer().getPlayerNames()));
    }

    /** Suggests {@code --screen} and screen names inside greedy arguments. */
    private static CompletableFuture<Suggestions> suggestGreedyFlag(CommandContext<CommandSourceStack> ctx,
                                                                    SuggestionsBuilder builder) {
        String input = builder.getRemaining();
        String marker = " " + CommandFlags.SCREEN + " ";
        int idx = input.lastIndexOf(marker);
        if (idx >= 0) {
            SuggestionsBuilder sub = builder.createOffset(builder.getStart() + idx + marker.length());
            return suggestScreens(ctx, sub);
        }
        if (!input.isEmpty() && input.endsWith(" ")) {
            SuggestionsBuilder sub = builder.createOffset(builder.getStart() + input.length());
            sub.suggest(CommandFlags.SCREEN);
            return sub.buildFuture();
        }
        return builder.buildFuture();
    }

    // ================================================================== commands

    private static int help(CommandContext<CommandSourceStack> ctx) {
        ctx.getSource().sendSystemMessage(msg(ctx.getSource()).get("cmd.help"));
        return Command.SINGLE_SUCCESS;
    }

    private static int wand(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            ctx.getSource().sendSystemMessage(msg(ctx.getSource()).get("cmd.players-only"));
            return 0;
        }
        ItemStack stack = rt().wand().create(player);
        player.getInventory().add(stack);
        if (!stack.isEmpty()) {
            player.drop(stack, false, false);
        }
        player.sendSystemMessage(msg(player).get("cmd.wand-given"));
        return Command.SINGLE_SUCCESS;
    }

    private static int wandClear(CommandContext<CommandSourceStack> ctx) {
        ServerPlayer player = ctx.getSource().getPlayer();
        if (player == null) {
            ctx.getSource().sendSystemMessage(msg(ctx.getSource()).get("cmd.players-only"));
            return 0;
        }
        rt().clearSelection(player);
        player.sendSystemMessage(msg(player).get("selection.cleared"));
        return Command.SINGLE_SUCCESS;
    }

    private static int create(CommandContext<CommandSourceStack> ctx, String name) {
        CommandSourceStack src = ctx.getSource();
        ServerPlayer player = src.getPlayer();
        if (player == null) {
            src.sendSystemMessage(msg(src).get("cmd.players-only"));
            return 0;
        }
        if (!core().isReady()) {
            fail(src, ReasonKeys.NOT_READY);
            return 0;
        }
        String finalName = name == null ? null : name.trim();
        if (finalName != null && (finalName.isEmpty() || finalName.length() > Protocol.MAX_NAME)) {
            fail(src, ReasonKeys.INVALID_NAME);
            return 0;
        }
        Selection sel = rt().selections().get(player.getUUID());
        ServerConfig config = core().config();
        String problem = SelectionValidator.check(sel.world1(), sel.pos1(), sel.world2(), sel.pos2(), config,
                core().registry());
        if (!problem.isEmpty()) {
            fail(src, problem);
            return 0;
        }
        Actor actor = ServerRuntime.actor(player);
        ScreenService screens = core().screens();
        if (screens.atLimit(actor)) {
            int limit = screens.limitOf(actor);
            player.sendSystemMessage(msg(player).get("reasons.selection.limit_reached",
                    Messages.text("limit", limit == LimitResolver.UNLIMITED ? "∞" : String.valueOf(limit))));
            return 0;
        }
        ServerLevel level = rt().level(sel.world1());
        if (level == null) {
            fail(src, ReasonKeys.SEL_NOT_LOADED);
            return 0;
        }
        Cuboid box = Cuboid.of(sel.pos1().x(), sel.pos1().y(), sel.pos1().z(), sel.pos2().x(), sel.pos2().y(),
                sel.pos2().z());
        Vec3 eye = player.getEyePosition();
        Facing facing = FacingResolver.resolve(box, eye.x, eye.y, eye.z);
        return createIn(player, actor, finalName, level, box, facing) ? Command.SINGLE_SUCCESS : 0;
    }

    private static boolean createIn(ServerPlayer player, Actor actor, String name, ServerLevel level, Cuboid box,
                                    Facing facing) {
        for (int cx = box.minChunkX(); cx <= box.maxChunkX(); cx++) {
            for (int cz = box.minChunkZ(); cz <= box.maxChunkZ(); cz++) {
                if (!level.hasChunk(cx, cz)) {
                    player.sendSystemMessage(msg(player).reason(ReasonKeys.SEL_NOT_LOADED));
                    return false;
                }
            }
        }
        var materials = core().config().screenMaterials();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int x = box.minX(); x <= box.maxX(); x++) {
            for (int y = box.minY(); y <= box.maxY(); y++) {
                for (int z = box.minZ(); z <= box.maxZ(); z++) {
                    String id = BuiltInRegistries.BLOCK.getKey(level.getBlockState(pos.set(x, y, z)).getBlock())
                            .toString();
                    if (!materials.contains(id)) {
                        player.sendSystemMessage(msg(player).reason(ReasonKeys.SEL_WRONG_BLOCK, Messages.text("x", x),
                                Messages.text("y", y), Messages.text("z", z), Messages.text("block", id)));
                        return false;
                    }
                }
            }
        }
        String world = ServerRuntime.worldKey(level);
        int rotation = FacingResolver.defaultRotation(facing, player.getYRot());
        ScreenService.CreateResult result = core().screens().create(actor, name, world, box, facing, rotation);
        if (!result.result().success()) {
            player.sendSystemMessage(msg(player).reason(result.result().reason(),
                    Messages.text("limit", core().screens().limitOf(actor))));
            return false;
        }
        Screen screen = result.screen();
        rt().clearSelection(player);
        int[] size = FacingResolver.pictureSize(box, facing);
        rt().logger().info(ServerRuntime.name(player) + " created screen " + screen.name() + " (" + screen.id()
                + ") " + size[0] + "x" + size[1] + " in " + screen.world());
        player.sendSystemMessage(msg(player).get("cmd.created", Messages.text("name", screen.name()),
                Messages.text("width", size[0]), Messages.text("height", size[1]),
                Messages.text("facing", msg(player).value("facing", facing))));
        return true;
    }

    private static void delete(CommandContext<CommandSourceStack> ctx, CommandSourceStack sender, Actor actor,
                               Screen screen) {
        if (!core().permissions().isAdmin(actor) && !screen.owner().equals(actor.uuid())) {
            fail(sender, ReasonKeys.NO_PERMISSION);
            return;
        }
        rt().confirmations().request(actor.uuid(), screen.id());
        sender.sendSystemMessage(msg(sender).get("cmd.delete-confirm", Messages.text("name", screen.name()),
                Messages.text("seconds", ConfirmationManager.TIMEOUT_MS / 1000)));
    }

    private static int confirm(CommandContext<CommandSourceStack> ctx) {
        CommandSourceStack sender = ctx.getSource();
        Actor actor = actor(sender);
        UUID id = rt().confirmations().consume(actor.uuid());
        Screen screen = id == null ? null : core().registry().get(id);
        if (screen == null) {
            sender.sendSystemMessage(msg(sender).get("cmd.nothing-to-confirm"));
            return 0;
        }
        OpResult r = core().screens().delete(actor, screen);
        if (r.success()) {
            rt().logger().info(actor.name() + " deleted screen " + screen.name() + " (" + screen.id() + ")");
            if (!screen.owner().equals(actor.uuid())) {
                rt().notifyOwner(screen, actor);
            }
        }
        result(sender, r, "cmd.deleted", Messages.text("name", screen.name()));
        return Command.SINGLE_SUCCESS;
    }

    private static int list(CommandContext<CommandSourceStack> ctx, String playerName) {
        CommandSourceStack sender = ctx.getSource();
        ServerPlayer self = sender.getPlayer();
        if (playerName == null && self != null) {
            sendList(sender, core().registry().ownedBy(self.getUUID()), ServerRuntime.name(self));
        } else if (playerName == null) {
            sendList(sender, new ArrayList<>(core().registry().all()), "*");
        } else {
            rt().lookupPlayer(playerName, found -> {
                if (found.isEmpty()) {
                    sender.sendSystemMessage(msg(sender).get("cmd.unknown-player", Messages.text("player", playerName)));
                    return;
                }
                sendList(sender, core().registry().ownedBy(found.get().id()), found.get().name());
            });
        }
        return Command.SINGLE_SUCCESS;
    }

    private static void sendList(CommandSourceStack sender, List<Screen> screens, String owner) {
        List<Screen> sorted = new ArrayList<>(screens);
        sorted.sort(Comparator.comparing(Screen::name, String.CASE_INSENSITIVE_ORDER));
        if (sorted.isEmpty()) {
            sender.sendSystemMessage(msg(sender).get("cmd.list-empty", Messages.text("player", owner)));
            return;
        }
        sender.sendSystemMessage(msg(sender).get("cmd.list-header", Messages.text("player", owner),
                Messages.text("count", sorted.size())));
        for (Screen s : sorted) {
            Cuboid b = s.bounds();
            Component hover = msg(sender).get("cmd.list-hover");
            Component line = msg(sender).get("cmd.list-entry", Messages.text("name", s.name()),
                            Messages.text("owner", s.ownerName()), Messages.text("world", s.world()),
                            Messages.text("x", b.minX()), Messages.text("y", b.minY()), Messages.text("z", b.minZ()),
                            Messages.text("state", msg(sender).value("state", s.state())))
                    .copy().withStyle(st -> st
                            .withClickEvent(new ClickEvent.RunCommand("minetv info --screen " + s.id()))
                            .withHoverEvent(new HoverEvent.ShowText(hover)));
            sender.sendSystemMessage(line);
        }
    }

    private static void info(CommandContext<CommandSourceStack> ctx, CommandSourceStack sender, Actor actor,
                             Screen s) {
        Cuboid b = s.bounds();
        int[] size = FacingResolver.pictureSize(b, s.facing());
        PlaybackState p = s.playback();
        QueueItem current = s.currentQueueItem();
        long now = core().now();
        String position = current == null ? "-" : TimeParser.format(s.positionAt(now))
                + (current.durationMs() > 0 ? " / " + TimeParser.format(current.durationMs())
                : current.isLive() ? " (" + msg(sender).raw("values.live") + ")" : "");
        sender.sendSystemMessage(msg(sender).get("cmd.info",
                Messages.text("name", s.name()), Messages.text("id", s.id()), Messages.text("owner", s.ownerName()),
                Messages.text("world", s.world()), Messages.text("x1", b.minX()), Messages.text("y1", b.minY()),
                Messages.text("z1", b.minZ()), Messages.text("x2", b.maxX()), Messages.text("y2", b.maxY()),
                Messages.text("z2", b.maxZ()), Messages.text("width", size[0]), Messages.text("height", size[1]),
                Messages.text("facing", msg(sender).value("facing", s.facing())), Messages.text("mode", lower(s.mode())),
                Messages.text("loop", lower(s.loop())), Messages.text("shuffle", msg(sender).enabled(s.shuffle())),
                Messages.text("autoplay", msg(sender).enabled(s.autoplay())),
                Messages.text("audio", lower(s.audioMode())),
                Messages.text("radius", s.radius()), Messages.text("fit", lower(s.fit())),
                Messages.text("rotation", s.rotation() * 90),
                Messages.text("locked", msg(sender).enabled(s.locked())), Messages.text("trusted", s.trusted().size()),
                Messages.text("queue", s.queue().size()), Messages.text("state", msg(sender).value("state", p.state())),
                Messages.text("speed", p.speed()),
                Messages.text("current", current == null ? "-" : display(current)),
                Messages.text("position", position)));
    }

    private static String display(QueueItem item) {
        String text = item.title().isEmpty() ? item.url() : item.title();
        return text.length() > 64 ? text.substring(0, 61) + "..." : text;
    }

    private static void queueList(CommandSourceStack sender, Screen screen) {
        List<QueueItem> q = screen.queue();
        if (q.isEmpty()) {
            sender.sendSystemMessage(msg(sender).get("cmd.queue-empty", Messages.text("name", screen.name())));
            return;
        }
        sender.sendSystemMessage(msg(sender).get("cmd.queue-header", Messages.text("name", screen.name()),
                Messages.text("count", q.size())));
        int current = screen.queueIndex();
        for (int i = 0; i < q.size(); i++) {
            QueueItem item = q.get(i);
            String duration = item.isLive() ? msg(sender).raw("values.live") : TimeParser.format(item.durationMs());
            String command = "minetv queue jump " + (i + 1) + " --screen " + screen.id();
            Component line = msg(sender).get(i == current ? "cmd.queue-entry-current" : "cmd.queue-entry",
                            Messages.text("index", i + 1), Messages.text("title", display(item)),
                            Messages.text("duration", duration), Messages.text("source", lower(item.sourceType())))
                    .copy().withStyle(st -> st
                            .withClickEvent(new ClickEvent.RunCommand(command))
                            .withHoverEvent(new HoverEvent.ShowText(Component.literal(item.url()))));
            sender.sendSystemMessage(line);
        }
    }

    private static void addUrl(CommandSourceStack sender, Actor actor, Screen screen, String url,
                               boolean replace) {
        String clean = url.trim();
        if (clean.contains(" ")) {
            fail(sender, ReasonKeys.INVALID_URL);
            return;
        }
        // Playlists are imported through the mod menu; commands take single videos only (as in the plugin).
        switch (YouTubeLinks.classify(clean)) {
            case PLAYLIST -> {
                sender.sendSystemMessage(msg(sender).get("cmd.playlist-via-mod"));
                return;
            }
            case MULTIPLE_VIDEOS -> {
                sender.sendSystemMessage(msg(sender).get("cmd.multiple-videos"));
                return;
            }
            case OTHER -> { }
        }
        clean = YouTubeLinks.withoutPlaylist(clean);
        OpResult r = core().engine().add(actor, screen, -1, List.of(PlaybackEngine.NewItem.url(clean)), replace);
        result(sender, r, replace ? "cmd.url-set" : "cmd.queue-added", Messages.text("url", clean),
                Messages.text("name", screen.name()));
    }

    /**
     * Timeline commands. In LOCAL mode a mod player gets a {@code ClientSetting LOCAL_*} so only their own
     * playback changes; others are told to use the mod. PAUSE, SEEK and SET_SPEED on a live item are refused
     * in every mode (PROTOCOL.md §10.1).
     */
    private static void timeline(CommandSourceStack sender, Actor actor, Screen screen, ClientSettingKey localKey,
                                 String localValue, Supplier<OpResult> shared, String successKey,
                                 boolean refusedWhenLive, MiniText.Placeholder... placeholders) {
        if (refusedWhenLive) {
            OpResult live = core().engine().liveGate(screen);
            if (live != null) {
                result(sender, live, successKey, placeholders);
                return;
            }
        }
        if (screen.mode() == PlaybackMode.LOCAL) {
            ServerPlayer p = sender.getPlayer();
            PlayerSession session = p != null ? core().sessions().get(p.getUUID()) : null;
            if (session == null || !session.isModded()) {
                fail(sender, ReasonKeys.LOCAL_MODE);
                return;
            }
            core().sender().send(session.uuid(), new S2CPacket.ClientSetting(screen.id(), localKey, localValue));
            sender.sendSystemMessage(msg(sender).get("cmd.local-applied"));
            return;
        }
        result(sender, shared.get(), successKey, placeholders);
    }

    /** {@code /mtv rotate <0|90|180|270>} (PROTOCOL.md §11.1). */
    private static void rotate(CommandContext<CommandSourceStack> ctx, CommandSourceStack sender, Actor actor,
                               Screen screen) {
        int degrees = IntegerArgumentType.getInteger(ctx, "degrees");
        if (degrees < 0 || degrees > 270 || degrees % 90 != 0) {
            sender.sendSystemMessage(msg(sender).get("cmd.invalid-choice", Messages.text("value", degrees),
                    Messages.text("choices", "0, 90, 180, 270")));
            return;
        }
        rotated(sender, screen, core().screens().setRotation(actor, screen, degrees / 90));
    }

    private static void rotated(CommandSourceStack sender, Screen screen, OpResult result) {
        result(sender, result, "cmd.rotated", Messages.text("degrees", screen.rotation() * 90),
                Messages.text("name", screen.name()));
    }

    private static void seek(CommandContext<CommandSourceStack> ctx, CommandSourceStack sender, Actor actor,
                             Screen screen, String text) {
        TimeParser.Time time = TimeParser.parse(text);
        if (time == null) {
            sender.sendSystemMessage(msg(sender).get("cmd.invalid-time", Messages.text("value", text)));
            return;
        }
        String local = time.relative() ? (time.millis() >= 0 ? "+" : "") + time.millis()
                : Long.toString(time.millis());
        timeline(sender, actor, screen, ClientSettingKey.LOCAL_SEEK, local,
                () -> core().engine().seek(actor, screen, time.millis(), time.relative()), "cmd.seeked", true,
                Messages.text("time", text));
    }

    private static int clientSetting(CommandContext<CommandSourceStack> ctx, ClientSettingKey key, String value,
                                     String screenArg) {
        CommandSourceStack sender = ctx.getSource();
        ServerPlayer player = sender.getPlayer();
        if (player == null) {
            sender.sendSystemMessage(msg(sender).get("cmd.players-only"));
            return 0;
        }
        if (value == null) {
            sender.sendSystemMessage(msg(sender).get("cmd.invalid-setting"));
            return 0;
        }
        PlayerSession session = core().sessions().get(player.getUUID());
        if (session == null || !session.isModded()) {
            sender.sendSystemMessage(msg(sender).get("cmd.mod-required"));
            return 0;
        }
        UUID screenId = null;
        if (screenArg != null) {
            Screen screen = resolveScreen(sender, screenArg);
            if (screen == null) {
                return 0;
            }
            screenId = screen.id();
        }
        core().sender().send(player.getUUID(), new S2CPacket.ClientSetting(screenId, key, value));
        sender.sendSystemMessage(msg(sender).get("cmd.client-setting", Messages.text("setting", lower(key)),
                Messages.text("value", value)));
        return Command.SINGLE_SUCCESS;
    }
}
