package com.cdp.platform.shared.identity;

import java.io.Serializable;
import java.util.Locale;

import com.cdp.platform.shared.utils.PlaceholderIds;

import com.google.i18n.phonenumbers.PhoneNumberUtil;

/**
 * Normalizes an identifier by its type (IDN-FR-03). Reads no store: the output
 * depends only on the type, the value, the placeholder list, and the default
 * phone country (IDN-NFR-01).
 */
public final class IdentifierNormalizer implements Serializable {

    public static final String PHONE_COUNTRY_VARIABLE = "IMPORT_DEFAULT_PHONE_COUNTRY";
    private static final int E164_MAX_DIGITS = 15;

    /** What normalizing one raw value gave. */
    public sealed interface Outcome {
    }

    /** A normalized value, ready for identity resolution. */
    public record Normalized(IdentifierType type, String value) implements Outcome {
    }

    /** Blank or a placeholder id. Counted nowhere. */
    public record Absent() implements Outcome {
    }

    /** A value that does not fit its type. The caller counts it by type. */
    public record Unfit(IdentifierType type) implements Outcome {
    }

    private static final Absent ABSENT = new Absent();

    private final PlaceholderIds placeholders;
    private final String countryCode;

    /**
     * @param phoneCountry
     *            ISO 3166-1 alpha-2 region for numbers without a country, or
     *            null for none
     */
    public IdentifierNormalizer(PlaceholderIds placeholders, String phoneCountry) {
        this.placeholders = placeholders;
        if (phoneCountry == null || phoneCountry.isBlank()) {
            this.countryCode = null;
        } else {
            int code = PhoneNumberUtil.getInstance().getCountryCodeForRegion(phoneCountry.trim());
            if (code == 0) throw new IllegalArgumentException("not a phone region: " + phoneCountry);
            this.countryCode = Integer.toString(code);
        }
    }

    /** Unset gives {@code VN}, the documented default. Blank gives no country. */
    public static IdentifierNormalizer fromEnvironment(PlaceholderIds placeholders) {
        String country = System.getenv(PHONE_COUNTRY_VARIABLE);
        return new IdentifierNormalizer(placeholders, country == null ? "VN" : country);
    }

    public Outcome normalize(IdentifierType type, String raw) {
        String trimmed = placeholders.normalize(raw);
        if (trimmed == null) return ABSENT;
        String value = switch (type) {
            case USER_ID, DOMAIN_USERID -> trimmed;
            case EMAIL -> email(trimmed);
            case PHONE -> phone(trimmed);
        };
        return value == null ? new Unfit(type) : new Normalized(type, value);
    }

    private static String email(String value) {
        String email = value.toLowerCase(Locale.ROOT);
        int at = email.indexOf('@');
        boolean oneAt = at >= 0 && at == email.lastIndexOf('@');
        return oneAt && at > 0 && at < email.length() - 1 ? email : null;
    }

    private String phone(String value) {
        String number = value.replaceAll("[ .()-]", "");
        String digits;
        if (number.startsWith("+")) {
            digits = number.substring(1);
        } else if (number.startsWith("00")) {
            digits = number.substring(2);
        } else {
            if (countryCode == null) return null;
            digits = countryCode + (number.startsWith("0") ? number.substring(1) : number);
        }
        if (digits.isEmpty() || digits.length() > E164_MAX_DIGITS
            || !digits.chars().allMatch(c -> c >= '0' && c <= '9')) {
            return null;
        }
        return "+" + digits;
    }
}
