package com.salonreview.email;

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Every two minutes, on one replica at a time. */
@Component
public class EmailInboxPoller {

    private final EmailInboxService inbox;

    public EmailInboxPoller(EmailInboxService inbox) {
        this.inbox = inbox;
    }

    @Scheduled(cron = "40 */2 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "EmailInboxPoller_poll", lockAtLeastFor = "PT30S", lockAtMostFor = "PT10M")
    public void poll() {
        inbox.pollAll();
    }
}
