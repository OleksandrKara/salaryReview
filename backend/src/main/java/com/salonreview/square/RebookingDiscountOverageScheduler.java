package com.salonreview.square;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RebookingDiscountOverageScheduler {

    private static final Logger log = LoggerFactory.getLogger(RebookingDiscountOverageScheduler.class);

    private final RebookingDiscountOverageService service;

    public RebookingDiscountOverageScheduler(RebookingDiscountOverageService service) {
        this.service = service;
    }

    @Scheduled(cron = "0 */5 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "rebookingDiscountOverage", lockAtMostFor = "PT4M", lockAtLeastFor = "PT20S")
    public void tick() {
        try {
            int n = service.run();
            if (n > 0) log.info("Rebooking discount overage alerts sent: {}", n);
        } catch (RuntimeException e) {
            log.warn("Rebooking discount overage check failed: {}", e.toString());
        }
    }
}
