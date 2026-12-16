package org.chubur.mineTV.platform.fabric.server;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.TextColor;

/**
 * Renders the subset of MiniMessage used by the MineTV lang files into vanilla {@link Component}s, so the
 * plugin's message texts can be used unchanged without bundling Adventure.
 *
 * <p>Supported: named colours, {@code <#rrggbb>}, {@code <color:...>}, {@code <gradient:a:b[:c...]>},
 * {@code <bold>/<b>}, {@code <italic>/<i>/<em>}, {@code <underlined>/<u>}, {@code <strikethrough>/<st>},
 * {@code <obfuscated>/<obf>}, negation {@code <!b>}, {@code <reset>}, {@code <newline>/<br>},
 * {@code <click:open_url|run_command|suggest_command|copy_to_clipboard:'value'>},
 * {@code <hover:show_text:'mini'>}, closing tags ({@code </tag>}), {@code \<} escapes and placeholders.
 * Unknown tags are kept as literal text, as MiniMessage does.
 */
public final class MiniText {

    /** A placeholder: text placeholders are inserted unparsed, component placeholders as-is. */
    public sealed interface Placeholder permits Text, Comp {
        String name();
    }

    /** Unparsed text placeholder. */
    public record Text(String name, String value) implements Placeholder {
    }

    /** Component placeholder. */
    public record Comp(String name, Component value) implements Placeholder {
    }

    private MiniText() {
    }

    // ------------------------------------------------------------------ tree

    private static final class Node {
        final String tag;
        final List<String> args;
        final List<Object> children = new ArrayList<>(); // String | Node | Component
        final Node parent;

        Node(String tag, List<String> args, Node parent) {
            this.tag = tag;
            this.args = args;
            this.parent = parent;
        }
    }

    private record Seg(String text, Component component, Style style) {
    }

    /**
     * Renders a MiniMessage string.
     *
     * @param input        markup
     * @param placeholders placeholders by name
     * @return component
     */
    public static Component render(String input, Map<String, Placeholder> placeholders) {
        Node root = parse(input, placeholders);
        List<Seg> segs = new ArrayList<>();
        flatten(root, Style.EMPTY, segs, placeholders);
        MutableComponent out = Component.empty();
        StringBuilder run = new StringBuilder();
        Style runStyle = null;
        for (Seg s : segs) {
            if (s.component() != null) {
                if (run.length() > 0) {
                    out.append(Component.literal(run.toString()).setStyle(runStyle));
                    run.setLength(0);
                }
                out.append(s.component().copy().setStyle(s.component().getStyle().applyTo(s.style())));
                runStyle = null;
                continue;
            }
            if (runStyle != null && !runStyle.equals(s.style()) && run.length() > 0) {
                out.append(Component.literal(run.toString()).setStyle(runStyle));
                run.setLength(0);
            }
            runStyle = s.style();
            run.append(s.text());
        }
        if (run.length() > 0) {
            out.append(Component.literal(run.toString()).setStyle(runStyle));
        }
        return out;
    }

    private static Node parse(String input, Map<String, Placeholder> placeholders) {
        Node root = new Node("", List.of(), null);
        Node current = root;
        StringBuilder text = new StringBuilder();
        int i = 0;
        int n = input.length();
        while (i < n) {
            char c = input.charAt(i);
            if (c == '\\' && i + 1 < n && (input.charAt(i + 1) == '<' || input.charAt(i + 1) == '\\')) {
                text.append(input.charAt(i + 1));
                i += 2;
                continue;
            }
            if (c != '<') {
                text.append(c);
                i++;
                continue;
            }
            int end = findTagEnd(input, i + 1);
            if (end < 0) {
                text.append(c);
                i++;
                continue;
            }
            String body = input.substring(i + 1, end);
            boolean closing = body.startsWith("/");
            List<String> parts = splitArgs(closing ? body.substring(1) : body);
            String name = parts.isEmpty() ? "" : parts.get(0).toLowerCase(Locale.ROOT);
            if (!closing && placeholders.containsKey(name) && parts.size() == 1) {
                flushText(current, text);
                Placeholder p = placeholders.get(name);
                current.children.add(p instanceof Comp comp ? comp.value() : new Object[] {((Text) p).value()});
                i = end + 1;
                continue;
            }
            if (!isKnown(name)) {
                text.append(input, i, end + 1);
                i = end + 1;
                continue;
            }
            flushText(current, text);
            if (closing) {
                Node walk = current;
                while (walk != root && !sameTag(walk.tag, name)) {
                    walk = walk.parent;
                }
                if (walk != root) {
                    current = walk.parent;
                }
            } else if (name.equals("reset")) {
                current = root;
            } else if (name.equals("newline") || name.equals("br")) {
                current.children.add("\n");
            } else {
                Node node = new Node(name, parts.subList(1, parts.size()), current);
                current.children.add(node);
                current = node;
            }
            i = end + 1;
        }
        flushText(current, text);
        return root;
    }

