package com.salonreview.sms;

import com.salonreview.repo.SmsMessageRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * "We are closed today" reply to every incoming text, for one day only (owner 2026-01-01: the team is off until
 * 8 AM the next morning). Each number gets it once: a second, third or "thanks" text never triggers another.
 *
 * <p>Self-expiring: it answers nothing from {@link #CLOSED_UNTIL} on, whatever the switch says, and it is also an
 * ordinary automation (key {@value #AUTOMATION_KEY}) that can be switched off on the automations page. Never throws:
 * the inbound webhook must finish logging and alerting staff whatever happens here.
 */
@Service
public class ClosedTodayAutoReplyService {

    public static final String AUTOMATION_KEY = "closed_today_autoreply";
    public static final String TEMPLATE_KEY = "closed_today_autoreply";

    /** The team is back and online at 8 AM Pacific on January 2nd, 2027. After this the service does nothing. */
    static final Instant CLOSED_UNTIL = LocalDateTime.of(2027, 1, 2, 8, 0).atZone(ZoneId.of("America/Los_Angeles")).toInstant();
    /** One reply per number in the whole closed day. */
    static final Instant WINDOW_START = CLOSED_UNTIL.minus(24, java.time.temporal.ChronoUnit.HOURS);

    private static final Logger log = LoggerFactory.getLogger(ClosedTodayAutoReplyService.class);

    static final int MIN_DELAY_SECONDS = 15;
    static final int MAX_DELAY_SECONDS = 30;

    private final TwilioSmsService smsService;
    private final SmsAutomationService automationService;
    private final SmsMessageRepository messages;
    private final ScheduledExecutorService scheduler;
    private final java.time.Clock clock;
    /** Numbers with a reply waiting to go out, so two quick texts do not schedule two replies. */
    private final Set<String> pending = ConcurrentHashMap.newKeySet();

    @org.springframework.beans.factory.annotation.Autowired
    public ClosedTodayAutoReplyService(TwilioSmsService smsService, SmsAutomationService automationService,
                                       SmsMessageRepository messages) {
        this(smsService, automationService, messages, Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "closed-today-autoreply");
            t.setDaemon(true);
            return t;
        }), java.time.Clock.systemUTC());
    }

    ClosedTodayAutoReplyService(TwilioSmsService smsService, SmsAutomationService automationService,
                                SmsMessageRepository messages, ScheduledExecutorService scheduler, java.time.Clock clock) {
        this.smsService = smsService;
        this.automationService = automationService;
        this.messages = messages;
        this.scheduler = scheduler;
        this.clock = clock;
    }

    /** Schedules the reply if this number has not had it yet; returns whether one was scheduled. */
    public boolean maybeReply(Long businessId, String from) {
        try {
            if (!shouldSend(businessId, from) || !pending.add(businessId + ":" + from)) return false;
            long delay = ThreadLocalRandom.current().nextInt(MIN_DELAY_SECONDS, MAX_DELAY_SECONDS + 1);
            scheduler.schedule(() -> send(businessId, from), delay, TimeUnit.SECONDS);
            return true;
        } catch (RuntimeException e) {
            log.warn("Closed-today auto-reply could not be scheduled, staff still alerted: {}", e.toString());
            return false;
        }
    }

    /** Checked when the text arrives and again when the delay is over. */
    private boolean shouldSend(Long businessId, String from) {
        Instant now = clock.instant();
        return now.isBefore(CLOSED_UNTIL)
                && automationService.isEnabled(businessId, AUTOMATION_KEY)
                && !messages.existsByBusinessIdAndPhoneNumberAndDirectionAndAutomationKeyAndStatusAndCreatedAtAfter(
                        businessId, from, "OUTBOUND", AUTOMATION_KEY, "SENT", WINDOW_START);
    }

    private void send(Long businessId, String from) {
        try {
            if (!shouldSend(businessId, from)) return;
            if (smsService.sendTemplated(businessId, TEMPLATE_KEY, from, Map.of()).sent()) {
                log.info("Closed-today auto-reply sent for business {}", businessId);
            }
        } catch (RuntimeException e) {
            log.warn("Closed-today auto-reply failed, staff still alerted: {}", e.toString());
        } finally {
            pending.remove(businessId + ":" + from);
        }
    }
}
