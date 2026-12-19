package com.salonreview.square;

import com.salonreview.domain.SquareConnection;
import com.salonreview.repo.SquareConnectionRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Reads Square refunds for every connected business every few minutes. */
@Component
public class SquareRefundScheduler {

    private static final Logger log = LoggerFactory.getLogger(SquareRefundScheduler.class);

    private final SquareRefundService service;
    private final SquareConnectionRepository connections;

    public SquareRefundScheduler(SquareRefundService service, SquareConnectionRepository connections) {
        this.service = service;
        this.connections = connections;
    }

    @Scheduled(cron = "0 */3 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "squareRefundSync", lockAtMostFor = "PT4M", lockAtLeastFor = "PT30S")
    public void tick() {
        for (SquareConnection c : connections.findAll()) {
            try {
                int n = service.sync(c.getBusinessId());
                if (n > 0) log.info("Square refunds: {} new for business {}", n, c.getBusinessId());
            } catch (RuntimeException e) {
                log.warn("Square refund sync failed for business {}: {}", c.getBusinessId(), e.toString());
            }
        }
    }
}
