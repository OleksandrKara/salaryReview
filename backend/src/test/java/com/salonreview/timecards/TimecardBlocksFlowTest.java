package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.domain.Business;
import com.salonreview.domain.SquareConnection;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.SquareConnectionRepository;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import com.salonreview.square.SquareLaborClient;
import com.salonreview.timecards.TimecardDtos.*;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

/** The whole day flow against the disposable test database with a fake Square; every row is rolled back. */
@SpringBootTest
@Transactional
class TimecardBlocksFlowTest {

    @Autowired TimecardReviewService reviews;
    @Autowired TimecardDayService days;
    @Autowired BusinessRepository businesses;
    @Autowired JdbcTemplate jdbc;
    @MockitoBean SquareLaborClient labor;
    @MockitoBean SquareClientProvider squares;
    @MockitoBean SquareConnectionRepository connections;

    private static final ZoneId LA = ZoneId.of("America/Los_Angeles");
    private static final LocalDate DAY = LocalDate.of(2026, 12, 8);
    private Long businessId;
    private Long providerId;
    private Long ownerId;

    private static Instant at(String hhmm) {
        return LocalDateTime.of(DAY, LocalTime.parse(hhmm)).atZone(LA).toInstant();
    }

    @BeforeEach
    void fixture() throws Exception {
        businessId = businesses.saveAndFlush(Business.builder().name("Blocks test")
                .shortCode("blocks-" + UUID.randomUUID()).timezone("America/Los_Angeles").active(true).build()).getId();
        providerId = jdbc.queryForObject("INSERT INTO providers (name, display_name, business_id, worker_type) "
                + "VALUES ('T', 'Test Tech', ?, 'W2') RETURNING id", Long.class, businessId);
        ownerId = jdbc.queryForObject("INSERT INTO app_user (username, password_hash, role, business_id) VALUES (?, 'x', 'OWNER', ?) "
                + "RETURNING id", Long.class, "owner-" + UUID.randomUUID(), businessId);
        jdbc.update("INSERT INTO provider_square_member (provider_id, square_team_member_id) VALUES (?, ?)",
                providerId, "TM-" + providerId);
        jdbc.update("INSERT INTO provider_employment (business_id, provider_id, hourly_rate_cents, effective_from) "
                + "VALUES (?, ?, 1850, '2026-01-01')", businessId, providerId);
        jdbc.update("INSERT INTO square_customer (business_id, square_customer_id, given_name, family_name) "
                + "VALUES (?, 'C1', 'Ann', 'Client')", businessId);
        booking("B1", "09:00", 240);
        booking("B2", "13:30", 150);
        booking("B3", "16:30", 150);
        SquareClient square = mock(SquareClient.class);
        when(square.catalogNames(any())).thenReturn(Map.of("SV", "Pedicure"));
        when(squares.forBusiness(businessId)).thenReturn(square);
        SquareConnection connection = new SquareConnection();
        connection.setLocationId("LOC");
        when(connections.findByBusinessId(businessId)).thenReturn(java.util.Optional.of(connection));
        ObjectMapper om = new ObjectMapper();
        when(labor.listBreakTypes(businessId, "LOC")).thenReturn(List.of(om.readTree("{\"id\":\"U\",\"break_name\":\"Unpaid break\"}")));
        when(labor.createTimecard(eq(businessId), any())).thenAnswer(inv -> {
            com.fasterxml.jackson.databind.node.ObjectNode tc = ((JsonNode) inv.getArgument(1)).deepCopy();
            tc.put("id", "TC-" + UUID.randomUUID());
            tc.put("version", 1);
            tc.put("status", "CLOSED");
            return tc;
        });
    }

    private void booking(String id, String start, int minutes) {
        jdbc.update("INSERT INTO square_booking (business_id, square_booking_id, square_customer_id, status, start_at, "
                        + "appointment_segments_json) VALUES (?, ?, 'C1', 'ACCEPTED', ?, ?::jsonb)", businessId, id,
                java.sql.Timestamp.from(at(start)), "[{\"teamMemberId\":\"TM-" + providerId
                        + "\",\"durationMinutes\":" + minutes + ",\"serviceVariationId\":\"SV\"}]");
    }

