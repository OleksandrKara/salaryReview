package com.salonreview.stripe;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class StripeScheduler {

    private final StripeInvoiceService invoices;

    private final StripeReminderService reminders;
    private final BalanceDueReminderService balances;

    public StripeScheduler(StripeInvoiceService invoices, StripeReminderService reminders, BalanceDueReminderService balances) {
        this.reminders = reminders;
        this.invoices = invoices;
        this.balances = balances;
    }

    @Scheduled(cron = "10 0 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "stripeBalanceDueReminder", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void remindBalances() {
        balances.remindBalances();
    }

    @Scheduled(cron = "35 */15 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "stripeInvoiceStatus", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void checkStatus() {
        invoices.pollOpen();
    }

    @Scheduled(cron = "5 */15 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "stripeUnpaidReminder", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void remindUnpaid() {
        reminders.remindUnpaid();
    }
}
