package com.salonreview.sms;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * Whether clients are put into the Square discount groups so that Square's automatic pricing rule takes the promo off at
 * checkout. Off since 2026-12-17: the rule gives the fixed amount once per line item, so a visit with a service and two
 * extensions got $30 instead of $10 (see PromoVisitDayEnrollmentService). While it is off, managers apply the one
 * order-level discount by hand, which Square allocates correctly.
 */
@Component
public class PromoAutoDiscountSwitch {

    private final boolean enabled;

    public PromoAutoDiscountSwitch(@Value("${app.promo-auto-discount.enabled:false}") boolean enabled) {
        this.enabled = enabled;
    }

    public boolean enabled() {
        return enabled;
    }
}
