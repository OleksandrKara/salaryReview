package com.salonreview.signnow;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class AgreementScheduler {

    private final AgreementService agreements;
    private final AgreementTrialService trials;

    public AgreementScheduler(AgreementService agreements, AgreementTrialService trials) {
        this.agreements = agreements;
        this.trials = trials;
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