    private static void flushText(Node node, StringBuilder text) {
        if (text.length() > 0) {
            node.children.add(text.toString());
            text.setLength(0);
        }
    }

    /** Finds the closing {@code >} of a tag, honouring quoted arguments. */
    private static int findTagEnd(String s, int from) {
        char quote = 0;
        for (int i = from; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < s.length()) {
                    i++;
                } else if (c == quote) {
                    quote = 0;
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '<') {
                return -1;
            } else if (c == '>') {
                return i;
            }
        }
        return -1;
    }

    private static List<String> splitArgs(String body) {
        List<String> out = new ArrayList<>();
        StringBuilder cur = new StringBuilder();
        char quote = 0;
        for (int i = 0; i < body.length(); i++) {
            char c = body.charAt(i);
            if (quote != 0) {
                if (c == '\\' && i + 1 < body.length()) {
                    cur.append(body.charAt(++i));
                } else if (c == quote) {
                    quote = 0;
                } else {
                    cur.append(c);
                }
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == ':') {
                out.add(cur.toString());
                cur.setLength(0);
            } else {
                cur.append(c);
            }
        }
        out.add(cur.toString());
        return out;
    }

    private static boolean sameTag(String open, String close) {
        return canonical(open).equals(canonical(close));
    }

    private static String canonical(String tag) {
        String t = tag.startsWith("!") ? tag.substring(1) : tag;
        return switch (t) {
            case "b" -> "bold";
            case "i", "em" -> "italic";
            case "u" -> "underlined";
            case "st" -> "strikethrough";
            case "obf" -> "obfuscated";
            case "c", "colour" -> "color";
            default -> t.startsWith("#") ? "color" : t;
        };
    }

    private static boolean isKnown(String name) {
        String c = canonical(name);
        return switch (c) {
            case "bold", "italic", "underlined", "strikethrough", "obfuscated", "color", "gradient", "click",
                    "hover", "reset", "newline", "br" -> true;
            default -> namedColor(c) != null;
        };
    }

    /** Adventure's named colours (same RGB values as vanilla's legacy colours). */
    private static final Map<String, Integer> NAMED = Map.ofEntries(
            Map.entry("black", 0x000000), Map.entry("dark_blue", 0x0000AA), Map.entry("dark_green", 0x00AA00),
            Map.entry("dark_aqua", 0x00AAAA), Map.entry("dark_red", 0xAA0000), Map.entry("dark_purple", 0xAA00AA),
            Map.entry("gold", 0xFFAA00), Map.entry("gray", 0xAAAAAA), Map.entry("dark_gray", 0x555555),
            Map.entry("blue", 0x5555FF), Map.entry("green", 0x55FF55), Map.entry("aqua", 0x55FFFF),
            Map.entry("red", 0xFF5555), Map.entry("light_purple", 0xFF55FF), Map.entry("yellow", 0xFFFF55),
            Map.entry("white", 0xFFFFFF));

    private static TextColor namedColor(String name) {
        if (name.equals("grey")) {
            name = "gray";
        } else if (name.equals("dark_grey")) {
            name = "dark_gray";
        }
        Integer rgb = NAMED.get(name);
        return rgb == null ? null : TextColor.fromRgb(rgb);
    }

    private static TextColor parseColor(String value) {
        if (value.startsWith("#") && value.length() == 7) {
            try {
                return TextColor.fromRgb(Integer.parseInt(value.substring(1), 16));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return namedColor(value.toLowerCase(Locale.ROOT));
    }

    // ------------------------------------------------------------------ rendering

    private static void flatten(Node node, Style inherited, List<Seg> out, Map<String, Placeholder> placeholders) {
        Style style = apply(node, inherited, placeholders);
        if (canonical(node.tag).equals("gradient")) {
            List<Seg> inner = new ArrayList<>();
            for (Object child : node.children) {
                flattenChild(child, Style.EMPTY, inner, placeholders);
            }
            List<TextColor> stops = new ArrayList<>();
            for (String a : node.args) {
                TextColor c = parseColor(a);
                if (c != null) {
                    stops.add(c);
                }
            }
            if (stops.isEmpty()) {
                stops.add(TextColor.fromRgb(0xFFFFFF));
                stops.add(TextColor.fromRgb(0x000000));
            } else if (stops.size() == 1) {
                stops.add(stops.get(0));
            }
            int total = 0;
            for (Seg s : inner) {
                if (s.component() == null) {
                    total += s.text().codePointCount(0, s.text().length());
                }
            }
            int index = 0;
            for (Seg s : inner) {
                if (s.component() != null) {
                    out.add(new Seg(null, s.component(), s.style().applyTo(style)));
                    continue;
                }
                if (s.style().getColor() != null) {
                    out.add(new Seg(s.text(), null, s.style().applyTo(style)));
                    index += s.text().codePointCount(0, s.text().length());
                    continue;
                }
                int[] cps = s.text().codePoints().toArray();
                for (int cp : cps) {
                    TextColor color = gradientAt(stops, total <= 1 ? 0 : (double) index / (total - 1));
                    out.add(new Seg(new String(Character.toChars(cp)), null,
                            s.style().withColor(color).applyTo(style)));
                    index++;
                }
            }
            return;
        }
        for (Object child : node.children) {
            flattenChild(child, style, out, placeholders);
        }
    }

    private static void flattenChild(Object child, Style style, List<Seg> out, Map<String, Placeholder> placeholders) {
        if (child instanceof String s) {
            out.add(new Seg(s, null, style));
        } else if (child instanceof Object[] unparsed) {
            out.add(new Seg((String) unparsed[0], null, style));
        } else if (child instanceof Component c) {
            out.add(new Seg(null, c, style));
        } else if (child instanceof Node n) {
            flatten(n, style, out, placeholders);
        }
    }

    /** Replaces {@code <name>} text placeholders inside a tag argument (e.g. a click URL). */
    private static String substitute(String value, Map<String, Placeholder> placeholders) {
        String out = value;
        for (Placeholder p : placeholders.values()) {
            if (p instanceof Text t) {
                out = out.replace("<" + t.name() + ">", t.value());
            }
        }
        return out;
    }

    private static TextColor gradientAt(List<TextColor> stops, double t) {
        double scaled = t * (stops.size() - 1);
        int i = Math.min((int) Math.floor(scaled), stops.size() - 2);
        double f = scaled - i;
        int a = stops.get(i).getValue();
        int b = stops.get(i + 1).getValue();
        int r = (int) Math.round(((a >> 16) & 0xFF) + (((b >> 16) & 0xFF) - ((a >> 16) & 0xFF)) * f);
        int g = (int) Math.round(((a >> 8) & 0xFF) + (((b >> 8) & 0xFF) - ((a >> 8) & 0xFF)) * f);
        int bl = (int) Math.round((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * f);
        return TextColor.fromRgb((r << 16) | (g << 8) | bl);
    }

    private static Style apply(Node node, Style s, Map<String, Placeholder> placeholders) {
        if (node.tag.isEmpty()) {
            return s;
        }
        boolean negate = node.tag.startsWith("!");
        String tag = canonical(node.tag);
        switch (tag) {
            case "bold" -> {
                return s.withBold(!negate);
            }
            case "italic" -> {
                return s.withItalic(!negate);
            }
            case "underlined" -> {
                return s.withUnderlined(!negate);
            }
            case "strikethrough" -> {
                return s.withStrikethrough(!negate);
            }
            case "obfuscated" -> {
                return s.withObfuscated(!negate);
            }
            case "gradient" -> {
                return s;
            }
            case "color" -> {
                String value = node.tag.startsWith("#") ? node.tag : node.args.isEmpty() ? "" : node.args.get(0);
                TextColor c = parseColor(value);
                return c == null ? s : s.withColor(c);
            }
            case "click" -> {
                if (node.args.size() < 2) {
                    return s;
                }
                String value = substitute(node.args.get(1), placeholders);
                ClickEvent event = switch (node.args.get(0).toLowerCase(Locale.ROOT)) {
                    case "open_url" -> {
                        try {
                            yield new ClickEvent.OpenUrl(URI.create(value));
                        } catch (IllegalArgumentException e) {
                            yield null;
                        }
                    }
                    case "run_command" -> new ClickEvent.RunCommand(value.startsWith("/") ? value.substring(1) : value);
                    case "suggest_command" -> new ClickEvent.SuggestCommand(value);
                    case "copy_to_clipboard" -> new ClickEvent.CopyToClipboard(value);
                    default -> null;
                };
                return event == null ? s : s.withClickEvent(event);
            }
            case "hover" -> {
                if (node.args.size() < 2 || !node.args.get(0).equalsIgnoreCase("show_text")) {
                    return s;
                }
                return s.withHoverEvent(new HoverEvent.ShowText(render(node.args.get(1), placeholders)));
            }
            default -> {
                TextColor c = namedColor(tag);
                return c == null ? s : s.withColor(c);
            }
        }
    }
}