    private static List<BlockInput> inputs(String... spans) {
        java.util.ArrayList<BlockInput> out = new java.util.ArrayList<>();
        String[] keys = {"B1", "B2", "B3"};
        for (int i = 0; i < spans.length; i++) {
            String[] p = spans[i].split("-");
            out.add(new BlockInput(keys[i], at(p[0]).toString(), at(p[1]).toString(), null));
        }
        return out;
    }

    private SubmitRequest confirm(List<BlockInput> blocks, List<AnswerDto> answers) {
        return new SubmitRequest(DAY.toString(), null, null, null, null, false, null, null, answers, blocks, List.of());
    }

    private static AnswerDto restYes(BreakQuestionDto q) {
        return new AnswerDto("REST", q.index(), "YES", null, null, null);
    }

    private DayView view() {
        return days.view(businessId, providerId, DAY, true);
    }

    @Test
    void timesFirstThenOnlyTheOpenQuestionThenSquareGetsThePauses() {
        DayView draft = view();
        assertThat(draft.blocks()).extracting(BlockDto::label).containsExactly("Pedicure", "Pedicure", "Pedicure");
        assertThat(draft.blocks()).extracting(BlockDto::client).containsOnly("Ann C.");
        assertThat(draft.blocks().get(0).start()).isEqualTo(at("09:00").toString());

        List<BlockInput> times = inputs("08:45-10:45", "13:15-16:15", "16:15-19:15");
        DayView step2 = reviews.submit(businessId, providerId, confirm(times, null));
        assertThat(step2.status()).isEqualTo("PROPOSED");
        assertThat(step2.paidMinutes()).isEqualTo(490); // 480 worked + 10 paid for the rest covered by a pause
        assertThat(step2.breakQuestions()).singleElement().satisfies(q -> {
            assertThat(q.kind()).isEqualTo("REST");
            assertThat(q.stretchStart()).isEqualTo(at("13:15").toString());
            assertThat(q.stretchEnd()).isEqualTo(at("19:15").toString());
        });

        DayView done = reviews.submit(businessId, providerId, confirm(times, List.of(restYes(step2.breakQuestions().get(0)))));
        assertThat(done.status()).isEqualTo("WORKER_CONFIRMED");
        assertThat(done.findings()).extracting(FindingDto::code)
                .doesNotContain("REST_MISSING", "MEAL_MISSING", "MEAL_PREMIUM_OWED");
        // No meal or rest premium, and no split shift top-up for the 2.5 h pause: the owner switched it off (2026-12-11).
        assertThat(view().premiumCents()).isZero();
        verify(labor, never()).createTimecard(any(), any());

        DayView approved = reviews.approve(businessId, ownerId, "OWNER", providerId, DAY, false);
        assertThat(approved.status()).isEqualTo("APPROVED");
        ArgumentCaptor<JsonNode> sent = ArgumentCaptor.forClass(JsonNode.class);
        verify(labor).createTimecard(eq(businessId), sent.capture());
        assertThat(sent.getValue().get("start_at").asText()).isEqualTo(at("08:45").toString());
        assertThat(sent.getValue().get("end_at").asText()).isEqualTo(at("19:15").toString());
        assertThat(sent.getValue().get("breaks")).singleElement().satisfies(b -> {
            assertThat(b.get("start_at").asText()).isEqualTo(at("10:45").toString());
            assertThat(b.get("end_at").asText()).isEqualTo(at("13:15").toString());
        });
        // Read back from Square the day keeps its blocks, pay and the pause that covered the other rest.
        DayView back = view();
        assertThat(back.source()).isEqualTo("SQUARE");
        assertThat(back.paidMinutes()).isEqualTo(490);
        assertThat(back.blocks()).hasSize(3);
        assertThat(back.findings()).extracting(FindingDto::code).doesNotContain("REST_MISSING");
        assertThatThrownBy(() -> reviews.saveBlocks(businessId, providerId,
                new BlocksRequest(DAY.toString(), times, List.of()))).isInstanceOf(ResponseStatusException.class);
    }

