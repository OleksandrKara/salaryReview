package com.salonreview.sms;

import com.fasterxml.jackson.databind.JsonNode;
import com.salonreview.domain.BusinessPromoConfig;
import com.salonreview.repo.BusinessPromoConfigRepository;
import com.salonreview.square.SquareClient;
import com.salonreview.square.SquareClientProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * The promo discount (rebooking $10, VIP $10, win-back $5) taken off a client's order exactly once, as one order-level
 * discount. Square's automatic customer-group rule cannot do this: it gives the fixed amount to every line item, so a
 * service plus two extensions got $30 (see {@link PromoAutoDiscountSwitch}).
 *
 * <p>Driven by the order webhook. An open order of a client who has a promo visit today, with no discount on it yet
 * and a subtotal of at least the promo minimum, gets the catalog discount once with scope ORDER, which Square spreads
 * over the lines and keeps at the same amount when lines change. Modes: OFF; SHADOW (decides, writes what it would have
 * done to {@code promo_order_discount_log} and changes nothing in Square); LIVE (does it).
 */
@Service
public class PromoOrderDiscountService {

    private static final Logger log = LoggerFactory.getLogger(PromoOrderDiscountService.class);
    public enum Mode { OFF, SHADOW, LIVE }

    static final String AUTO_NOTE_MARK = PromoVisitDayEnrollmentService.AUTO_NOTE_MARK;
    static final String NOT_APPLIED_MARK = PromoVisitDayEnrollmentService.NOT_APPLIED_MARK;

    private final JdbcTemplate jdbc;
    private final SquareClientProvider squares;
    private final BusinessPromoConfigRepository configs;
    private final Clock clock;
    private final Mode mode;
    private final Set<Long> businessIds;

    @Autowired
    public PromoOrderDiscountService(JdbcTemplate jdbc, SquareClientProvider squares, BusinessPromoConfigRepository configs,
                                     @Value("${app.promo-order-discount.mode:LIVE}") Mode mode,
                                     @Value("${app.promo-order-discount.business-ids:1}") List<Long> businessIds) {
        this(jdbc, squares, configs, Clock.systemUTC(), mode, Set.copyOf(businessIds));
    }

    PromoOrderDiscountService(JdbcTemplate jdbc, SquareClientProvider squares, BusinessPromoConfigRepository configs, Clock clock,
                              Mode mode, Set<Long> businessIds) {
        this.jdbc = jdbc;
        this.squares = squares;
        this.configs = configs;
        this.clock = clock;
        this.mode = mode;
        this.businessIds = businessIds;
    }

    public Mode mode() {
        return mode;
    }

    public Set<Long> businesses() {
        return businessIds;
    }

    /** What one order needs; returns the action taken or null when the order is not one for this promo. */
    public String handle(Long businessId, String orderId) {
        if (mode == Mode.OFF || !businessIds.contains(businessId) || orderId == null) return null;
        SquareClient square = squares.forBusiness(businessId);
        Optional<JsonNode> found = square.orderRaw(orderId);
        if (found.isEmpty()) return null;
        JsonNode order = found.get();
        String customerId = order.path("customer_id").asText(null);
        if (!"OPEN".equals(order.path("state").asText()) || customerId == null) return null;

        Instant now = clock.instant();
        LocalDate today = now.atZone(SameDayRebookingTriggerService.SALON_ZONE).toLocalDate();
        Optional<PromoVisit> visit = promoVisitToday(businessId, customerId, today);
        if (visit.isEmpty()) return null;
        Optional<BusinessPromoConfig> config = configs.findByBusinessIdAndPromoCode(businessId, visit.get().code());
        if (config.isEmpty() || config.get().getSquareDiscountCatalogId() == null) return null;
        String discountId = config.get().getSquareDiscountCatalogId();

        // Anything already on the order (ours from an earlier event, or one the manager chose) means: leave it alone.
        if (order.path("discounts").size() > 0) return null;

        long subtotal = 0;
        for (JsonNode line : order.path("line_items")) subtotal += line.path("gross_sales_money").path("amount").asLong(0);
        long min = config.get().getMinSpendCents() == null ? 0 : config.get().getMinSpendCents();
        if (subtotal < min) return null;

        // One promo discount per client per visit day, however many orders or appointments the day has: ours (the log)
        // or one a cashier already put on another order today (the Square mirror).
        Integer others = jdbc.queryForObject("SELECT count(*) FROM promo_order_discount_log WHERE business_id = ? AND customer_id = ? AND visit_day = ? "
                + "AND order_id <> ?", Integer.class, businessId, customerId, java.sql.Date.valueOf(today), orderId);
        if (others != null && others > 0) return null;
        if (otherOrderHasPromoToday(businessId, customerId, orderId, today)) return null;

        long discount = config.get().getDiscountCents() == null ? 0 : config.get().getDiscountCents();
        String action = mode == Mode.LIVE ? "APPLIED" : "WOULD_APPLY";
        String detail = null;
        int inserted = jdbc.update("INSERT INTO promo_order_discount_log (business_id, order_id, customer_id, promo_code, visit_day, subtotal_cents, "
                        + "discount_cents, action) VALUES (?, ?, ?, ?, ?, ?, ?, ?) ON CONFLICT (business_id, order_id) DO NOTHING", businessId, orderId, customerId,
                visit.get().code(), java.sql.Date.valueOf(today), subtotal, discount, action);
        if (inserted == 0) return null; // decided for this order already
        if (mode == Mode.LIVE) {
            try {
                apply(square, orderId, order.path("version").asInt(), discountId);
            } catch (RuntimeException first) {
                // The order changed while we read it (cashier editing): read again and try once more.
                try {
                    JsonNode again = square.orderRaw(orderId).orElseThrow();
                    if (again.path("discounts").size() > 0 || !"OPEN".equals(again.path("state").asText())) {
                        action = "FAILED";
                        detail = "order changed: " + (again.path("discounts").size() > 0 ? "a discount is already there" : "no longer open");
                    } else {
                        apply(square, orderId, again.path("version").asInt(), discountId);
                    }
                } catch (RuntimeException second) {
                    action = "FAILED";
                    detail = second.getMessage() == null ? second.getClass().getSimpleName() : second.getMessage();
                    log.warn("Promo order discount failed for order {}: {}", orderId, detail);
                }
            }
            if ("FAILED".equals(action)) {
                jdbc.update("UPDATE promo_order_discount_log SET action = ?, detail = ? WHERE business_id = ? AND order_id = ?",
                        action, detail, businessId, orderId);
            }
        }
        log.info("Promo order discount {} for order {} ({}, subtotal {} cents)", action, orderId, visit.get().code(), subtotal);
        return action;
    }

