package com.salonreview.sms;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class PromoPaymentAlertScheduler {

    private static final Logger log = LoggerFactory.getLogger(PromoPaymentAlertScheduler.class);

    private final PromoPaymentAlertService service;

    public PromoPaymentAlertScheduler(PromoPaymentAlertService service) {
        this.service = service;
    }

    @Scheduled(cron = "0 */2 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "promoPaymentAlert", lockAtMostFor = "PT90S", lockAtLeastFor = "PT20S")
    public void tick() {
        try {
            int n = service.run();
            if (n > 0) log.info("Promo payment alerts sent: {}", n);
        } catch (RuntimeException e) {
            log.warn("Promo payment alert check failed: {}", e.toString());
        }
    }
}