    @Test
    void nothingOpenSkipsTheBreakStepAndKeepsTheReasonForTheApprover() {
        DayView done = reviews.submit(businessId, providerId, confirm(inputs("08:45-10:45", "11:30-13:00", "14:00-15:00"), null));
        assertThat(done.status()).isEqualTo("WORKER_CONFIRMED");
        assertThat(done.breakQuestions()).isEmpty();
        assertThat(done.obvious().nothingToAsk()).isTrue();
        assertThat(done.obvious().restsCovered()).isEqualTo(1);
        String audit = jdbc.queryForObject("SELECT after_json FROM timecard_audit WHERE business_id = ? "
                + "AND action = 'WORKER_CONFIRM'", String.class, businessId);
        assertThat(audit).contains("break_obvious_json").contains("restsCoveredByPauses");
    }

    @Test
    void anEditAfterConfirmingSendsTheDayBackAndAsksAgain() {
        List<BlockInput> times = inputs("08:45-10:45", "13:15-16:15", "16:15-19:15");
        DayView q = reviews.submit(businessId, providerId, confirm(times, null));
        reviews.submit(businessId, providerId, confirm(times, List.of(restYes(q.breakQuestions().get(0)))));

        DayView edited = reviews.saveBlocks(businessId, providerId,
                new BlocksRequest(DAY.toString(), inputs("08:45-10:45", "13:15-16:00", "16:15-19:00"), List.of()));
        assertThat(edited.status()).isEqualTo("PROPOSED");
        assertThat(edited.workerAnswers()).isEmpty();
        assertThatThrownBy(() -> reviews.approve(businessId, ownerId, "OWNER", providerId, DAY, false))
                .hasMessageContaining("not confirmed");
    }

    @Test
    void removedBlocksStayRemovedAndOverlapsAreRejected() {
        DayView saved = reviews.saveBlocks(businessId, providerId,
                new BlocksRequest(DAY.toString(), inputs("08:45-10:45", "13:15-16:15"), List.of("B3")));
        assertThat(saved.blocks()).hasSize(2);
        assertThat(saved.removedBlocks()).extracting(BlockDto::key).containsExactly("B3");
        assertThat(view().blocks()).hasSize(2);
        assertThatThrownBy(() -> reviews.saveBlocks(businessId, providerId,
                new BlocksRequest(DAY.toString(), inputs("08:45-14:00", "13:15-16:15"), List.of())))
                .hasMessageContaining("overlap");
    }

    @Test
    void approverFixInBlocksReturnsTheDayToReview() {
        List<BlockInput> times = inputs("08:45-10:45", "13:15-16:15", "16:15-19:15");
        DayView q = reviews.submit(businessId, providerId, confirm(times, null));
        reviews.submit(businessId, providerId, confirm(times, List.of(restYes(q.breakQuestions().get(0)))));
        DayView fixed = reviews.adjustBlocks(businessId, ownerId, "OWNER", providerId, DAY,
                inputs("08:45-11:00", "13:15-16:15", "16:15-19:15"), List.of(), "Finished at 11");
        assertThat(fixed.status()).isEqualTo("NEEDS_REVIEW");
        assertThat(fixed.paidMinutes()).isEqualTo(505);
        assertThat(fixed.blocks().get(0).end()).isEqualTo(at("11:00").toString());
        assertThatThrownBy(() -> reviews.adjustBlocks(businessId, ownerId, "OWNER", providerId, DAY, times, List.of(), " "))
                .hasMessageContaining("reason");
    }

