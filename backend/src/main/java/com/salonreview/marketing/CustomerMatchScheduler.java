package com.salonreview.marketing;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Nightly Customer Match preparation. Off by default ({@code app.customer-match.enabled=true} turns it on). With no real
 * upload wired in it only counts what would go out and does not mark anything as sent, so it can be run any time without effect.
 */
@Component
@ConditionalOnProperty(prefix = "app.customer-match", name = "enabled", havingValue = "true")
public class CustomerMatchScheduler {

    private static final Logger log = LoggerFactory.getLogger(CustomerMatchScheduler.class);

    private final CustomerMatchService service;
    private final long businessId;

    public CustomerMatchScheduler(CustomerMatchService service, @Value("${app.customer-match.business-id:2}") long businessId) {
        this.service = service;
        this.businessId = businessId;
    }

    @Scheduled(cron = "0 30 4 * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "customerMatchPrepare", lockAtMostFor = "PT30M", lockAtLeastFor = "PT1M")
    public void tick() {
        try {
            CustomerMatchService.Plan p = service.plan(businessId, CustomerMatchService.LIST_CLIENTS);
            log.info("Customer Match (dry run, nothing sent) list {}: +{} emails, +{} phones, -{} emails, -{} phones",
                    p.listKey(), p.addEmails().size(), p.addPhones().size(), p.removeEmails().size(), p.removePhones().size());
        } catch (RuntimeException e) {
            log.warn("Customer Match preparation failed: {}", e.toString());
        }
    }
}
