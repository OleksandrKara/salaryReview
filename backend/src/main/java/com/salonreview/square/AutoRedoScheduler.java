package com.salonreview.square;

import com.salonreview.domain.SquareConnection;
import com.salonreview.repo.SquareConnectionRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Records redos on the Redos page for every connected business, so nobody has to enter them by hand. */
@Component
public class AutoRedoScheduler {

    private static final Logger log = LoggerFactory.getLogger(AutoRedoScheduler.class);

    private final AutoRedoService service;
    private final SquareConnectionRepository connections;

    public AutoRedoScheduler(AutoRedoService service, SquareConnectionRepository connections) {
        this.service = service;
        this.connections = connections;
    }

    @Scheduled(cron = "0 17 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "autoRedoRecord", lockAtMostFor = "PT20M", lockAtLeastFor = "PT1M")
    public void tick() {
        for (SquareConnection c : connections.findAll()) {
            try {
                int n = service.recordMissing(c.getBusinessId());
                if (n > 0) log.info("Auto redo: {} recorded for business {}", n, c.getBusinessId());
            } catch (RuntimeException e) {
                log.warn("Auto redo failed for business {}: {}", c.getBusinessId(), e.toString());
            }
        }
    }
}
