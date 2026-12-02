package com.salonreview.marketing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.salonreview.domain.Business;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.repo.BusinessRepository;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** Clients who book or rebook must land in BOOKED, never linger in NEW; runs on a real Postgres and rolls back. */
@SpringBootTest
@Transactional
class LeadAutoBookTest {

    private static final String CONSULT = "CONSULT_VAR";

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;
    private LeadFollowUpService service;
    private long b;

    @BeforeEach
    void setUp() {
        b = businesses.save(Business.builder().name("AutoBook").shortCode("ab-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        LeadIntakeService intake = mock(LeadIntakeService.class);
        when(intake.enabledBusinesses()).thenReturn(Set.of(b));
        ConsultationCatalog catalog = mock(ConsultationCatalog.class);
        when(catalog.ids(b)).thenReturn(Set.of(CONSULT));
        CurrentBusinessContext ctx = mock(CurrentBusinessContext.class);
        when(ctx.id()).thenReturn(b);
        service = new LeadFollowUpService(jdbc, ctx, null, null, null, intake, catalog, null, null, null, null, null, "https://x");
    }

    private long lead(String phone, String status, String customer, String createdAgo, boolean legacy) {
        return jdbc.queryForObject("""
                INSERT INTO lead_intake (business_id, channel, source, phone_number, outcome, status, square_customer_id, created_at, legacy)
                VALUES (?, 'Form', 'Other', ?, 'MATCHED', ?, ?, now() - ?::interval, ?) RETURNING id
                """, Long.class, b, phone, status, customer, createdAgo, legacy);
    }

    private void booking(String customer, String status, String variation, String createdAgo, String startsIn) {
        jdbc.update("""
                INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, created_at, appointment_segments_json)
                VALUES (?, ?, ?, ?, now() + ?::interval, now() - ?::interval, ?::jsonb)
                """, b, "BK" + System.nanoTime(), customer, status, startsIn, createdAgo,
                "[{\"serviceVariationId\":\"" + variation + "\"}]");
    }

    private String status(long id) {
        return jdbc.queryForObject("SELECT status FROM lead_intake WHERE id = ?", String.class, id);
    }

    @Test
    void newLeadWithFreshProcedureBookingBecomesBooked() {
        long id = lead("+16195550001", "NEW", "C1", "10 minutes", false);
        booking("C1", "ACCEPTED", "PROC", "2 minutes", "3 days");
        assertThat(service.autoBook()).isEqualTo(1);
        assertThat(status(id)).isEqualTo("BOOKED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lead_events WHERE lead_id = ? AND text = 'BOOKED'", Integer.class, id)).isEqualTo(1);
    }

    @Test
    void rebookOfLostOrContactedLeadMovesToBookedButOldFutureVisitDoesNotReviveLost() {
        long lost = lead("+16195550002", "LOST", "C2", "5 days", false);
        long contacted = lead("+16195550003", "CONTACTED", "C3", "5 days", false);
        long oldLost = lead("+16195550004", "LOST", "C4", "5 days", false);
        booking("C2", "ACCEPTED", "PROC", "1 hour", "10 days");
        booking("C3", "ACCEPTED", "PROC", "1 hour", "10 days");
        booking("C4", "ACCEPTED", "PROC", "40 days", "10 days");
        service.autoBook();
        assertThat(status(lost)).isEqualTo("BOOKED");
        assertThat(status(contacted)).isEqualTo("BOOKED");
        assertThat(status(oldLost)).isEqualTo("LOST");
    }

    @Test
    void consultationsAndCancelledBookingsDoNotBook() {
        long consult = lead("+16195550005", "NEW", "C5", "1 hour", false);
        long cancelled = lead("+16195550006", "NEW", "C6", "1 hour", false);
        booking("C5", "ACCEPTED", CONSULT, "1 minute", "2 days");
        booking("C6", "CANCELLED_BY_CUSTOMER", "PROC", "1 minute", "2 days");
        service.autoBook();
        assertThat(status(consult)).isEqualTo("NEW");
        assertThat(status(cancelled)).isEqualTo("NEW");
    }

    @Test
    void archivedClientWhoBooksNowLeavesArchiveButStaleBookingKeepsThemThere() {
        long fresh = lead("+16195550007", "OUTDATED", "C7", "900 days", true);
        long stale = lead("+16195550008", "OUTDATED", "C8", "900 days", true);
        booking("C7", "ACCEPTED", "PROC", "30 minutes", "6 days");
        booking("C8", "ACCEPTED", "PROC", "200 days", "6 days");
        service.autoBook();
        assertThat(status(fresh)).isEqualTo("BOOKED");
        assertThat(status(stale)).isEqualTo("OUTDATED");
    }

    @Test
    void bookingWebhookBooksOnlyThatCustomerImmediately() {
        long mine = lead("+16195550009", "NEW", "C9", "10 minutes", false);
        long other = lead("+16195550010", "NEW", "C10", "10 minutes", false);
        booking("C9", "ACCEPTED", "PROC", "1 minute", "4 days");
        booking("C10", "ACCEPTED", "PROC", "1 minute", "4 days");
        assertThat(service.autoBookCustomer(b, "C9")).isEqualTo(1);
        assertThat(status(mine)).isEqualTo("BOOKED");
        assertThat(status(other)).isEqualTo("NEW");
        assertThat(service.autoBookCustomer(b, null)).isZero();
    }

    @Test
    void restoredArchiveLeadWithAnyVisitBooksButReturningTouchKeepsItNew() {
        long visited = lead("+16195550011", "NEW", "C11", "20 days", true);
        long never = lead("+16195550012", "NEW", "C12", "20 days", true);
        long touched = lead("+16195550013", "NEW", "C13", "20 days", true);
        booking("C11", "ACCEPTED", "PROC", "19 days", "-18 days");
        booking("C12", "CANCELLED_BY_CUSTOMER", "PROC", "19 days", "-18 days");
        booking("C13", "ACCEPTED", "PROC", "19 days", "-18 days");
        jdbc.update("""
                INSERT INTO lead_intake (business_id, channel, source, phone_number, outcome, status, square_customer_id, created_at)
                VALUES (?, 'Call', 'Direct', '+16195550013', 'MATCHED', 'NEW', 'C13', now() - interval '1 day')
                """, b);
        service.autoBook();
        assertThat(status(visited)).isEqualTo("BOOKED");
        assertThat(status(never)).isEqualTo("NEW");
        assertThat(status(touched)).isEqualTo("NEW");
    }

    @Test
    void lastVisitIsTrackedOnlyForNailsAndSkipsClientsWithAnUpcomingVisit() {
        long old = lead("+16195550031", "NEW", "C31", "100 days", false);
        long upcoming = lead("+16195550032", "NEW", "C32", "100 days", false);
        long consultOnly = lead("+16195550033", "NEW", "C33", "100 days", false);
        booking("C31", "ACCEPTED", "PROC", "100 days", "-90 days");
        booking("C32", "ACCEPTED", "PROC", "100 days", "-90 days");
        booking("C32", "ACCEPTED", "PROC", "1 day", "5 days");
        booking("C33", "ACCEPTED", CONSULT, "100 days", "-90 days");
        assertThat(service.listFor(b, null)).extracting(LeadFollowUpService.LeadView::lastVisitAt).containsOnlyNulls();
        LeadFollowUpService nails = org.mockito.Mockito.spy(service);
        org.mockito.Mockito.doReturn(true).when(nails).tracksLastVisit(b);
        var rows = nails.listFor(b, null).stream().collect(java.util.stream.Collectors.toMap(LeadFollowUpService.LeadView::id, v -> java.util.Optional.ofNullable(v.lastVisitAt())));
        assertThat(rows.get(old)).isPresent();
        assertThat(rows.get(upcoming)).isEmpty();
        assertThat(rows.get(consultOnly)).isEmpty();
    }

    @Test
    void lapsedClientsComeBackAsCallbacksOnceAndOnlyANewBookingBooksThemAgain() {
        long lapsed = lead("+16195550041", "BOOKED", "C41", "100 days", false);
        long recent = lead("+16195550042", "BOOKED", "C42", "100 days", false);
        long upcoming = lead("+16195550043", "BOOKED", "C43", "100 days", false);
        booking("C41", "ACCEPTED", "PROC", "99 days", "-40 days");
        booking("C42", "ACCEPTED", "PROC", "99 days", "-10 days");
        booking("C43", "ACCEPTED", "PROC", "99 days", "-40 days");
        booking("C43", "ACCEPTED", "PROC", "1 day", "5 days");
        LeadFollowUpService nails = org.mockito.Mockito.spy(service);
        org.mockito.Mockito.doReturn(true).when(nails).tracksLastVisit(b);

        assertThat(nails.reopenLapsed(b, java.time.Instant.now())).isEqualTo(1);
        assertThat(status(lapsed)).isEqualTo("CONTACTED");
        assertThat(status(recent)).isEqualTo("BOOKED");
        assertThat(status(upcoming)).isEqualTo("BOOKED");
        assertThat(jdbc.queryForObject("SELECT callback_at IS NOT NULL AND callback_reminded FROM lead_intake WHERE id = ?", Boolean.class, lapsed)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lead_events WHERE lead_id = ? AND type = 'LAPSED'", Integer.class, lapsed)).isEqualTo(1);

        nails.autoBook();
        assertThat(status(lapsed)).isEqualTo("CONTACTED");
        assertThat(nails.reopenLapsed(b, java.time.Instant.now())).isZero();

        booking("C41", "ACCEPTED", "PROC", "0 seconds", "3 days");
        nails.autoBook();
        assertThat(status(lapsed)).isEqualTo("BOOKED");
    }

    private static final java.time.ZoneId PT = java.time.ZoneId.of("America/Los_Angeles");

    private int open(long lead) {
        return jdbc.queryForObject("SELECT count(*) FROM lead_reminders WHERE lead_id = ? AND done_at IS NULL", Integer.class, lead);
    }

    @Test
    void handledOutsideSmsLogsAContactWithoutChangingAnythingElse() {
        long booked = lead("+33782751771", "BOOKED", null, "3 days", false);

        service.markHandled(booked, "tester");

        assertThat(status(booked)).isEqualTo("BOOKED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lead_events WHERE lead_id = ? AND type = 'CALL' AND text = 'Handled outside SMS'", Integer.class, booked)).isEqualTo(1);
        assertThat(open(booked)).isZero();
    }

    @Test
    void reachedOutDefaultsToTwoDaysAt9amPacificResetsAttemptsAndCompletesDueReminders() {
        long fresh = lead("+16195550051", "NEW", null, "3 days", false);
        service.recordAttempt(fresh, "CALL", "tester");
        service.recordAttempt(fresh, "CALL", "tester");
        jdbc.update("UPDATE lead_reminders SET due_at = now() - interval '1 hour' WHERE lead_id = ?", fresh);
        jdbc.update("UPDATE lead_events SET created_at = now() - interval '2 hours' WHERE lead_id = ? AND type = 'ATTEMPT'", fresh);
        assertThat(service.find(fresh).attempts()).isEqualTo(2);

        service.reachedOut(fresh, null, "tester");
        var after = service.find(fresh);
        assertThat(after.status()).isEqualTo("CONTACTED");
        assertThat(after.attempts()).isZero();
        assertThat(after.closeReady()).isFalse();
        var due = java.time.Instant.parse(after.callbackAt()).atZone(PT);
        assertThat(due.toLocalDate()).isEqualTo(java.time.LocalDate.now(PT).plusDays(2));
        assertThat(due.toLocalTime()).isEqualTo(java.time.LocalTime.of(9, 0));
        assertThat(open(fresh)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lead_events WHERE lead_id = ? AND type = 'REACHED_OUT' AND text = '2'", Integer.class, fresh)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT callback_reminded FROM lead_intake WHERE id = ?", Boolean.class, fresh)).isFalse();
    }

