package com.salonreview.email;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Splits a received text into what the client wrote now and what came along: quoted history, signature, footer. */
public record ReplyText(String reply, String quoted) {

    private static final Pattern QUOTE_HEADER = Pattern.compile(
            "(?m)^(On .{0,200}(\\n.{0,200})?wrote:\\s*$|-{3,} ?Original Message ?-{3,}|-{5,} ?Forwarded message ?-{5,}"
                    + "|_{10,}\\s*$|From: .+\\n(Sent|Date): |El .{0,200}escribi[oó]:\\s*$|.{0,200}(написал|писал)(\\(а\\)|а)?:\\s*$)");
    /** One-line footers added by mail apps, and the start of legal boilerplate. */
    private static final Pattern FOOTER = Pattern.compile("(?im)^(--\\s?$|Sent from (my |Yahoo|AOL|Outlook|Mail for|Proton)"
            + "|Get Outlook for |Sent via |Enviado desde mi |Отправлено (с|из) |CONFIDENTIALITY (NOTICE|WARNING)"
            + "|This (e-?mail|message)( and any (attachments|files))? (is|are|may contain) (strictly )?(confidential|privileged))");
    /** A signature longer than this is more likely part of the letter. */
    private static final int MAX_FOOTER_LINES = 20;

    public static ReplyText split(String body) {
        String text = body.replace("\r\n", "\n").replace('\r', '\n').strip();
        String reply = text;
        String quoted = "";
        Matcher header = QUOTE_HEADER.matcher(text);
        if (header.find()) {
            if (header.start() > 0) {
                reply = text.substring(0, header.start()).strip();
                quoted = text.substring(header.start()).strip();
            } else {
                // The client answered under the quote.
                List<String> own = new ArrayList<>();
                List<String> old = new ArrayList<>();
                for (String line : text.substring(header.end()).split("\n", -1)) {
                    (line.startsWith(">") ? old : own).add(line);
                }
                String answer = String.join("\n", own).strip();
                if (!answer.isEmpty() && !old.isEmpty()) {
                    reply = answer;
                    quoted = (header.group() + "\n" + String.join("\n", old)).strip();
                }
            }
        } else {
            Matcher tail = Pattern.compile("(\\n>.*|\\n(?=\\n>))+\\s*$").matcher(text);
            if (tail.find()) {
                reply = text.substring(0, tail.start()).strip();
                quoted = text.substring(tail.start()).strip();
            }
        }
        // Quoted lines right above the header belong to the history too.
        Matcher trailing = Pattern.compile("(\\n>.*)+$").matcher(reply);
        if (trailing.find()) {
            quoted = (reply.substring(trailing.start()).strip() + "\n" + quoted).strip();
            reply = reply.substring(0, trailing.start()).strip();
        }
        Matcher footer = FOOTER.matcher(reply);
        if (footer.find() && footer.start() > 0 && reply.substring(footer.start()).lines().count() <= MAX_FOOTER_LINES) {
            quoted = (reply.substring(footer.start()).strip() + "\n\n" + quoted).strip();
            reply = reply.substring(0, footer.start()).strip();
        }
        return reply.isEmpty() ? new ReplyText(text, "") : new ReplyText(reply, quoted);
    }
}
