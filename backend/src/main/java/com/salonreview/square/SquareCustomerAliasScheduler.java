package com.salonreview.square;

import com.salonreview.domain.SquareConnection;
import com.salonreview.repo.SquareConnectionRepository;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Keeps {@code square_customer_alias} current: a few hundred unknown customer ids per business every 10 minutes. */
@Component
public class SquareCustomerAliasScheduler {

    private static final Logger log = LoggerFactory.getLogger(SquareCustomerAliasScheduler.class);
    private static final int BATCH = 300;

    private final SquareCustomerAliasService aliases;
    private final SquareConnectionRepository connections;

    public SquareCustomerAliasScheduler(SquareCustomerAliasService aliases, SquareConnectionRepository connections) {
        this.aliases = aliases;
        this.connections = connections;
    }

    @Scheduled(cron = "0 3/10 * * * *", zone = "America/Los_Angeles")
    @SchedulerLock(name = "SquareCustomerAliasScheduler_resolve", lockAtLeastFor = "PT30S", lockAtMostFor = "PT10M")
    public void resolve() {
        for (SquareConnection connection : connections.findAll()) {
            try {
                aliases.resolveMissing(connection.getBusinessId(), BATCH);
            } catch (RuntimeException e) {
                log.warn("Square customer alias sweep failed for business {} (retried next run): {}",
                        connection.getBusinessId(), e.toString());
            }
        }
    }
}
