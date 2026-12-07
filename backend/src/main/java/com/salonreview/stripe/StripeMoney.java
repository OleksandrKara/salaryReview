package com.salonreview.stripe;

import java.math.BigDecimal;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/** Stripe amounts are integer cents; this is how they are written for people. */
public final class StripeMoney {

    static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d, yyyy", Locale.US);

    private StripeMoney() {
    }

    public static String format(long cents, String currency) {
        BigDecimal value = BigDecimal.valueOf(cents, 2);
        String pattern = cents % 100 == 0 ? "#,##0" : "#,##0.00";
        String number = new DecimalFormat(pattern, DecimalFormatSymbols.getInstance(Locale.US)).format(value);
        return currency == null || "usd".equalsIgnoreCase(currency) ? "$" + number
                : number + " " + currency.toUpperCase(Locale.ROOT);
    }

    public static String day(Instant at) {
        return DAY.format(at.atZone(ZONE));
    }
}
