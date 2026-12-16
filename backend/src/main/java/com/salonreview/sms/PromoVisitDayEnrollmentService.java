package com.salonreview.sms;

import com.salonreview.domain.SameDayRebookingGroupMembership;
import com.salonreview.repo.SameDayRebookingGroupMembershipRepository;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;

/**
 * Puts a client into the Square auto-discount group on the day of the visit that carries the promo, so the discount
 * is on the ticket at checkout (and on the invoice) without anyone adding it by hand.
 *
 * <p>The promo is earned when the client books the next visit (a text after checkout, a link, midnight that day), but
 * Square applies a customer-group discount when the visit is paid, days or weeks later. Enrolling at booking time and
 * leaving at midnight, as this used to work, meant the client was long gone from the group at checkout: the site and
 * the booking note promised "$10 off at checkout" and nothing was applied, so managers added it by hand.
 *
 * <p>The source of truth is the booking itself: a confirmed booking whose seller note says the discount applies
 * automatically. Cancelled and moved bookings follow on their own because this runs against the live mirror each
 * tick. The membership lasts to the end of the visit day; {@link SameDayRebookingGroupExpiryScheduler} removes it.
 */
@Service
public class PromoVisitDayEnrollmentService {

    private static final Logger log = LoggerFactory.getLogger(PromoVisitDayEnrollmentService.class);

    /** What the booking site writes in the seller note of a booking that carries an automatic discount. */
    static final String AUTO_NOTE_MARK = "auto-applies at checkout";
    static final String NOT_APPLIED_MARK = "NOT applied";
    private static final String WINBACK_NOTE_MARK = "Win-back promo";

    private final JdbcTemplate jdbc;
    private final SameDayRebookingGroupMembershipRepository memberships;
    private final PromoConfigService promoConfig;
    private final SquareClientProvider squares;
    private final PromoAutoDiscountSwitch autoDiscount;

    public PromoVisitDayEnrollmentService(JdbcTemplate jdbc, SameDayRebookingGroupMembershipRepository memberships,
                                          PromoConfigService promoConfig, SquareClientProvider squares, PromoAutoDiscountSwitch autoDiscount) {
        this.autoDiscount = autoDiscount;
        this.jdbc = jdbc;
        this.memberships = memberships;
        this.promoConfig = promoConfig;
        this.squares = squares;
    }

    record PromoVisit(String bookingId, String customerId, String note) {
        String promoCode() {
            return note != null && note.contains(WINBACK_NOTE_MARK)
                    ? PromoConfigService.WINBACK_PROMO_CODE : PromoConfigService.REBOOK_PROMO_CODE;
        }
    }

    /** Visits of today (salon time) that carry an automatic discount. */
    List<PromoVisit> visitsOn(Long businessId, LocalDate day) {
        Instant from = day.atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        Instant to = day.plusDays(1).atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        return jdbc.query("SELECT square_booking_id, square_customer_id, seller_note FROM square_booking "
                        + "WHERE business_id = ? AND status IN ('ACCEPTED', 'PENDING') AND start_at >= ? AND start_at < ? "
                        + "AND square_customer_id IS NOT NULL AND seller_note LIKE ? AND seller_note NOT LIKE ?",
                (rs, i) -> new PromoVisit(rs.getString(1), rs.getString(2), rs.getString(3)),
                businessId, java.sql.Timestamp.from(from), java.sql.Timestamp.from(to),
                "%" + AUTO_NOTE_MARK + "%", "%" + NOT_APPLIED_MARK + "%");
    }

    /** Enrolls every client who has a promo visit today and is not in the group yet. Returns how many were added. */
    public int enrollToday(Long businessId, Instant now) {
        if (!autoDiscount.enabled()) return 0;
        ZoneId zone = SameDayRebookingTriggerService.SALON_ZONE;
        LocalDate today = now.atZone(zone).toLocalDate();
        Instant endOfDay = today.plusDays(1).atStartOfDay(zone).toInstant();
        List<PromoVisit> visits = visitsOn(businessId, today);
        if (visits.isEmpty()) return 0;
        SquareClient square = squares.forBusiness(businessId);
        int added = 0;
        for (PromoVisit visit : visits) {
            Optional<PromoConfigService.PromoTerms> terms = promoConfig.get(businessId, visit.promoCode());
            if (terms.isEmpty() || terms.get().squareCustomerGroupId() == null || terms.get().squareCustomerGroupId().isBlank()) {
                log.warn("Promo visit {} has no configured discount group for {}", visit.bookingId(), visit.promoCode());
                continue;
            }
            String groupId = terms.get().squareCustomerGroupId();
            Optional<SameDayRebookingGroupMembership> existing = memberships
                    .findFirstByBusinessIdAndSquareCustomerIdAndGroupIdAndRemovedAtIsNullOrderByCreatedAtDesc(
                            businessId, visit.customerId(), groupId);
            try {
                if (existing.isPresent() && existing.get().getExpiresAt().isAfter(now)) {
                    // Already in the group (enrolled at booking for a visit today, or by an earlier tick): keep through the visit day.
                    if (existing.get().getExpiresAt().isBefore(endOfDay)) {
                        existing.get().setExpiresAt(endOfDay);
                        memberships.save(existing.get());
                    }
                    continue;
                }
                square.addCustomerToGroup(visit.customerId(), groupId);
                memberships.save(SameDayRebookingGroupMembership.builder()
                        .businessId(businessId).squareCustomerId(visit.customerId()).groupId(groupId).expiresAt(endOfDay).build());
                added++;
            } catch (RuntimeException e) {
                // Left for the next tick: the group is only needed by checkout, hours from now.
                log.warn("Could not enroll {} in {} for today's promo visit {}: {}", visit.customerId(), groupId, visit.bookingId(), e.getMessage());
            }
        }
        if (added > 0) log.info("Promo visit-day enrollment: {} client(s) added for business {}", added, businessId);
        return added;
    }
}
