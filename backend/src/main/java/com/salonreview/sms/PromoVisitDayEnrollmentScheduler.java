package com.salonreview.sms;

import com.salonreview.domain.TwilioSmsConfig;
import com.salonreview.repo.TwilioSmsConfigRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;

/** Runs {@link PromoVisitDayEnrollmentService} every two minutes, so a booking made or moved onto today is picked up well before checkout. */
@Component
public class PromoVisitDayEnrollmentScheduler {

    private static final Logger log = LoggerFactory.getLogger(PromoVisitDayEnrollmentScheduler.class);

    private final PromoVisitDayEnrollmentService service;
    private final TwilioSmsConfigRepository twilioConfigs;

    public PromoVisitDayEnrollmentScheduler(PromoVisitDayEnrollmentService service, TwilioSmsConfigRepository twilioConfigs) {
        this.service = service;
        this.twilioConfigs = twilioConfigs;
    }

    @Scheduled(fixedDelay = 120_000, initialDelay = 25_000)
    @SchedulerLock(name = "PromoVisitDayEnrollmentScheduler_enrollToday", lockAtLeastFor = "PT10S", lockAtMostFor = "PT3M")
    public void enrollToday() {
        for (TwilioSmsConfig config : twilioConfigs.findAll()) {
            try {
                service.enrollToday(config.getBusinessId(), Instant.now());
            } catch (RuntimeException e) {
                log.warn("Promo visit-day enrollment skipped for business {} (retried next run): {}", config.getBusinessId(), e.getMessage());
            }
        }
    }
}