    @Test
    void reachedOutTakesDaysDateTimeNoteOrNoFollowUpAndRefusesClosedLeads() {
        long l = lead("+16195550053", "NEW", null, "3 days", false);
        service.reachedOut(l, new LeadFollowUpService.ReachedOutRequest(5, null, "14:30", "ask about brows", false, null), "tester");
        var r = service.reminders(l);
        assertThat(r).hasSize(1);
        assertThat(r.get(0).note()).isEqualTo("ask about brows");
        assertThat(r.get(0).origin()).isEqualTo("REACHED_OUT");
        var at = java.time.Instant.parse(r.get(0).dueAt()).atZone(PT);
        assertThat(at.toLocalDate()).isEqualTo(java.time.LocalDate.now(PT).plusDays(5));
        assertThat(at.toLocalTime()).isEqualTo(java.time.LocalTime.of(14, 30));

        String date = java.time.LocalDate.now(PT).plusDays(20).toString();
        service.reachedOut(l, new LeadFollowUpService.ReachedOutRequest(null, date, null, null, false, null), "tester");
        assertThat(service.reminders(l)).hasSize(2);
        assertThat(service.find(l).callbackAt()).isEqualTo(r.get(0).dueAt());

        long q = lead("+16195550054", "NEW", null, "3 days", false);
        service.reachedOut(q, new LeadFollowUpService.ReachedOutRequest(null, null, null, null, true, "CLIENT_WILL_WRITE"), "tester");
        assertThat(status(q)).isEqualTo("CONTACTED");
        // No follow-up still leaves a check-in reminder: an In progress lead always has a next step.
        assertThat(open(q)).isEqualTo(1);
        var check = service.reminders(q).get(0);
        assertThat(check.origin()).isEqualTo("SKIP_CHECK");
        assertThat(check.note()).contains("CLIENT_WILL_WRITE");
        assertThat(java.time.Instant.parse(check.dueAt()).atZone(PT).toLocalDate()).isEqualTo(java.time.LocalDate.now(PT).plusDays(7));
        assertThat(service.find(q).callbackAt()).isNotNull();

        long lost = lead("+16195550052", "LOST", null, "3 days", false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.reachedOut(lost, null, "tester"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(status(lost)).isEqualTo("LOST");
    }

    @Test
    void reachedOutWithoutFollowUpNeedsAKnownSkipReason() {
        long l = lead("+16195550056", "NEW", null, "3 days", false);
        for (String bad : new String[] {null, "", "whatever"}) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.reachedOut(l, new LeadFollowUpService.ReachedOutRequest(null, null, null, null, true, bad), "tester"))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
        assertThat(status(l)).isEqualTo("NEW");
    }

    @Test
    void remindersCanBeAddedEditedAndDeletedAndCallbackFollowsTheSoonestOne() {
        long l = lead("+16195550055", "CONTACTED", null, "3 days", false);
        String d3 = java.time.LocalDate.now(PT).plusDays(3).toString();
        String d9 = java.time.LocalDate.now(PT).plusDays(9).toString();
        var far = service.addReminder(l, new LeadFollowUpService.ReminderRequest(d9, null, null, "send prices"), "tester");
        var near = service.addReminder(l, new LeadFollowUpService.ReminderRequest(d3, "10:15", null, null), "tester");
        assertThat(service.reminders(l)).extracting(LeadFollowUpService.Reminder::id).containsExactly(near.id(), far.id());
        assertThat(service.find(l).callbackAt()).isEqualTo(near.dueAt());

        service.editReminder(l, near.id(), new LeadFollowUpService.ReminderRequest(java.time.LocalDate.now(PT).plusDays(12).toString(), null, null, null), "tester");
        assertThat(service.find(l).callbackAt()).isEqualTo(far.dueAt());
        service.editReminder(l, far.id(), new LeadFollowUpService.ReminderRequest(null, null, null, ""), "tester");
        assertThat(service.reminders(l).stream().filter(x -> x.id() == far.id()).findFirst().get().note()).isNull();

        service.deleteReminder(l, far.id(), "tester");
        // The last reminder of an In progress lead cannot be removed.
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.deleteReminder(l, near.id(), "tester"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(service.reminders(l)).hasSize(1);
        jdbc.update("UPDATE lead_intake SET status = 'NEW' WHERE id = ?", l);
        service.deleteReminder(l, near.id(), "tester");
        assertThat(service.reminders(l)).isEmpty();
        assertThat(service.find(l).callbackAt()).isNull();
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.deleteReminder(l, near.id(), "tester"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test
    void remindersRejectThePastBadInputAndClosedLeads() {
        long l = lead("+16195550056", "CONTACTED", null, "3 days", false);
        String yesterday = java.time.LocalDate.now(PT).minusDays(1).toString();
        for (var bad : java.util.List.of(
                new LeadFollowUpService.ReminderRequest(yesterday, null, null, null),
                new LeadFollowUpService.ReminderRequest("not-a-date", null, null, null),
                new LeadFollowUpService.ReminderRequest(null, null, null, null),
                new LeadFollowUpService.ReminderRequest(null, null, 1000, null))) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.addReminder(l, bad, "tester"))
                    .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        }
        long lost = lead("+16195550057", "LOST", null, "3 days", false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.addReminder(lost, new LeadFollowUpService.ReminderRequest(null, null, 2, null), "tester"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
    }

    @Test
    void closingALeadCompletesItsReminders() {
        long l = lead("+16195550058", "CONTACTED", null, "3 days", false);
        service.addReminder(l, new LeadFollowUpService.ReminderRequest(null, null, 2, null), "tester");
        service.update(l, new LeadFollowUpService.UpdateRequest("SPAM", null, null, null, null, null), "tester");
        assertThat(open(l)).isZero();
        assertThat(service.find(l).callbackAt()).isNull();
    }

    @Test
    void statusChangesNeverMakeALeadLookFresher() {
        long old = lead("+16195550021", "NEW", "C21", "30 days", false);
        long recent = lead("+16195550022", "CONTACTED", "C22", "2 days", false);
        jdbc.update("UPDATE lead_intake SET status = 'CONTACTED', updated_by = 'x', updated_at = now() WHERE id = ?", old);
        var rows = service.listFor(b, "CONTACTED");
        assertThat(rows).extracting(LeadFollowUpService.LeadView::id).containsExactly(recent, old);
    }

    @Test
    void sameEmailWithoutPhoneJoinsTheRowThatHasOne() {
        jdbc.update("INSERT INTO lead_intake (business_id, channel, source, phone_number, email, outcome, created_at) VALUES (?, 'Form', 'Other', '+995591418548', 'N@Example.com', 'MATCHED', now() - interval '2 days')", b);
        jdbc.update("INSERT INTO lead_intake (business_id, channel, source, email, outcome, created_at) VALUES (?, 'Academy', 'AI search', 'n@example.com', 'MATCHED', now() - interval '1 day')", b);
        jdbc.update("INSERT INTO lead_intake (business_id, channel, source, email, outcome) VALUES (?, 'Form', 'Other', 'other@example.com', 'MATCHED')", b);
        var leads = service.listFor(b, "NEW");
        assertThat(leads).hasSize(2);
        assertThat(leads).filteredOn(l -> l.touches() == 2).hasSize(1).allMatch(LeadFollowUpService.LeadView::academy);
    }

    @Test
    void appointmentNotesReachTheLeadDetail() {
        long id = lead("+16195550077", "CONTACTED", "C77", "3 days", false);
        jdbc.update("""
                INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, created_at, seller_note, customer_note, appointment_segments_json)
                VALUES (?, 'BKN1', 'C77', 'ACCEPTED', now() + interval '2 days', now(), '  Wants lip blush, allergic to latex ', 'Please call after 5pm', '[]'::jsonb),
                       (?, 'BKN2', 'C77', 'ACCEPTED', now() + interval '3 days', now(), '   ', NULL, '[]'::jsonb)
                """, b, b);
        var appts = service.appointments(service.listFor(b, null).stream().filter(v -> v.id() == id).findFirst().orElseThrow());
        var withNotes = appts.stream().filter(a -> a.id().equals("BKN1")).findFirst().orElseThrow();
        var blank = appts.stream().filter(a -> a.id().equals("BKN2")).findFirst().orElseThrow();
        assertThat(withNotes.sellerNote()).isEqualTo("Wants lip blush, allergic to latex");
        assertThat(withNotes.customerNote()).isEqualTo("Please call after 5pm");
        assertThat(blank.sellerNote()).isNull();
        assertThat(blank.customerNote()).isNull();
    }

    @Test
    void mailchimpActivityShowsDirectCampaignsWithOpensAndClicks() throws Exception {
        long id = lead("+16195550088", "CONTACTED", "C88", "3 days", false);
        jdbc.update("UPDATE lead_intake SET email = 'Pat@Example.com' WHERE id = ?", id);
        jdbc.update("INSERT INTO mailchimp_sent_email (business_id, email, subject, campaign_title, campaign_id, sent_at) VALUES (?, 'pat@example.com', 's', 'Known one', '0a0b0c0d0e', now() - interval '2 days')", b);
        var config = new com.salonreview.domain.MailchimpConfig();
        config.setBusinessId(b); config.setApiKey("k-us1"); config.setAudienceId("aud"); config.setFromName("n"); config.setFromEmail("f@x.com"); config.setReplyToEmail("r@x.com");
        var configs = mock(com.salonreview.repo.MailchimpConfigRepository.class);
        when(configs.findByBusinessId(b)).thenReturn(java.util.Optional.of(config));
        var mc = mock(com.salonreview.sms.MailchimpClient.class);
        var t0 = java.time.Instant.parse("2026-11-01T10:00:00Z");
        when(mc.fetchMemberActivity(config, "pat@example.com")).thenReturn(java.util.List.of(
                new com.salonreview.sms.MailchimpClient.MemberEvent("sent", "ab12cd34ef", "Black Friday", t0),
                new com.salonreview.sms.MailchimpClient.MemberEvent("open", "ab12cd34ef", "Black Friday", t0.plusSeconds(600)),
                new com.salonreview.sms.MailchimpClient.MemberEvent("open", "ab12cd34ef", "Black Friday", t0.plusSeconds(60)),
                new com.salonreview.sms.MailchimpClient.MemberEvent("click", "ab12cd34ef", "Black Friday", t0.plusSeconds(900)),
                new com.salonreview.sms.MailchimpClient.MemberEvent("sent", "0a0b0c0d0e", "Known one", t0),
                new com.salonreview.sms.MailchimpClient.MemberEvent("open", "0a0b0c0d0e", "Known one", t0.plusSeconds(30))));
        CurrentBusinessContext ctx = mock(CurrentBusinessContext.class);
        when(ctx.id()).thenReturn(b);
        var svc = new LeadFollowUpService(jdbc, ctx, null, null, null, mock(LeadIntakeService.class), mock(ConsultationCatalog.class), configs, mc, null, null, null, "https://x");
        var mails = svc.emails(svc.find(id));
        assertThat(mails).hasSize(2);
        var direct = mails.stream().filter(m -> m.kind().equals("Black Friday")).findFirst().orElseThrow();
        assertThat(direct.sentAt()).isEqualTo("2026-11-01T10:00:00Z");
        assertThat(direct.openedAt()).isEqualTo("2026-11-01T10:01:00Z");
        assertThat(direct.clickedAt()).isEqualTo("2026-11-01T10:15:00Z");
        var known = mails.stream().filter(m -> !m.kind().equals("Black Friday")).findFirst().orElseThrow();
        assertThat(known.openedAt()).isEqualTo("2026-11-01T10:00:30Z");
        assertThat(known.clickedAt()).isNull();
    }

    private long bookedLead(String phone, String customer, String bookedAgo) {
        long id = lead(phone, "BOOKED", customer, "5 days", false);
        jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by, created_at) VALUES (?, ?, 'STATUS', 'BOOKED', 'Square', now() - ?::interval)",
                id, b, bookedAgo);
        return id;
    }

    private void cancelled(String customer, String status, String variation, String cancelledAgo) {
        jdbc.update("""
                INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, created_at, updated_at, appointment_segments_json)
                VALUES (?, ?, ?, ?, now() + interval '3 days', now() - interval '2 days', now() - ?::interval, ?::jsonb)
                """, b, "BK" + System.nanoTime(), customer, status, cancelledAgo,
                "[{\"serviceVariationId\":\"" + variation + "\"}]");
    }

    @Test
    void cancelledProcedureClosesBookedLeadAsLostWithoutReasonAndLeavesANote() {
        long id = bookedLead("+16195550041", "C41", "1 day");
        cancelled("C41", "CANCELLED_BY_SELLER", "PROC", "1 hour");
        assertThat(service.autoLostCancelled()).isEqualTo(1);
        assertThat(status(id)).isEqualTo("LOST");
        assertThat(jdbc.queryForObject("SELECT lost_reason FROM lead_intake WHERE id = ?", String.class, id)).isNull();
        assertThat(jdbc.queryForObject("SELECT lost_at IS NOT NULL FROM lead_intake WHERE id = ?", Boolean.class, id)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lead_events WHERE lead_id = ? AND type = 'STATUS' AND text = 'LOST'", Integer.class, id)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT text FROM lead_events WHERE lead_id = ? AND type = 'NOTE'", String.class, id)).contains("cancelled in Square");
        assertThat(service.autoLostCancelled()).isZero();
    }

    @Test
    void freshCancellationWaitsOutTheGraceWindowSoARescheduleDoesNotFlipTheLead() {
        long id = bookedLead("+16195550042", "C42", "1 day");
        cancelled("C42", "CANCELLED_BY_CUSTOMER", "PROC", "5 minutes");
        assertThat(service.autoLostCancelled()).isZero();
        assertThat(status(id)).isEqualTo("BOOKED");
    }

    @Test
    void leadsWithAnotherActiveOrKeptProcedureOrANewerBookedStatusStayBooked() {
        long other = bookedLead("+16195550043", "C43", "1 day");
        cancelled("C43", "CANCELLED_BY_CUSTOMER", "PROC", "2 hours");
        booking("C43", "ACCEPTED", "PROC", "1 hour", "5 days");
        long regular = bookedLead("+16195550044", "C44", "1 day");
        cancelled("C44", "CANCELLED_BY_CUSTOMER", "PROC", "2 hours");
        booking("C44", "ACCEPTED", "PROC", "40 days", "-30 days");
        long manual = bookedLead("+16195550045", "C45", "10 minutes");
        cancelled("C45", "CANCELLED_BY_CUSTOMER", "PROC", "2 hours");
        long consultCancel = bookedLead("+16195550046", "C46", "1 day");
        cancelled("C46", "CANCELLED_BY_CUSTOMER", CONSULT, "2 hours");
        long old = bookedLead("+16195550047", "C47", "40 days");
        cancelled("C47", "CANCELLED_BY_CUSTOMER", "PROC", "20 days");
        assertThat(service.autoLostCancelled()).isZero();
        for (long id : new long[] {other, regular, manual, consultCancel, old}) assertThat(status(id)).isEqualTo("BOOKED");
    }

    @Test
    void closedLeadComesBackToBookedWhenTheClientRebooks() {
        long id = bookedLead("+16195550048", "C48", "1 day");
        cancelled("C48", "CANCELLED_BY_CUSTOMER", "PROC", "2 hours");
        service.autoLostCancelled();
        assertThat(status(id)).isEqualTo("LOST");
        booking("C48", "ACCEPTED", "PROC", "1 minute", "6 days");
        service.autoBook();
        assertThat(status(id)).isEqualTo("BOOKED");
    }

    @Test
    void inProgressLeadsWithoutANextStepGetAReminderAtTenAndTheOthersAreLeftAlone() {
        long bare = lead("+16195550061", "CONTACTED", null, "3 days", false);
        long covered = lead("+16195550062", "CONTACTED", null, "3 days", false);
        long fresh = lead("+16195550063", "NEW", null, "3 days", false);
        service.addReminder(covered, new LeadFollowUpService.ReminderRequest(null, null, 3, "kept"), "tester");

        assertThat(service.ensureNextSteps(b)).isEqualTo(1);

        var r = service.reminders(bare);
        assertThat(r).hasSize(1);
        assertThat(r.get(0).origin()).isEqualTo("AUTO_NEXT_STEP");
        assertThat(r.get(0).createdBy()).isEqualTo("System");
        assertThat(r.get(0).note()).contains("without a next step");
        assertThat(java.time.Instant.parse(r.get(0).dueAt()).atZone(PT).toLocalTime()).isEqualTo(java.time.LocalTime.of(10, 0));
        assertThat(service.find(bare).callbackAt()).isEqualTo(r.get(0).dueAt());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lead_events WHERE lead_id = ? AND type = 'NOTE' AND created_by = 'System'", Integer.class, bare)).isEqualTo(1);
        assertThat(service.reminders(covered)).hasSize(1);
        assertThat(service.reminders(fresh)).isEmpty();
        assertThat(service.ensureNextSteps(b)).isZero();
    }

    @Test
    void theAutomaticNextStepIsTodayAtTenWhenThatIsAheadAndTomorrowOtherwise() {
        var morning = java.time.LocalDate.of(2026, 11, 25).atTime(8, 15).atZone(PT).toInstant();
        var afternoon = java.time.LocalDate.of(2026, 11, 25).atTime(15, 0).atZone(PT).toInstant();
        assertThat(LeadFollowUpService.nextAutoNextStepTime(morning).atZone(PT).toLocalDateTime()).isEqualTo(java.time.LocalDate.of(2026, 11, 25).atTime(10, 0));
        assertThat(LeadFollowUpService.nextAutoNextStepTime(afternoon).atZone(PT).toLocalDateTime()).isEqualTo(java.time.LocalDate.of(2026, 11, 26).atTime(10, 0));
    }

    @Test
    void clearingTheCallbackOfAnInProgressLeadIsRefused() {
        long l = lead("+16195550064", "CONTACTED", null, "3 days", false);
        service.addReminder(l, new LeadFollowUpService.ReminderRequest(null, null, 3, null), "tester");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.update(l, new LeadFollowUpService.UpdateRequest(null, null, true, null, null, null), "tester"))
                .isInstanceOf(org.springframework.web.server.ResponseStatusException.class);
        assertThat(service.reminders(l)).hasSize(1);
    }
}
