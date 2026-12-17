package org.chubur.mineTV.platform;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.server.Bootstrap;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.Style;
import org.chubur.mineTV.platform.fabric.server.Messages;
import org.chubur.mineTV.platform.fabric.server.MiniText;
import org.chubur.mineTV.server.config.LanguageMatch;
import org.junit.jupiter.api.Test;

/** The MiniMessage subset renderer and the bundled server language files. */
class MiniTextTest {

    private record Run(String text, Style style) {
    }

    private static List<Run> runs(Component c) {
        List<Run> out = new ArrayList<>();
        c.visit((style, text) -> {
            if (!text.isEmpty()) {
                out.add(new Run(text, style));
            }
            return Optional.<FormattedText>empty();
        }, Style.EMPTY);
        return out;
    }

    private static Component render(String s, MiniText.Placeholder... p) {
        Map<String, MiniText.Placeholder> map = new java.util.HashMap<>();
        for (MiniText.Placeholder x : p) {
            map.put(x.name(), x);
        }
        return MiniText.render(s, map);
    }

    @Test
    void colorsAndDecorations() {
        List<Run> r = runs(render("<red>a<bold>b</bold></red>c"));
        assertEquals("abc", r.stream().map(Run::text).reduce("", String::concat));
        assertEquals(0xFF5555, r.get(0).style().getColor().getValue());
        assertTrue(r.get(1).style().isBold());
        assertEquals(0xFF5555, r.get(1).style().getColor().getValue());
        assertEquals(null, r.get(2).style().getColor());
    }

    @Test
    void unclosedTagsLastToTheEnd() {
        List<Run> r = runs(render("<gray>Point: <white>1, 2"));
        assertEquals(0xAAAAAA, r.get(0).style().getColor().getValue());
        assertEquals(0xFFFFFF, r.get(1).style().getColor().getValue());
    }

    @Test
    void placeholdersAreNotParsed() {
        Component c = render("<green>Hi <name>!", Messages.text("name", "<red>evil"));
        assertEquals("Hi <red>evil!", c.getString());
    }

    @Test
    void unknownTagsStayLiteral() {
        assertEquals("a <foo> b", render("a <foo> b").getString());
        assertEquals("x < y", render("x < y").getString());
    }

    @Test
    void gradientColorsEveryCharacter() {
        List<Run> r = runs(render("<gradient:#000000:#ffffff>abc</gradient>"));
        assertEquals(3, r.size());
        assertEquals(0x000000, r.get(0).style().getColor().getValue());
        assertEquals(0x808080, r.get(1).style().getColor().getValue());
        assertEquals(0xFFFFFF, r.get(2).style().getColor().getValue());
    }

    @Test
    void clickAndHoverWithPlaceholderUrl() {
        Component c = render("<click:open_url:'<url>'><hover:show_text:'<gray><url>'><u>link</u></hover></click>",
                Messages.text("url", "https://example.com/mod"));
        Run run = runs(c).get(0);
        ClickEvent.OpenUrl click = assertInstanceOf(ClickEvent.OpenUrl.class, run.style().getClickEvent());
        assertEquals("https://example.com/mod", click.uri().toString());
        assertNotNull(run.style().getHoverEvent());
        assertTrue(run.style().isUnderlined());
    }

    /**
     * MiniMessage does not resolve placeholders inside tag arguments; MiniText does. This guards the real
     * join.download-link text of every language: the click must carry the URL, not the literal "<url>",
     * and must survive a JSON round trip as it is sent to the client.
     */
    @Test
    void downloadLinkOpensTheRealUrlInEveryLanguage() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap(); // the click event codec needs the built-in registries
        String url = "https://modrinth.com/mod/minetv?x=1&y=2";
        for (String language : LanguageMatch.BUNDLED) {
            String text = Messages.bundled(language).get("join.download-link");
            Component c = render(text, Messages.text("url", url));
            JsonElement json = ComponentSerialization.CODEC.encodeStart(JsonOps.INSTANCE, c).getOrThrow();
            Component back = ComponentSerialization.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow();
            List<Run> r = runs(back);
            assertTrue(!r.isEmpty(), language);
            for (Run run : r) {
                ClickEvent.OpenUrl click = assertInstanceOf(ClickEvent.OpenUrl.class, run.style().getClickEvent(),
                        language);
                assertEquals(url, click.uri().toString(), language);
                HoverEvent.ShowText hover = assertInstanceOf(HoverEvent.ShowText.class, run.style().getHoverEvent(),
                        language);
                assertEquals(url, hover.value().getString(), language);
            }
        }
    }

    @Test
    void runCommandDropsTheSlash() {
        Run run = runs(render("<click:run_command:'/mtv confirm'>x</click>")).get(0);
        assertEquals("mtv confirm", assertInstanceOf(ClickEvent.RunCommand.class, run.style().getClickEvent())
                .command());
    }

    /** @return every {@code <...>} of a text (tags and placeholders), sorted */
    private static List<String> tags(String text) {
        List<String> out = new ArrayList<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("<[^<>]*>").matcher(text);
        while (m.find()) {
            out.add(m.group());
        }
        out.sort(null);
        return out;
    }

    @Test
    void bundledLanguagesHaveTheSameKeysTagsAndPlaceholders() {
        Map<String, String> en = Messages.bundled(LanguageMatch.ENGLISH);
        assertTrue(en.size() > 50, "en keys: " + en.size());
        assertEquals(10, LanguageMatch.BUNDLED.size());
        for (String language : LanguageMatch.BUNDLED) {
            Map<String, String> tr = Messages.bundled(language);
            assertEquals(en.keySet(), tr.keySet(), language);
            for (Map.Entry<String, String> e : en.entrySet()) {
                String text = tr.get(e.getKey());
                assertEquals(tags(e.getValue()), tags(text), language + ": " + e.getKey());
                assertEquals(e.getValue().split("\n", -1).length, text.split("\n", -1).length,
                        language + ": lines of " + e.getKey());
                MiniText.render(text, Map.of()); // every text renders
            }
        }
    }

    @Test
    void reasonFallsBackToUnknown() {
        Messages m = new Messages(Messages.bundled("en_US"));
        assertEquals(m.get("reasons.unknown").getString(), m.reason("minetv.denied.whatever").getString());
        assertEquals(m.get("reasons.denied.locked").getString(), m.reason("minetv.denied.locked").getString());
    }
}
