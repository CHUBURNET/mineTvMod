package org.chubur.mineTV.server.command;

import java.util.Locale;

/** Validates and normalizes {@code ClientSetting} values typed in commands (PROTOCOL.md §10.2). */
public final class SettingValues {

    private SettingValues() {
    }

    /**
     * {@code QUALITY}: {@code "auto"}, {@code "<height>p"} or {@code "<height>p<fps>"}.
     *
     * @param value typed value
     * @return the lowercase value, or {@code null} if it is not valid
     */
    public static String quality(String value) {
        String s = value.toLowerCase(Locale.ROOT);
        return s.equals("auto") || s.matches("[0-9]{3,4}p([0-9]{2,3})?") ? s : null;
    }

    /**
     * {@code SUBTITLES} / {@code AUDIO_TRACK}: the keyword ({@code "off"} / {@code "default"}) or a
     * lowercase BCP-47 language code.
     *
     * @param value   typed value
     * @param keyword the key's keyword
     * @return the lowercase value, or {@code null} if it is not valid
     */
    public static String language(String value, String keyword) {
        String s = value.toLowerCase(Locale.ROOT);
        return s.equals(keyword) || s.matches("[a-z]{2,3}(-[a-z0-9]{2,8})?") ? s : null;
    }
}
