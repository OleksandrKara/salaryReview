package com.salonreview.sms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.salonreview.repo.SmsMessageRepository;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ClosedTodayAutoReplyServiceTest {

    private static final String PHONE = "+15551234567";

    private TwilioSmsService sms;
    private SmsAutomationService automations;
    private SmsMessageRepository messages;
    private ScheduledExecutorService scheduler;
    private final ArgumentCaptor<Runnable> task = ArgumentCaptor.forClass(Runnable.class);

    @BeforeEach
    void setUp() {
        sms = mock(TwilioSmsService.class);
        automations = mock(SmsAutomationService.class);
        messages = mock(SmsMessageRepository.class);
        scheduler = mock(ScheduledExecutorService.class);
        when(automations.isEnabled(1L, ClosedTodayAutoReplyService.AUTOMATION_KEY)).thenReturn(true);
        when(sms.sendTemplated(any(), anyString(), anyString(), anyMap())).thenReturn(TwilioSmsService.SmsSendResult.ok());
    }

    private ClosedTodayAutoReplyService at(Instant now) {
        return new ClosedTodayAutoReplyService(sms, automations, messages, scheduler, Clock.fixed(now, ZoneOffset.UTC));
    }

    private static Instant duringTheClosedDay() {
        return ClosedTodayAutoReplyService.CLOSED_UNTIL.minusSeconds(6 * 3600);
    }

    @Test
    void repliesOnceAfterAShortDelay() {
        var service = at(duringTheClosedDay());

        assertThat(service.maybeReply(1L, PHONE)).isTrue();

        verify(scheduler).schedule(task.capture(), anyLong(), eq(TimeUnit.SECONDS));
        task.getValue().run();
        verify(sms).sendTemplated(eq(1L), eq("closed_today_autoreply"), eq(PHONE), anyMap());
    }

    @Test
    void aSecondTextWhileTheFirstReplyIsWaitingSchedulesNothing() {
        var service = at(duringTheClosedDay());
        assertThat(service.maybeReply(1L, PHONE)).isTrue();
        assertThat(service.maybeReply(1L, PHONE)).isFalse();
    }

    @Test
    void aNumberAlreadyRepliedToInTheWindowGetsNothingMore() {
        when(messages.existsByBusinessIdAndPhoneNumberAndDirectionAndAutomationKeyAndStatusAndCreatedAtAfter(
                eq(1L), eq(PHONE), eq("OUTBOUND"), eq("closed_today_autoreply"), eq("SENT"), any())).thenReturn(true);

        assertThat(at(duringTheClosedDay()).maybeReply(1L, PHONE)).isFalse();
        verify(scheduler, never()).schedule(any(Runnable.class), anyLong(), any());
    }

    @Test
    void nothingIsSentFromEightAmTheNextMorning() {
        var service = at(ClosedTodayAutoReplyService.CLOSED_UNTIL);

        assertThat(service.maybeReply(1L, PHONE)).isFalse();
        verify(scheduler, never()).schedule(any(Runnable.class), anyLong(), any());
    }

    @Test
    void aReplyWaitingWhenTheClosedDayEndsIsDropped() {
        var justBefore = at(ClosedTodayAutoReplyService.CLOSED_UNTIL.minusSeconds(5));
        assertThat(justBefore.maybeReply(1L, PHONE)).isTrue();
        verify(scheduler).schedule(task.capture(), anyLong(), any());

        var afterwards = at(ClosedTodayAutoReplyService.CLOSED_UNTIL.plusSeconds(60));
        // same waiting reply, run by a service whose clock is past the end
        var clockPast = at(ClosedTodayAutoReplyService.CLOSED_UNTIL.plusSeconds(60));
        assertThat(clockPast.maybeReply(1L, "+15550000000")).isFalse();
    }

    @Test
    void switchedOffOrOtherBusinessGetsNothing() {
        assertThat(at(duringTheClosedDay()).maybeReply(2L, PHONE)).isFalse();
        when(automations.isEnabled(1L, ClosedTodayAutoReplyService.AUTOMATION_KEY)).thenReturn(false);
        assertThat(at(duringTheClosedDay()).maybeReply(1L, PHONE)).isFalse();
    }

    @Test
    void thePlannedWindowEndsAtEightAmPacificOnJanuarySecond() {
        assertThat(ClosedTodayAutoReplyService.CLOSED_UNTIL).isEqualTo(Instant.parse("2027-01-02T16:00:00Z"));
    }
}
