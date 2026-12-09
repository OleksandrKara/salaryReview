package com.salonreview.sms;

import java.util.regex.Pattern;

/**
 * Keeps automated texts in the plain GSM alphabet. One emoji, curly quote or long dash makes the whole text Unicode, which
 * Twilio splits into 70 character parts instead of 160: the same words cost about twice as much. Templates are written
 * without them; this is the safety net for a template edited by hand.
 */
public final class SmsText {

    private SmsText() {
    }

    // Pictographs, symbols and the invisible characters that join or style them.
    private static final Pattern EMOJI = Pattern.compile("[\\x{1F000}-\\x{1FAFF}\\x{2600}-\\x{27BF}\\x{2B00}-\\x{2BFF}\\x{FE0F}\\x{200D}\\x{20E3}]+");

    /** The text with emoji removed (the sentence stays whole) and typographic characters made plain. */
    public static String plain(String text) {
        if (text == null) return null;
        String s = text
                .replace('‘', '\'').replace('’', '\'').replace('“', '"').replace('”', '"')
                .replace("…", "...").replace(' ', ' ')
                .replace(" — ", ", ").replace(" – ", ", ").replace("—", "-").replace("–", "-");
        // An emoji after a sentence end just goes; after a word it leaves a full stop so the sentences stay apart.
        s = Pattern.compile("([!.?])\\s*" + EMOJI.pattern()).matcher(s).replaceAll("$1");
        s = Pattern.compile("\\s*" + EMOJI.pattern() + "(?![.!?,])").matcher(s).replaceAll(".");
        s = Pattern.compile("\\s*" + EMOJI.pattern()).matcher(s).replaceAll("");
        return s.replaceAll("[ \\t]{2,}", " ").strip();
    }

    /** True when the text has a character outside the GSM alphabet, so it is sent as Unicode. */
    public static boolean needsUnicode(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            if (GSM.indexOf(text.charAt(i)) < 0) return true;
        }
        return false;
    }

    private static final String GSM = "@£$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞÆæßÉ"
            + " !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§¿abcdefghijklmnopqrstuvwxyzäöñüà"
            + "^{}\\[~]|€";

    /** Number of parts Twilio bills for the text. */
    public static int segments(String text) {
        if (text == null || text.isEmpty()) return 0;
        int length = text.codePointCount(0, text.length());
        if (needsUnicode(text)) return length <= 70 ? 1 : (int) Math.ceil(length / 67.0);
        return length <= 160 ? 1 : (int) Math.ceil(length / 153.0);
    }
}