    @Test
    void restNotProvidedStillOwesThePremiumDespitePauses() {
        reviews.submit(businessId, providerId, confirm(inputs("08:45-10:45", "11:30-13:00", "14:00-15:00"), null));
        DayView v = reviews.markRestNotProvided(businessId, ownerId, "OWNER", providerId, DAY, true);
        assertThat(v.premiumCents()).isEqualTo(1850);
    }

    @Test
    void aWaiverTickedOnADayThatGrewPastSixHoursIsNotUsedAndDoesNotBlockTheConfirmation() {
        jdbc.update("INSERT INTO meal_waiver_agreement (business_id, provider_id, text_version, text_body, signed_name, signed_via) "
                + "VALUES (?, ?, 'v1', 'text', 'Yana', 'TEST')", businessId, providerId);
        List<BlockInput> longDay = inputs("08:45-12:00", "12:30-19:00");
        SubmitRequest withWaiver = new SubmitRequest(DAY.toString(), null, null, null, null, true, null, null, null, longDay, List.of());
        DayView v = reviews.submit(businessId, providerId, withWaiver);
        assertThat(v.mealWaiver()).isFalse();
        assertThat(v.paidMinutes()).isGreaterThan(360);
    }

    @Test
    void aDayWithNoHoursNeedsANoteAndCannotBeApproved() {
        assertThatThrownBy(() -> reviews.submit(businessId, providerId, confirm(List.of(), null)))
                .hasMessageContaining("note");
        DayView v = reviews.submit(businessId, providerId, new SubmitRequest(DAY.toString(), null, null, null, null,
                false, null, "I was sick", null, List.of(), List.of("B1", "B2", "B3")));
        assertThat(v.status()).isEqualTo("WORKER_CONFIRMED");
        assertThat(v.paidMinutes()).isZero();
        assertThatThrownBy(() -> reviews.approve(businessId, ownerId, "OWNER", providerId, DAY, false))
                .hasMessageContaining("Cancel the shift");
    }

    @Test
    void daysConfirmedInTheOldFormatReadAsBeforeAndShowBlocks() {
        jdbc.update("INSERT INTO square_timecard_mirror (business_id, square_timecard_id, provider_id, work_date, start_at, "
                        + "end_at, timezone, hourly_rate_cents, status, square_version, breaks_json) "
                        + "VALUES (?, 'OLD', ?, ?, ?, ?, 'America/Los_Angeles', 1850, 'CLOSED', 1, '[]')",
                businessId, providerId, java.sql.Date.valueOf(DAY), java.sql.Timestamp.from(at("08:45")),
                java.sql.Timestamp.from(at("19:15")));
        jdbc.update("INSERT INTO timecard_review (business_id, provider_id, work_date, mode, status, approved_at, "
                + "square_version) VALUES (?, ?, ?, 'EXTERNAL', 'APPROVED', now(), 1)", businessId, providerId,
                java.sql.Date.valueOf(DAY));
        DayView v = view();
        assertThat(v.status()).isEqualTo("APPROVED");
        assertThat(v.paidMinutes()).isEqualTo(630);
        assertThat(v.blocks()).extracting(BlockDto::start)
                .containsExactly(at("08:45").toString(), at("13:00").toString(), at("16:00").toString());
        assertThat(v.obvious()).isNull();
    }

    @Test
    void approvingForTheWorkerKeepsTheDayJudgedByItsPauses() {
        booking("B4", "20:00", 30);
        jdbc.update("UPDATE square_booking SET status = 'CANCELLED_BY_SELLER' WHERE business_id = ? "
                + "AND square_booking_id IN ('B2', 'B4')", businessId);
        long before = view().findings().stream().filter(f -> f.code().equals("REST_MISSING")).count();
        DayView approved = reviews.approve(businessId, ownerId, "OWNER", providerId, DAY, true);
        assertThat(approved.status()).isEqualTo("APPROVED");
        assertThat(approved.findings().stream().filter(f -> f.code().equals("REST_MISSING")).count()).isEqualTo(before);
        assertThat(approved.blocks()).extracting(BlockDto::key).containsExactly("B1", "B3");
    }
}
