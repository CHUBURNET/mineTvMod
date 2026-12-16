package org.chubur.mineTV.server.command;

/**
 * Splits a greedy argument into its main text and an optional trailing {@code --screen <id|name>}.
 * Used by commands whose main argument may contain characters Brigadier cannot read unquoted
 * (URLs, {@code 1:30}).
 */
public final class CommandFlags {

    /** The flag. */
    public static final String SCREEN = "--screen";

    /**
     * Result.
     *
     * @param main   main text (trimmed)
     * @param screen screen argument or {@code null}
     */
    public record Parsed(String main, String screen) {
    }

    private CommandFlags() {
    }

    /** @return parsed input */
    public static Parsed parse(String input) {
        String text = input.trim();
        int idx = text.lastIndexOf(" " + SCREEN + " ");
        if (idx < 0) {
            if (text.startsWith(SCREEN + " ")) {
                return new Parsed("", unquote(text.substring(SCREEN.length() + 1).trim()));
            }
            return new Parsed(text, null);
        }
        String screen = unquote(text.substring(idx + SCREEN.length() + 2).trim());
        return new Parsed(text.substring(0, idx).trim(), screen.isEmpty() ? null : screen);
    }

    private static String unquote(String s) {
        if (s.length() >= 2 && (s.startsWith("\"") && s.endsWith("\"") || s.startsWith("'") && s.endsWith("'"))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }
}
