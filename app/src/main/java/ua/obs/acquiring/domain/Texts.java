package ua.obs.acquiring.domain;

import java.net.URI;
import java.util.regex.Pattern;

public final class Texts {
    private static final Pattern LONG_NUMBER = Pattern.compile("(?<![0-9])[2-69](?:[ -]?[0-9]){14,18}");
    private static final Pattern NUMBER_IN_CODE = Pattern.compile("[0-9](?:_*[0-9]){11}");
    private Texts() { }
    /** One non-blank line without surrounding spaces or control characters. */
    public static boolean line(String value, int max) {
        return value != null && !value.isBlank() && value.length() <= max && value.equals(value.strip()) && value.chars().noneMatch(Character::isISOControl);
    }
    public static boolean token(String value, int max) { return value != null && value.length() <= max && value.matches("[A-Za-z0-9._:-]+"); }
    public static boolean code(String value) {
        return value != null && value.matches("[A-Z][A-Z0-9_]{1,63}") && !NUMBER_IN_CODE.matcher(value).find();
    }
    /**
     * Shops sometimes put a card number into a description; it must not get into the database. Payment cards have 15 to 19
     * digits and a known first one, so dates and order numbers are not mistaken for them.
     */
    public static boolean cardNumber(String value) {
        if (value == null) return false;
        var matcher = LONG_NUMBER.matcher(value);
        for (int from = 0; from < value.length() && matcher.find(from); from = matcher.start() + 1)
            // The number may be followed by another one, so every end that is not inside digits is tried.
            for (int end = matcher.end(); end - matcher.start() >= 15; end--)
                if ((end == value.length() || !Character.isDigit(value.charAt(end))) && luhn(value.substring(matcher.start(), end).replaceAll("[ -]", ""))) return true;
        return false;
    }
    private static boolean luhn(String digits) {
        if (digits.length() < 15) return false;
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) { int digit = digits.charAt(digits.length() - 1 - i) - '0'; if (i % 2 == 1) digit = digit > 4 ? digit * 2 - 9 : digit * 2; sum += digit; }
        return sum % 10 == 0;
    }
    /** Absolute https address without user data or a fragment. */
    public static boolean https(String value, int max) {
        if (!line(value, max)) return false;
        try {
            var uri = URI.create(value);
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null && uri.getUserInfo() == null && uri.getFragment() == null;
        } catch (IllegalArgumentException malformed) { return false; }
    }
}