    private void apply(SquareClient square, String orderId, int version, String discountId) {
        square.addOrderDiscount(orderId, version, discountId, "promo-" + orderId);
    }

    record PromoVisit(String bookingId, String code) {}

    /** A rebooking or win-back discount already sits on another order of this client (merged profiles included) today. */
    boolean otherOrderHasPromoToday(Long businessId, String customerId, String orderId, LocalDate today) {
        List<String> ids = new ArrayList<>(List.of(customerId));
        ids.addAll(jdbc.queryForList("SELECT old_id FROM square_customer_alias WHERE business_id = ? AND current_id = ?", String.class, businessId, customerId));
        String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        Instant from = today.atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        Instant to = today.plusDays(1).atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        List<Object> args = new ArrayList<>();
        args.add(businessId);
        args.addAll(ids);
        args.add(orderId);
        args.add(Timestamp.from(from));
        args.add(Timestamp.from(to));
        Integer n = jdbc.queryForObject("SELECT count(*) FROM square_order WHERE business_id = ? AND square_customer_id IN (" + in + ") AND square_order_id <> ? "
                + "AND state IN ('OPEN', 'COMPLETED') AND coalesce(closed_at, created_at) >= ? AND coalesce(closed_at, created_at) < ? "
                + "AND (discounts_json::text ILIKE '%rebooking%' OR discounts_json::text ILIKE '%win-back%' OR discounts_json::text ILIKE '%winback%')",
                Integer.class, args.toArray());
        return n != null && n > 0;
    }

    /** A confirmed visit of this client today that carries the promo note (aliases of merged profiles included). */
    Optional<PromoVisit> promoVisitToday(Long businessId, String customerId, LocalDate today) {
        List<String> ids = new ArrayList<>(List.of(customerId));
        ids.addAll(jdbc.queryForList("SELECT old_id FROM square_customer_alias WHERE business_id = ? AND current_id = ?", String.class, businessId, customerId));
        String in = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
        Instant from = today.atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        Instant to = today.plusDays(1).atStartOfDay(SameDayRebookingTriggerService.SALON_ZONE).toInstant();
        List<Object> args = new ArrayList<>();
        args.add(businessId);
        args.addAll(ids);
        args.add(Timestamp.from(from));
        args.add(Timestamp.from(to));
        args.add("%" + AUTO_NOTE_MARK + "%");
        args.add("%" + NOT_APPLIED_MARK + "%");
        List<PromoVisit> visits = jdbc.query("SELECT square_booking_id, seller_note FROM square_booking WHERE business_id = ? AND square_customer_id IN (" + in
                        + ") AND status IN ('ACCEPTED', 'PENDING') AND start_at >= ? AND start_at < ? AND seller_note LIKE ? AND seller_note NOT LIKE ? "
                        + "ORDER BY start_at LIMIT 1",
                (rs, i) -> new PromoVisit(rs.getString(1), rs.getString(2) != null && rs.getString(2).contains("Win-back promo")
                        ? PromoConfigService.WINBACK_PROMO_CODE : PromoConfigService.REBOOK_PROMO_CODE), args.toArray());
        return visits.stream().findFirst();
    }
}
