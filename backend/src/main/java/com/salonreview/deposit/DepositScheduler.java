package com.salonreview.deposit;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DepositScheduler {

    private final DepositReminderService reminders;

    public DepositScheduler(DepositReminderService reminders) {
        this.reminders = reminders;
    }

    @Scheduled(cron = "20 */15 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "depositInvoiceReminders", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void remind() {
        reminders.remindAll();
    }
}
