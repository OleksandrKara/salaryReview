package com.salonreview.signnow;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AgreementScheduler {

    private final AgreementService agreements;
    private final AgreementTrialService trials;
    private final AgreementReminderService reminders;

    public AgreementScheduler(AgreementService agreements, AgreementTrialService trials, AgreementReminderService reminders) {
        this.agreements = agreements;
        this.trials = trials;
        this.reminders = reminders;
    }

    @Scheduled(cron = "50 */15 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "signNowUnsignedReminder", lockAtMostFor = "PT10M", lockAtLeastFor = "PT30S")
    public void remindUnsigned() {
        reminders.remindUnsigned();
    }

    @Scheduled(cron = "20 */5 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "signNowAgreementStatus", lockAtMostFor = "PT4M", lockAtLeastFor = "PT30S")
    public void checkStatus() {
        agreements.pollOpen();
    }

    @Scheduled(cron = "40 * * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "signNowAgreementTrial", lockAtMostFor = "PT4M", lockAtLeastFor = "PT10S")
    public void runTrials() {
        trials.runQueued();
    }
}
