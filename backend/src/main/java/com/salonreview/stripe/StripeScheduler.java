package com.salonreview.stripe;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class StripeScheduler {

    private final StripeInvoiceService invoices;

    public StripeScheduler(StripeInvoiceService invoices) {
        this.invoices = invoices;
    }

    @Scheduled(cron = "35 */15 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "stripeInvoiceStatus", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void checkStatus() {
        invoices.pollOpen();
    }
}
