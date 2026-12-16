package org.chubur.mineTV.protocol;

import java.util.OptionalDouble;
import java.util.OptionalLong;

/** Parsing of the {@code LOCAL_SEEK} and {@code LOCAL_SPEED} values of {@code ClientSetting} (PROTOCOL.md §10.2). */
public final class LocalSettingValues {

    private LocalSettingValues() {
    }

    /**
     * {@code LOCAL_SEEK}: absolute milliseconds ({@code "90000"}) or a signed offset ({@code "+10000"},
     * {@code "-10000"}), clamped to {@code [0, duration]}.
     *
     * @param value      the value
     * @param currentMs  current local position
     * @param durationMs item duration, or ≤ 0 when unknown (then only the lower bound applies)
     * @return the new position, or empty when the value is invalid
     */
    public static OptionalLong seekTarget(String value, long currentMs, long durationMs) {
        if (value == null || value.isEmpty() || value.length() > 20) {
            return OptionalLong.empty();
        }
        char first = value.charAt(0);
        boolean relative = first == '+' || first == '-';
        String digits = relative ? value.substring(1) : value;
        if (digits.isEmpty()) {
            return OptionalLong.empty();
        }
        for (int i = 0; i < digits.length(); i++) {
            if (digits.charAt(i) < '0' || digits.charAt(i) > '9') {
                return OptionalLong.empty();
            }
        }
        long amount;
        try {
            amount = Long.parseLong(digits);
        } catch (NumberFormatException e) {
            return OptionalLong.empty();
        }
        long target;
        if (!relative) {
            target = amount;
        } else if (first == '+') {
            target = Math.addExact(currentMs, Math.min(amount, Long.MAX_VALUE - Math.max(0, currentMs)));
        } else {
            target = currentMs - amount;
        }
        target = Math.max(0, target);
        if (durationMs > 0) {
            target = Math.min(target, durationMs);
        }
        return OptionalLong.of(target);
    }

    /**
     * {@code LOCAL_SPEED}: a decimal with a dot, {@code 0.25..2.0}.
     *
     * @return the speed, or empty when the value is invalid or out of range
     */
    public static OptionalDouble speed(String value) {
        if (value == null || value.isEmpty() || value.length() > 16) {
            return OptionalDouble.empty();
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c < '0' || c > '9') && c != '.') {
                return OptionalDouble.empty(); // no signs, exponents, commas, "NaN" or "Infinity"
            }
        }
        double s;
        try {
            s = Double.parseDouble(value);
        } catch (NumberFormatException e) {
            return OptionalDouble.empty();
        }
        if (s < Protocol.MIN_SPEED - 1e-6 || s > Protocol.MAX_SPEED + 1e-6) {
            return OptionalDouble.empty();
        }
        return OptionalDouble.of(s);
    }
}
