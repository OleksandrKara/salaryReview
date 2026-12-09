package com.salonreview.email;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/** Syntax check plus the junk addresses people type into forms to get past a required field. */
public final class EmailAddresses {

    private static final Pattern VALID = Pattern.compile(
            "[a-z0-9!#$%&'*+/=?^_`{|}~-]+(\\.[a-z0-9!#$%&'*+/=?^_`{|}~-]+)*@([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z]{2,24}");
    private static final Set<String> JUNK_DOMAINS = Set.of("example.com", "example.org", "example.net", "test.com", "test.test",
            "none.com", "noemail.com", "no.com", "email.com.com", "mailinator.com", "guerrillamail.com", "10minutemail.com",
            "yopmail.com", "tempmail.com", "temp-mail.org", "gmail.con", "gmail.co", "gmial.com", "gmai.com", "gmail.cm",
            "yahoo.con", "hotmail.con", "icloud.con");
    private static final Set<String> JUNK_LOCAL = Set.of("test", "none", "noemail", "na", "no", "noreply", "no-reply",
            "donotreply", "do-not-reply", "mailer-daemon", "postmaster", "asdf", "qwerty");

    private EmailAddresses() {
    }

    /** Trimmed and lower-cased, or null for blank. */
    public static String normalize(String raw) {
        if (raw == null || raw.isBlank()) return null;
        return raw.trim().toLowerCase(Locale.ROOT);
    }

    public static boolean isSyntaxValid(String address) {
        return address != null && address.length() <= 254 && VALID.matcher(address).matches();
    }

    /** Why mail must not go to this (normalized) address, or null when it is fine. */
    public static String problem(String address) {
        if (!isSyntaxValid(address)) return "This does not look like an email address";
        int at = address.indexOf('@');
        if (JUNK_DOMAINS.contains(address.substring(at + 1)) || JUNK_LOCAL.contains(address.substring(0, at))) {
            return "This address looks fake or mistyped, please check it with the client";
        }
        return null;
    }
}
