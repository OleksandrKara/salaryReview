package com.salonreview.marketing;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.square.SquareClientProvider;
import com.salonreview.web.GeoIpService;
import com.salonreview.telegram.TelegramNotificationService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

/**
 * Lead CRM. A lead is one person (phone digits, else email): its state lives on the earliest
 * lead_intake row of that person, every later row is a "touch" (another call, text or form).
 */
@Service
public class LeadFollowUpService {

    private static final Logger log = LoggerFactory.getLogger(LeadFollowUpService.class);
    static final Set<String> STATUSES = Set.of("NEW", "CONTACTED", "BOOKED", "LOST", "SPAM");
    /** System-only status of the pre-CRM archive; a lead can leave it but nothing can put one there (see V196). */
    static final String OUTDATED = "OUTDATED";
    static final int OUTDATED_PAGE = 50;
    static final Set<String> LOST_REASONS = Set.of("PRICE", "NO_ANSWER", "NOT_INTERESTED", "BOUGHT_ELSEWHERE",
            "NOT_ELIGIBLE", "TOO_FAR", "WRONG_NUMBER_SPAM", "TIMING", "OTHER");
    static final Set<String> SOURCES = Set.of("Instagram", "Yelp", "Google", "Facebook", "TikTok", "Referral",
            "Walk-in", "Phone", "Other", "Unknown");
    static final Set<String> MANUAL_EVENT_TYPES = Set.of("NOTE");
    private static final String SQUARE_CUSTOMER_URL = "https://app.squareup.com/dashboard/customers/directory/customer/";

    /** Identity of a person across touches. */
    private static final String KEY = key("l");

    /** Phone digits, else the phone of the same email's earliest phone-bearing row, else the email. */
    public static String personKey(String alias) {
        return key(alias);
    }

    private static String key(String a) {
        return "COALESCE(NULLIF(regexp_replace(COALESCE(" + a + ".phone_number, ''), '\\D', '', 'g'), ''), "
                + "(SELECT NULLIF(regexp_replace(x.phone_number, '\\D', '', 'g'), '') FROM lead_intake x "
                + "WHERE x.business_id = " + a + ".business_id AND x.email IS NOT NULL AND x.email <> '' AND lower(x.email) = lower(" + a + ".email) "
                + "AND x.outcome <> 'DUPLICATE' AND NULLIF(regexp_replace(COALESCE(x.phone_number, ''), '\\D', '', 'g'), '') IS NOT NULL "
                + "ORDER BY x.created_at, x.id LIMIT 1), "
                + "lower(NULLIF(" + a + ".email, '')), 'id' || " + a + ".id::text)";
    }

    private final JdbcTemplate jdbc;
    private final CurrentBusinessContext business;
    private final TelegramNotificationService telegram;
    private final String publicBaseUrl;
    private final GeoIpService geo;
    private final SquareClientProvider squares;
    private final LeadIntakeService intake;
    private final ConsultationCatalog consultations;
    private final com.salonreview.repo.MailchimpConfigRepository mailchimpConfigs;
    private final com.salonreview.sms.MailchimpClient mailchimpClient;
    private final com.fasterxml.jackson.databind.ObjectMapper json = new com.fasterxml.jackson.databind.ObjectMapper();

    public LeadFollowUpService(JdbcTemplate jdbc, CurrentBusinessContext business, TelegramNotificationService telegram, GeoIpService geo,
                               SquareClientProvider squares, LeadIntakeService intake, ConsultationCatalog consultations,
                               com.salonreview.repo.MailchimpConfigRepository mailchimpConfigs, com.salonreview.sms.MailchimpClient mailchimpClient,
                               MarketingContactsService contactsService, com.salonreview.repo.BlockedNumberRepository blockedNumbers,
                               com.salonreview.sms.SmsMessageLogService smsLog,
                               @org.springframework.beans.factory.annotation.Value("${app.public-base-url}") String publicBaseUrl) {
        this.jdbc = jdbc;
        this.business = business;
        this.telegram = telegram;
        this.publicBaseUrl = publicBaseUrl;
        this.geo = geo;
        this.squares = squares;
        this.intake = intake;
        this.consultations = consultations;
        this.mailchimpConfigs = mailchimpConfigs;
        this.mailchimpClient = mailchimpClient;
        this.contactsService = contactsService;
        this.blockedNumbers = blockedNumbers;
        this.smsLog = smsLog;
    }

    private com.salonreview.telegram.TelegramAutomationLog telegramLog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setTelegramLog(com.salonreview.telegram.TelegramAutomationLog telegramLog) {
        this.telegramLog = telegramLog;
    }

    private final MarketingContactsService contactsService;
    private final com.salonreview.repo.BlockedNumberRepository blockedNumbers;
    private final com.salonreview.sms.SmsMessageLogService smsLog;

    public record Place(String countryCode, String country, String city, String region, String flag, String scope) {}
    public record Badges(boolean vip, Integer visitCount, boolean smsConsent, boolean negativeFeedback, boolean blocked,
                         boolean optedOut, boolean spamFlag, boolean clickedGoogle, boolean clickedYelp, boolean clickedFeedback) {}

    public record ListBadge(boolean vip, Integer visitCount, boolean smsConsent, boolean negativeFeedback, boolean blocked,
                            boolean optedOut, boolean spamFlag, boolean clickedGoogle, boolean clickedYelp, boolean clickedFeedback,
                            String flag, String place, String scope) {}

    public record LeadView(long id, String channel, String source, String phoneNumber, String email, String name,
                           String detail, String status, String callbackAt, String createdAt, String lastTouchAt,
                           int touches, String squareCustomerId, String squareUrl,
                           String lostReason, String lostComment, boolean sourceEditable,
                           String lastNote, String lastNoteBy, String lastNoteAt, String activityAt,
                           boolean academy, String consultState, String consultAt,
                           int attempts, boolean closeReady, String lastVisitAt,
                           boolean adsAssisted, String adFirstSource, String adFirstCampaign, String adFirstAt) {
        public LeadView(long id, String channel, String source, String phoneNumber, String email, String name,
                        String detail, String status, String callbackAt, String createdAt, String lastTouchAt,
                        int touches, String squareCustomerId, String squareUrl,
                        String lostReason, String lostComment, boolean sourceEditable,
                        String lastNote, String lastNoteBy, String lastNoteAt, String activityAt,
                        boolean academy, String consultState, String consultAt,
                        int attempts, boolean closeReady, String lastVisitAt) {
            this(id, channel, source, phoneNumber, email, name, detail, status, callbackAt, createdAt, lastTouchAt, touches,
                    squareCustomerId, squareUrl, lostReason, lostComment, sourceEditable, lastNote, lastNoteBy, lastNoteAt,
                    activityAt, academy, consultState, consultAt, attempts, closeReady, lastVisitAt, false, null, null, null);
        }
    }

    public record Touch(long id, String channel, String source, String detail, String createdAt,
                        java.util.Map<String, String> payload, java.util.Map<String, String> attribution) {
        public Touch(long id, String channel, String source, String detail, String createdAt,
                     java.util.Map<String, String> payload) {
            this(id, channel, source, detail, createdAt, payload, null);
        }
    }

    public record Origin(String type, String at, String landingPage, String variant, String trafficSource,
                         String utmSource, String utmMedium, String utmCampaign, String utmTerm, String utmContent,
                         boolean googleClick, boolean facebookClick, String referrer, String device, String os,
                         String browser, String ip, String location, String service) {}

    public record Event(long id, String type, String text, String createdBy, String createdAt) {}

    public record Appointment(String id, String status, String startAt, String services, String technician,
                              Integer minutes, java.math.BigDecimal paid, String consultKind,
                              String sellerNote, String customerNote, java.math.BigDecimal price) {}

    /** A booked procedure still ahead of the person: what it is, when, and its catalog price (null when the catalog has none). */
    public record Upcoming(String services, String startAt, String technician, java.math.BigDecimal price) {}

    /**
     * Money picture of a lead: what was collected so far and what is still expected for the procedures
     * booked ahead. {@code prepaid} is the part of that already paid in advance (a deposit), {@code remaining}
     * what is left to collect, {@code partial} true when a booked service has no catalog price (estimate is then a floor).
     */
    public record Outlook(java.math.BigDecimal collected, List<Upcoming> upcoming, java.math.BigDecimal estimate,
                          java.math.BigDecimal prepaid, java.math.BigDecimal remaining, boolean partial) {}

    public record Spend(java.math.BigDecimal total, java.math.BigDecimal tips, int visits, String firstVisit,
                        String lastVisit, String nextAppointment) {}

    public record SmsMedia(String url, String contentType) {}
    public record Sms(long id, String direction, String body, String at, String status, List<SmsMedia> media) {}

    public record EmailSent(long id, String kind, String sentAt, String openedAt, String clickedAt, boolean hasContent) {}

    /** One website form the person filled in: what they typed and where they came from. */
    public record Form(String key, String kind, String at, java.util.Map<String, String> fields) {}

    public record LeadDetail(LeadView lead, List<Touch> touches, List<Event> events, List<Origin> origins,
                             List<Appointment> appointments, Spend spend, List<EmailSent> emails,
                             List<Sms> sms, String squareNote, List<Payment> payments, List<Form> forms,
                             Place place, Badges badges, List<Reminder> reminders, Journey journey,
                             java.util.Map<String, String> firstTouch, NameInfo nameInfo, Outlook outlook,
                             List<com.salonreview.email.EmailStore.Email> directEmails, List<Refund> refunds) {}

    /** The one name every screen shows, other names seen for this phone, and whether staff can change it (needs a Square profile). */
    public record NameInfo(String name, List<String> alternates, boolean canRename) {}

    /** One site visit of this person: where it began and the traffic source of that visit itself. */
    public record Visit(String at, String landing, String trafficSource, String referrer, String utm, String adClick,
                        String device, boolean first) {}

    public record PageView(String at, String path) {}

    /** The person's path on our sites: first visit, every later visit, and the pages they opened. */
    public record Journey(Visit first, List<Visit> visits, List<PageView> pages, int pageTotal) {}

    public record Reminder(long id, String dueAt, String note, String origin, String createdBy, boolean fired) {}

    public record ReminderRequest(String date, String time, Integer days, String note) {}

    public record ReachedOutRequest(Integer days, String date, String time, String note, Boolean none, String skipReason) {}

    static final Set<String> SKIP_REASONS = Set.of("CLIENT_WILL_WRITE", "ARRANGED", "NOT_NEEDED");
    /** "No follow-up" is still checked on after this many days. */
    static final int SKIP_CHECK_DAYS = 7;
    static final String SKIP_CHECK_NOTE = "Marked as no follow-up needed: ";
    /** Local hour (Pacific) of the reminder that is set automatically for an In progress lead that has no next step. */
    static final int AUTO_NEXT_STEP_HOUR = 10;
    static final String AUTO_NEXT_STEP_NOTE = "Reminder set automatically: this lead was In progress without a next step. "
            + "/ Напоминание поставлено автоматически: у лида в работе не было следующего шага.";

    /** A completed Square payment that is not part of a booked visit day (invoice, deposit, course payment). */
    public record Payment(String id, String at, java.math.BigDecimal amount, java.math.BigDecimal tip, String description) {}

    /** Money Square returned to this person (a refund is its own record in Square, so it is not among the payments). */
    public record Refund(String id, String at, java.math.BigDecimal amount, String reason, String note) {}

    public record UpdateRequest(String status, String callbackAt, Boolean clearCallback, String lostReason,
                                String lostComment, String source) {}

    public record LostRow(String reason, String source, int count) {}

    public record LostLead(long id, String name, String phoneLast4, String channel, String source, String reason,
                           String comment, String lostAt) {}

    public record LostReport(int days, int total, List<LostRow> byReason, List<LostRow> bySource, List<LostLead> leads) {}

    public record EventRequest(String type, String text) {}

    private final RowMapper<LeadView> leadMapper = (rs, i) -> {
        String customer = rs.getString("square_customer_id");
        return new LeadView(rs.getLong("id"), rs.getString("channel"), rs.getString("source"),
                rs.getString("phone_number"), rs.getString("email"), ContactNames.clean(rs.getString("name")), rs.getString("detail"),
                rs.getString("status"), iso(rs.getTimestamp("callback_at")), iso(rs.getTimestamp("created_at")),
                iso(rs.getTimestamp("last_touch_at")), rs.getInt("touches"), customer,
                customer == null ? null : SQUARE_CUSTOMER_URL + customer,
                rs.getString("lost_reason"), rs.getString("lost_comment"), rs.getBoolean("source_editable"),
                rs.getString("last_note"), rs.getString("last_note_by"), iso(rs.getTimestamp("last_note_at")), iso(rs.getTimestamp("activity_at")),
                rs.getBoolean("academy"), rs.getString("consult_state"), iso(rs.getTimestamp("consult_at")),
                rs.getInt("attempts"), closeReady(rs.getString("status"), rs.getInt("attempts"), rs.getTimestamp("first_attempt_at")),
                iso(rs.getTimestamp("last_visit_at")),
                rs.getString("ad_source") != null && !com.salonreview.landing.TrafficSource.isPaid(rs.getString("source")),
                rs.getString("ad_source"), rs.getString("ad_campaign"), iso(rs.getTimestamp("ad_at")));
    };

    static final int ATTEMPT_LIMIT = 3;
    private static final long NAILS_BUSINESS = 1L;

    boolean tracksLastVisit(long businessId) {
        return businessId == NAILS_BUSINESS;
    }
    static final int ATTEMPT_WINDOW_DAYS = 7;
    static final int FOLLOW_UP_DAYS = 2;

    /** Suggest closing as LOST: 3 unanswered attempts, or 2 when the first one is a week old. */
    static boolean closeReady(String status, int attempts, Timestamp firstAttempt) {
        if (!"NEW".equals(status) && !"CONTACTED".equals(status)) return false;
        if (attempts >= ATTEMPT_LIMIT) return true;
        return attempts >= 2 && firstAttempt != null
                && firstAttempt.toInstant().isBefore(Instant.now().minus(java.time.Duration.ofDays(ATTEMPT_WINDOW_DAYS)));
    }

    private static final String LEADS_SELECT = """
            WITH keyed AS (
              SELECT l.*, %s AS k FROM lead_intake l
              WHERE business_id = ? AND outcome <> 'DUPLICATE'
            ), agg AS (
              SELECT k, count(*) AS touches, max(created_at) AS last_touch_at,
                     (array_agg(square_customer_id ORDER BY (square_customer_id IS NULL), created_at))[1] AS customer,
                     (array_agg(name ORDER BY (name IS NULL), created_at))[1] AS any_name,
                     (array_agg(attribution->>'ad_first_source' ORDER BY COALESCE((attribution->>'ad_first_at')::timestamptz, created_at))
                         FILTER (WHERE attribution->>'ad_first_source' IS NOT NULL))[1] AS ad_source,
                     (array_agg(attribution->>'ad_first_campaign' ORDER BY COALESCE((attribution->>'ad_first_at')::timestamptz, created_at))
                         FILTER (WHERE attribution->>'ad_first_source' IS NOT NULL))[1] AS ad_campaign,
                     (array_agg(COALESCE((attribution->>'ad_first_at')::timestamptz, created_at) ORDER BY COALESCE((attribution->>'ad_first_at')::timestamptz, created_at))
                         FILTER (WHERE attribution->>'ad_first_source' IS NOT NULL))[1] AS ad_at,
                     COALESCE((array_agg(academy_override ORDER BY created_at DESC) FILTER (WHERE academy_override IS NOT NULL))[1], bool_or(channel = 'Academy')) AS academy
              FROM keyed GROUP BY k
            )
            SELECT f.id, f.channel, f.source, COALESCE(sc.phone_number, f.phone_number) AS phone_number,
                   COALESCE(sc.email_address, f.email) AS email,
                   COALESCE(NULLIF(trim(concat_ws(' ', sc.given_name, sc.family_name)), ''), f.name, agg.any_name) AS name,
                   f.detail, f.status, f.callback_at, f.created_at, agg.last_touch_at, agg.touches::int AS touches,
                   agg.customer AS square_customer_id, agg.academy, agg.ad_source, agg.ad_campaign, agg.ad_at, f.lost_reason, f.lost_comment,
                   (f.channel = 'Square' OR f.source = 'Unknown') AS source_editable,
                   n.text AS last_note, n.created_by AS last_note_by, n.created_at AS last_note_at,
                   GREATEST(agg.last_touch_at, n.created_at) AS activity_at,
                   COALESCE(att.attempts, 0) AS attempts, att.first_attempt_at
            FROM (SELECT DISTINCT ON (k) * FROM keyed ORDER BY k, created_at, id) f JOIN agg ON agg.k = f.k
              LEFT JOIN square_customer sc ON sc.business_id = f.business_id AND sc.square_customer_id = agg.customer
              LEFT JOIN LATERAL (SELECT e.text, e.created_by, e.created_at FROM lead_events e WHERE e.lead_id = f.id
                                 AND e.type IN ('NOTE', 'CALL', 'AGREEMENT') ORDER BY e.created_at DESC LIMIT 1) n ON TRUE
              LEFT JOIN LATERAL (SELECT count(*)::int AS attempts, min(e.created_at) AS first_attempt_at FROM lead_events e
                                 WHERE e.lead_id = f.id AND e.type = 'ATTEMPT' AND e.created_at > GREATEST(agg.last_touch_at,
                                   COALESCE((SELECT max(c.created_at) FROM lead_events c WHERE c.lead_id = f.id AND (c.type = 'REACHED_OUT'
                                             OR c.type = 'STATUS' AND c.text IN ('LOST', 'BOOKED', 'SPAM'))), 'epoch'))) att ON TRUE
            """.formatted(KEY);

    /** Leads plus the person's latest consultation: UPCOMING, NO_SHOW (client did not come), or DONE when no real procedure was booked after it. */
    private String leadsSql(long businessId, boolean includeOutdated) {
        return leadsSql(businessId, includeOutdated, LEADS_SELECT);
    }

    private String leadsSql(long businessId, boolean includeOutdated, String leadsSelect) {
        String ids = ConsultationCatalog.isConsultationSql("p", consultations.ids(businessId));
        String visit = tracksLastVisit(businessId)
                ? " LEFT JOIN LATERAL (SELECT max(b.start_at) AS last_visit_at FROM square_booking b WHERE b.business_id = " + businessId
                  + " AND b.square_customer_id = x.square_customer_id AND b.status = 'ACCEPTED' AND b.start_at <= now() AND NOT "
                  + ConsultationCatalog.isConsultationSql("b", consultations.ids(businessId))
                  + " AND NOT EXISTS (SELECT 1 FROM square_booking p WHERE p.business_id = b.business_id AND p.square_customer_id = b.square_customer_id "
                  + "AND p.status = 'ACCEPTED' AND p.start_at > now() AND NOT " + ids + ")) v ON TRUE"
                : " LEFT JOIN LATERAL (SELECT NULL::timestamptz AS last_visit_at) v ON TRUE";
        // The booking can sit on a duplicate Square profile of the same person (same phone or email): when the lead's own
        // profile has no consultation, look for one among the business's recent consultation bookings by the person's
        // phone or email. The recent bookings are read once into small materialized sets (with each profile's phone/email
        // normalized once), so the lookup does not rescan the customer table for every lead.
        java.util.Set<String> consultIds = consultations.ids(businessId);
        String dupWith = "";
        String duplicate = "";
        String consultAt = "c.consult_at";
        String consultState = "c.consult_state";
        if (!consultIds.isEmpty()) {
            String sameAs = "(( length(regexp_replace(COALESCE(x.phone_number, ''), '\\D', '', 'g')) >= 10 AND %1$s.ph = right(regexp_replace(x.phone_number, '\\D', '', 'g'), 10)) "
                    + "OR (COALESCE(x.email, '') <> '' AND %1$s.em = lower(x.email)))";
            dupWith = "WITH dup AS MATERIALIZED (SELECT b.start_at, b.status, b.created_at, "
                    + "right(regexp_replace(COALESCE(sc.phone_number, ''), '\\D', '', 'g'), 10) AS ph, lower(COALESCE(sc.email_address, '')) AS em "
                    + "FROM square_booking b JOIN square_customer sc ON sc.business_id = b.business_id AND sc.square_customer_id = b.square_customer_id "
                    + "WHERE b.business_id = " + businessId + " AND b.status IN ('ACCEPTED', 'NO_SHOW') AND b.created_at > now() - interval '92 days' AND "
                    + ConsultationCatalog.isConsultationSql("b", consultIds) + "), "
                    + "proc AS MATERIALIZED (SELECT p.start_at, right(regexp_replace(COALESCE(pc.phone_number, ''), '\\D', '', 'g'), 10) AS ph, "
                    + "lower(COALESCE(pc.email_address, '')) AS em "
                    + "FROM square_booking p JOIN square_customer pc ON pc.business_id = p.business_id AND pc.square_customer_id = p.square_customer_id "
                    + "WHERE p.business_id = " + businessId + " AND p.status = 'ACCEPTED' AND p.start_at > now() - interval '92 days' AND NOT "
                    + ConsultationCatalog.isConsultationSql("p", consultIds) + ") ";
            duplicate = " LEFT JOIN LATERAL (SELECT d.start_at AS consult_at, CASE WHEN d.status = 'NO_SHOW' THEN 'NO_SHOW' "
                    + "WHEN d.start_at > now() THEN 'UPCOMING' ELSE 'DONE' END AS consult_state FROM dup d "
                    + "WHERE c.consult_at IS NULL AND x.square_customer_id IS NOT NULL AND x.created_at > now() - interval '90 days' "
                    + "AND d.created_at >= x.created_at - interval '2 days' AND " + sameAs.formatted("d")
                    + " AND NOT EXISTS (SELECT 1 FROM proc q WHERE q.start_at >= d.start_at AND " + sameAs.formatted("q") + ") "
                    + "ORDER BY d.start_at DESC LIMIT 1) c2 ON TRUE";
            consultAt = "COALESCE(c.consult_at, c2.consult_at)";
            consultState = "COALESCE(c.consult_state, c2.consult_state)";
        }
        return dupWith + "SELECT x.*, " + consultAt + " AS consult_at, " + consultState + " AS consult_state, v.last_visit_at FROM (" + leadsSelect
                + (includeOutdated ? "" : " WHERE f.status <> 'OUTDATED' ") + ") x LEFT JOIN LATERAL ("
                + "SELECT b.start_at AS consult_at, CASE WHEN b.status = 'NO_SHOW' THEN 'NO_SHOW' WHEN b.start_at > now() THEN 'UPCOMING' ELSE 'DONE' END AS consult_state "
                + "FROM square_booking b WHERE b.business_id = ? AND b.square_customer_id = x.square_customer_id AND b.status IN ('ACCEPTED', 'NO_SHOW') "
                + "AND " + ConsultationCatalog.isConsultationSql("b", consultations.ids(businessId))
                + " AND NOT EXISTS (SELECT 1 FROM square_booking p WHERE p.business_id = b.business_id AND p.square_customer_id = b.square_customer_id "
                + "AND p.status = 'ACCEPTED' AND p.start_at >= b.start_at AND NOT "
                + ConsultationCatalog.isConsultationSql("p", consultations.ids(businessId)) + ") "
                + "ORDER BY b.start_at DESC LIMIT 1) c ON TRUE" + duplicate + visit;
    }

    public List<LeadView> list(String status) {
        return listFor(business.id(), status);
    }

    public List<LeadView> listFor(long businessId, String status) {
        String filter = status == null || status.isBlank() ? null : status.trim().toUpperCase();
        return jdbc.query("SELECT * FROM (" + leadsSql(businessId, false) + ") y WHERE (?::text IS NULL OR status = ?) "
                + "ORDER BY (status = 'NEW') DESC, activity_at DESC LIMIT 1000", leadMapper, businessId, businessId, filter, filter);
    }

    /** Filters and sort of the CRM leads list. Dates are America/Los_Angeles calendar days (inclusive). */
    public record LeadFilter(java.util.List<String> sources, java.util.List<String> statuses,
                             java.time.LocalDate createdFrom, java.time.LocalDate createdTo,
                             java.time.LocalDate activityFrom, java.time.LocalDate activityTo,
                             String sort, boolean asc, boolean academyOnly) {
        public LeadFilter {
            sources = sources == null ? java.util.List.of() : sources.stream().filter(x -> x != null && !x.isBlank()).distinct().toList();
            statuses = statuses == null ? java.util.List.of() : statuses.stream().filter(x -> x != null && !x.isBlank())
                    .map(x -> x.trim().toUpperCase()).filter(LEAD_STATUSES::contains).distinct().toList();
        }
    }

    public static final java.util.List<String> LEAD_STATUSES = java.util.List.of("NEW", "CONTACTED", "BOOKED", "LOST", "SPAM");
    private static final String LEAD_TZ = "America/Los_Angeles";

    public record SearchItem(LeadView lead, String lastActivityAt) {}
    public record SearchPage(long total, java.util.List<SearchItem> items) {}
    public record SourceCount(String source, int count) {}
    public record FilterOptions(java.util.List<SourceCount> sources, java.util.Map<String, Integer> statuses) {}

    /**
     * Last activity of a lead = the latest of: any touch (form, call, text or booking intake row), any CRM event on the
     * lead (note, call, agreement, status change, attempt, reached out, callback), any inbound text or text a staff
     * member sent (automated texts do not count), and a Square booking created or changed for the same customer.
     */
    private String leadsWithLastActivitySql(long businessId) {
        return "SELECT y.*, GREATEST(y.activity_at, ev.t, sm.t, bk.t) AS last_activity_at FROM (" + leadsSql(businessId, false) + ") y "
                + "LEFT JOIN LATERAL (SELECT max(e.created_at) AS t FROM lead_events e WHERE e.lead_id = y.id) ev ON TRUE "
                + "LEFT JOIN LATERAL (SELECT max(m.created_at) AS t FROM sms_message m WHERE m.business_id = " + businessId
                + " AND m.phone_number IN ('+' || regexp_replace(COALESCE(y.phone_number, ''), '\\D', '', 'g'), "
                + "'+1' || regexp_replace(COALESCE(y.phone_number, ''), '\\D', '', 'g')) "
                + "AND (m.direction = 'INBOUND' OR m.sent_by_user_id IS NOT NULL)) sm ON TRUE "
                + "LEFT JOIN LATERAL (SELECT max(GREATEST(b.created_at, b.updated_at)) AS t FROM square_booking b WHERE b.business_id = " + businessId
                + " AND b.square_customer_id = y.square_customer_id) bk ON TRUE";
    }

    private static void addIn(StringBuilder where, java.util.List<Object> args, String column, java.util.List<String> values) {
        if (values.isEmpty()) return;
        where.append(" AND ").append(column).append(" IN (").append(String.join(",", java.util.Collections.nCopies(values.size(), "?"))).append(")");
        args.addAll(values);
    }

    private static void addRange(StringBuilder where, java.util.List<Object> args, String column, java.time.LocalDate from, java.time.LocalDate to) {
        if (from != null) { where.append(" AND ").append(column).append(" >= (?::date)::timestamp AT TIME ZONE '").append(LEAD_TZ).append("'"); args.add(from); }
        if (to != null) { where.append(" AND ").append(column).append(" < ((?::date) + 1)::timestamp AT TIME ZONE '").append(LEAD_TZ).append("'"); args.add(to); }
    }

    private static StringBuilder where(LeadFilter f, java.util.List<Object> args, boolean withSourceAndStatus) {
        StringBuilder w = new StringBuilder(" WHERE TRUE");
        if (f.academyOnly()) w.append(" AND academy");
        if (withSourceAndStatus) {
            addIn(w, args, "source", f.sources());
            addIn(w, args, "status", f.statuses());
        }
        addRange(w, args, "created_at", f.createdFrom(), f.createdTo());
        addRange(w, args, "last_activity_at", f.activityFrom(), f.activityTo());
        return w;
    }

    public SearchPage search(LeadFilter f, int offset, int limit) {
        long b = business.id();
        java.util.List<Object> args = new java.util.ArrayList<>(java.util.List.of(b, b));
        StringBuilder w = where(f, args, true);
        String col = "created".equals(f.sort()) ? "created_at" : "activity".equals(f.sort()) ? "last_activity_at" : null;
        String order = col == null ? "(status = 'NEW') DESC, activity_at DESC"
                : col + (f.asc() ? " ASC" : " DESC") + " NULLS LAST, id " + (f.asc() ? "ASC" : "DESC");
        args.add(Math.min(Math.max(limit, 1), 1000));
        args.add(Math.max(offset, 0));
        long[] total = {0};
        java.util.List<SearchItem> items = jdbc.query("SELECT z.*, count(*) OVER() AS total_count FROM (" + leadsWithLastActivitySql(b) + ") z"
                        + w + " ORDER BY " + order + " LIMIT ? OFFSET ?",
                (rs, i) -> {
                    total[0] = rs.getLong("total_count");
                    return new SearchItem(leadMapper.mapRow(rs, i), iso(rs.getTimestamp("last_activity_at")));
                }, args.toArray());
        if (items.isEmpty() && offset > 0) total[0] = jdbc.queryForObject("SELECT count(*) FROM (SELECT z.* FROM (" + leadsWithLastActivitySql(b) + ") z"
                + where(f, new java.util.ArrayList<>(), true) + ") q", Long.class, countArgs(b, f));
        return new SearchPage(total[0], items);
    }

    private static Object[] countArgs(long b, LeadFilter f) {
        java.util.List<Object> args = new java.util.ArrayList<>(java.util.List.of(b, b));
        where(f, args, true);
        return args.toArray();
    }

    /** Sources (as shown in the CRM) and statuses present in the data, with counts under the other active filters. */
    public FilterOptions filterOptions(LeadFilter f) {
        long b = business.id();
        java.util.List<Object> args = new java.util.ArrayList<>(java.util.List.of(b, b));
        StringBuilder w = where(f, args, false);
        String from = " FROM (" + leadsWithLastActivitySql(b) + ") z" + w;
        java.util.List<SourceCount> sources = jdbc.query("SELECT source, count(*)::int AS n" + from + " AND source IS NOT NULL GROUP BY source ORDER BY n DESC, source",
                (rs, i) -> new SourceCount(rs.getString("source"), rs.getInt("n")), args.toArray());
        java.util.Map<String, Integer> statuses = new java.util.LinkedHashMap<>();
        LEAD_STATUSES.forEach(s -> statuses.put(s, 0));
        jdbc.query("SELECT status, count(*)::int AS n" + from + " GROUP BY status", rs -> {
            if (statuses.containsKey(rs.getString("status"))) statuses.put(rs.getString("status"), rs.getInt("n"));
        }, args.toArray());
        return new FilterOptions(sources, statuses);
    }

    public record OutdatedRow(long id, String name, String phoneNumber, String email, String source, String createdAt,
                              int visits, String lastVisitAt, String nextVisitAt, boolean consulted) {}

    public record OutdatedPage(int total, int clients, int never, int page, int pages, List<OutdatedRow> items) {}

    /** Digits of a phone-like query (brackets, dashes, dots, spaces and a plus are ignored), else empty. */
    static String phoneLikeDigits(String needle) {
        if (needle == null || !needle.matches("[\\d\\s()+.\\-\\u2010-\\u2015/]+")) return "";
        return needle.replaceAll("\\D", "");
    }

    /** The pre-CRM archive, newest first. seg: "clients" (has visited), "never" (never visited) or all. */
    public OutdatedPage outdated(String q, String seg, int page) {
        long b = business.id();
        String cons = ConsultationCatalog.isConsultationSql("b", consultations.ids(b));
        String needle = q == null ? "" : q.trim().toLowerCase();
        String digits = phoneLikeDigits(needle);
        String digitsNoCountry = digits.length() >= 11 && digits.startsWith("1") ? digits.substring(1) : digits;
        String like = "%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%";
        String base = "SELECT y.*, COALESCE(st.visits, 0) AS visits, st.last_visit, st.next_visit, COALESCE(st.consulted, FALSE) AS consulted FROM ("
                + LEADS_SELECT + " WHERE f.status = 'OUTDATED') y LEFT JOIN LATERAL ("
                + "SELECT count(*) FILTER (WHERE b.status = 'ACCEPTED' AND b.start_at <= now() AND NOT " + cons + ")::int AS visits, "
                + "max(b.start_at) FILTER (WHERE b.status = 'ACCEPTED' AND b.start_at <= now() AND NOT " + cons + ") AS last_visit, "
                + "min(b.start_at) FILTER (WHERE b.status = 'ACCEPTED' AND b.start_at > now() AND NOT " + cons + ") AS next_visit, "
                + "bool_or(b.status = 'ACCEPTED' AND " + cons + ") AS consulted "
                + "FROM square_booking b WHERE b.business_id = ? AND y.square_customer_id IS NOT NULL AND b.square_customer_id = y.square_customer_id) st ON TRUE "
                + "WHERE (?::text = '' OR lower(COALESCE(y.name, '')) LIKE ? ESCAPE '\\' OR lower(COALESCE(y.email, '')) LIKE ? ESCAPE '\\' "
                + "OR (?::text <> '' AND (regexp_replace(COALESCE(y.phone_number, ''), '\\D', '', 'g') LIKE '%' || ?::text || '%' "
                + "OR regexp_replace(regexp_replace(COALESCE(y.phone_number, ''), '\\D', '', 'g'), '^1(?=\\d{10}$)', '') LIKE '%' || ?::text || '%')))";
        Object[] args = {b, b, needle, like, like, digits, digits, digitsNoCountry};
        var counts = jdbc.queryForMap("SELECT count(*)::int AS total, count(*) FILTER (WHERE visits > 0)::int AS clients FROM (" + base + ") z", args);
        int total = ((Number) counts.get("total")).intValue();
        int clients = ((Number) counts.get("clients")).intValue();
        String filter = "clients".equals(seg) ? " WHERE visits > 0" : "never".equals(seg) ? " WHERE visits = 0" : "";
        int shown = "clients".equals(seg) ? clients : "never".equals(seg) ? total - clients : total;
        int pages = Math.max(1, (shown + OUTDATED_PAGE - 1) / OUTDATED_PAGE);
        int p = Math.max(0, Math.min(page, pages - 1));
        List<OutdatedRow> items = jdbc.query("SELECT * FROM (" + base + ") z" + filter
                        + " ORDER BY created_at DESC, id DESC LIMIT " + OUTDATED_PAGE + " OFFSET " + (p * OUTDATED_PAGE),
                (rs, i) -> new OutdatedRow(rs.getLong("id"), rs.getString("name"), rs.getString("phone_number"), rs.getString("email"),
                        rs.getString("source"), iso(rs.getTimestamp("created_at")), rs.getInt("visits"),
                        iso(rs.getTimestamp("last_visit")), iso(rs.getTimestamp("next_visit")), rs.getBoolean("consulted")), args);
        return new OutdatedPage(total, clients, total - clients, p, pages, items);
    }

    public LeadDetail detail(long requestedId) {
        long id = canonicalId(requestedId);
        LeadView lead = find(id);
        String key = leadKey(id);
        List<Touch> touches = jdbc.query("SELECT id, channel, source, detail, created_at, payload, attribution::text AS attribution FROM (SELECT l.*, " + KEY
                        + " AS k FROM lead_intake l WHERE business_id = ? AND outcome <> 'DUPLICATE') t WHERE k = ? ORDER BY created_at DESC",
                (rs, i) -> touchOf(rs.getLong("id"), rs.getString("channel"), rs.getString("source"),
                        rs.getString("detail"), iso(rs.getTimestamp("created_at")), parsePayload(rs.getString("payload")),
                        parsePayload(rs.getString("attribution"))),
                business.id(), key);
        java.util.Map<String, String> firstTouch = null;
        for (int i = touches.size() - 1; i >= 0 && firstTouch == null; i--) {
            var a = touches.get(i).attribution();
            if (a != null && !a.isEmpty()) firstTouch = a;
        }
        List<Event> events = jdbc.query("SELECT id, type, text, created_by, created_at FROM lead_events "
                        + "WHERE lead_id = ? AND business_id = ? ORDER BY created_at DESC",
                (rs, i) -> new Event(rs.getLong("id"), rs.getString("type"), rs.getString("text"),
                        rs.getString("created_by"), iso(rs.getTimestamp("created_at"))), id, business.id());
        List<Appointment> appointments = appointments(lead);
        Spend spend = spend(lead);
        List<Payment> payments = payments(lead);
        return new LeadDetail(lead, touches, events, origins(lead), appointments, spend, emails(lead),
                sms(lead), squareNote(lead), payments, forms(lead, touches), place(lead), badges(lead),
                "NEW".equals(lead.status()) || "CONTACTED".equals(lead.status()) ? reminders(lead.id()) : List.of(),
                journey(lead), firstTouch, nameInfo(lead), outlook(appointments, spend, payments, Instant.now()),
                new com.salonreview.email.EmailStore(jdbc).forPerson(business.id(), lead.phoneNumber(), emailsOf(lead)), refunds(lead));
    }

    private NameInfo nameInfo(LeadView lead) {
        String phone = lead.phoneNumber();
        if (phone == null) return null;
        try {
            MarketingContactsService.ContactNameInfo info = contactsService.resolveDisplayNames(List.of(phone)).get(phone);
            if (info == null) return null;
            String name = ContactNames.join(info.givenName(), info.familyName());
            return new NameInfo(name.isEmpty() ? null : name, info.alternateNames(), info.squareProfileUrl() != null);
        } catch (RuntimeException e) {
            log.warn("Lead name lookup failed: {}", e.toString());
            return null;
        }
    }

    /** Staff chose the right name for this lead's person; returns the refreshed name block. */
    public NameInfo renameLead(long id, String name) {
        LeadView lead = detail(id).lead();
        if (lead.phoneNumber() == null) throw new MarketingContactsService.NameChangeException("no_phone");
        contactsService.renameCustomer(lead.phoneNumber(), name);
        return nameInfo(lead);
    }

    /** Geo of the most recent website visit that has an IP; scope tells a manager whether the person is local. */
    private Place place(LeadView lead) {
        try {
            String phone = lead.phoneNumber();
            String email = lead.email() == null ? null : lead.email().toLowerCase();
            if (phone == null && email == null) return null;
            List<String> ips = jdbc.queryForList("SELECT ip_address FROM marketing.submissions "
                    + "WHERE business_id = ? AND ip_address IS NOT NULL AND (customer_phone = ? OR (?::text IS NOT NULL AND lower(customer_email) = ?)) "
                    + "ORDER BY occurred_at DESC LIMIT 3", String.class, business.id(), phone, email, email);
            for (String ip : ips) {
                GeoIpService.Place p = geo.locate(ip);
                if (p == null) continue;
                String scope = !"US".equals(p.countryCode()) ? "INTERNATIONAL" : "CA".equals(p.region()) ? "LOCAL" : "OUT_OF_STATE";
                return new Place(p.countryCode(), p.country(), p.city(), p.region(), p.flag(), scope);
            }
            GeoIpService.Place byPhone = PhoneCountry.place(phone);
            if (byPhone != null) return new Place(byPhone.countryCode(), byPhone.country(), null, null, byPhone.flag(), "US".equals(byPhone.countryCode()) ? null : "INTERNATIONAL");
        } catch (RuntimeException e) {
            log.warn("Lead place lookup failed: {}", e.toString());
        }
        return null;
    }

    private Badges badges(LeadView lead) {
        String phone = lead.phoneNumber();
        if (phone == null) return null;
        try {
            Long biz = business.id();
            List<String> one = List.of(phone);
            MarketingContactsService.ContactNameInfo info = contactsService.resolveDisplayNames(one).get(phone);
            String blockedSource = null;
            boolean blocked = false;
            for (com.salonreview.domain.BlockedNumber b : blockedNumbers.findByPhoneNumberIn(one)) {
                blocked = true;
                blockedSource = b.getSource();
            }
            boolean negative = Boolean.TRUE.equals(jdbc.queryForObject(
                    "SELECT EXISTS (SELECT 1 FROM sms_message WHERE business_id = ? AND phone_number = ? AND negative_feedback_at IS NOT NULL)",
                    Boolean.class, biz, phone));
            return new Badges(info != null && info.vip(), info == null ? null : info.visitCount(),
                    info != null && info.smsConsent(), negative, blocked,
                    com.salonreview.domain.BlockedNumber.SOURCE_STOP_REQUEST.equals(blockedSource),
                    !smsLog.phoneNumbersFlaggedAsSpam(biz, one).isEmpty(),
                    !smsLog.phoneNumbersWithClickedLinkTarget(biz, one, com.salonreview.sms.CheckoutReviewLinks.GOOGLE_REVIEW_TARGET).isEmpty(),
                    !smsLog.phoneNumbersWithClickedLinkTarget(biz, one, com.salonreview.sms.CheckoutReviewLinks.YELP_REVIEW_TARGET).isEmpty(),
                    !smsLog.phoneNumbersWithClickedLinkTarget(biz, one, com.salonreview.sms.CheckoutReviewLinks.FEEDBACK_FORM_TARGET).isEmpty());
        } catch (RuntimeException e) {
            log.warn("Lead badges lookup failed: {}", e.toString());
            return null;
        }
    }

    private static final int PLACE_LOOKUPS = 40;

    /** Icons for the whole lead list in a handful of queries: only people who have at least one signal are returned. */
    public java.util.Map<Long, ListBadge> listBadges(List<LeadView> leads) {
        java.util.Map<Long, ListBadge> out = new java.util.HashMap<>();
        List<String> phones = leads.stream().map(LeadView::phoneNumber).filter(java.util.Objects::nonNull).distinct().toList();
        if (phones.isEmpty()) return out;
        try {
            Long biz = business.id();
            var names = contactsService.resolveDisplayNames(phones);
            java.util.Set<String> blockedAll = new java.util.HashSet<>();
            java.util.Set<String> optedOut = new java.util.HashSet<>();
            for (com.salonreview.domain.BlockedNumber b : blockedNumbers.findByPhoneNumberIn(phones)) {
                blockedAll.add(b.getPhoneNumber());
                if (com.salonreview.domain.BlockedNumber.SOURCE_STOP_REQUEST.equals(b.getSource())) optedOut.add(b.getPhoneNumber());
            }
            java.util.Set<String> negative = new java.util.HashSet<>();
            for (int i = 0; i < phones.size(); i += 500) {
                List<String> chunk = phones.subList(i, Math.min(phones.size(), i + 500));
                negative.addAll(jdbc.queryForList("SELECT DISTINCT phone_number FROM sms_message WHERE business_id = ? AND negative_feedback_at IS NOT NULL AND phone_number IN ("
                        + String.join(",", java.util.Collections.nCopies(chunk.size(), "?")) + ")", String.class,
                        java.util.stream.Stream.concat(java.util.stream.Stream.of((Object) biz), chunk.stream()).toArray()));
            }
            var spam = smsLog.phoneNumbersFlaggedAsSpam(biz, phones);
            var google = smsLog.phoneNumbersWithClickedLinkTarget(biz, phones, com.salonreview.sms.CheckoutReviewLinks.GOOGLE_REVIEW_TARGET);
            var yelp = smsLog.phoneNumbersWithClickedLinkTarget(biz, phones, com.salonreview.sms.CheckoutReviewLinks.YELP_REVIEW_TARGET);
            var form = smsLog.phoneNumbersWithClickedLinkTarget(biz, phones, com.salonreview.sms.CheckoutReviewLinks.FEEDBACK_FORM_TARGET);
            java.util.Map<String, GeoIpService.Place> places = listPlaces(leads, biz);
            for (LeadView l : leads) {
                String ph = l.phoneNumber();
                if (ph == null) continue;
                var info = names.get(ph);
                GeoIpService.Place pl = places.get(ph);
                if (pl == null) pl = PhoneCountry.place(ph);
                String scope = pl == null ? null : !"US".equals(pl.countryCode()) ? "INTERNATIONAL" : pl.region() == null ? null : "CA".equals(pl.region()) ? "LOCAL" : "OUT_OF_STATE";
                ListBadge b = new ListBadge(info != null && info.vip(), info == null ? null : info.visitCount(), info != null && info.smsConsent(),
                        negative.contains(ph), blockedAll.contains(ph), optedOut.contains(ph), spam.contains(ph),
                        google.contains(ph), yelp.contains(ph), form.contains(ph),
                        pl == null ? null : pl.flag(), pl == null ? null : (pl.city() != null ? pl.city() : pl.country()), scope);
                if (b.vip() || b.smsConsent() || b.negativeFeedback() || b.blocked() || b.spamFlag() || b.clickedGoogle() || b.clickedYelp()
                        || b.clickedFeedback() || b.flag() != null) {
                    out.put(l.id(), b);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Lead list badges lookup failed: {}", e.toString());
        }
        return out;
    }

    /** Location of the latest website visit, only for people still being worked (NEW/CONTACTED) and capped so a cold cache stays fast. */
    private java.util.Map<String, GeoIpService.Place> listPlaces(List<LeadView> leads, Long biz) {
        List<LeadView> active = leads.stream().filter(l -> l.phoneNumber() != null && ("NEW".equals(l.status()) || "CONTACTED".equals(l.status())))
                .collect(java.util.stream.Collectors.toMap(LeadView::phoneNumber, l -> l, (x, y) -> x, java.util.LinkedHashMap::new))
                .values().stream().limit(PLACE_LOOKUPS).toList();
        if (active.isEmpty()) return java.util.Map.of();
        try {
            List<String> phones = active.stream().map(LeadView::phoneNumber).toList();
            List<String> emails = active.stream().map(LeadView::email).filter(java.util.Objects::nonNull).map(String::toLowerCase).distinct().toList();
            java.util.Map<String, String> ipByPhone = new java.util.HashMap<>();
            jdbc.query("SELECT DISTINCT ON (customer_phone) customer_phone, ip_address FROM marketing.submissions WHERE business_id = ? AND ip_address IS NOT NULL AND customer_phone IN ("
                            + String.join(",", java.util.Collections.nCopies(phones.size(), "?")) + ") ORDER BY customer_phone, occurred_at DESC",
                    rs -> { ipByPhone.put(rs.getString(1), rs.getString(2)); },
                    java.util.stream.Stream.concat(java.util.stream.Stream.of((Object) biz), phones.stream()).toArray());
            java.util.Map<String, String> ipByEmail = new java.util.HashMap<>();
            if (!emails.isEmpty()) {
                jdbc.query("SELECT DISTINCT ON (lower(customer_email)) lower(customer_email), ip_address FROM marketing.submissions WHERE business_id = ? AND ip_address IS NOT NULL AND lower(customer_email) IN ("
                                + String.join(",", java.util.Collections.nCopies(emails.size(), "?")) + ") ORDER BY lower(customer_email), occurred_at DESC",
                        rs -> { ipByEmail.put(rs.getString(1), rs.getString(2)); },
                        java.util.stream.Stream.concat(java.util.stream.Stream.of((Object) biz), emails.stream()).toArray());
            }
            java.util.Map<String, String> ipFor = new java.util.HashMap<>();
            for (LeadView l : active) {
                String ip = ipByPhone.get(l.phoneNumber());
                if (ip == null && l.email() != null) ip = ipByEmail.get(l.email().toLowerCase());
                if (ip != null) ipFor.put(l.phoneNumber(), ip);
            }
            java.util.Map<String, GeoIpService.Place> out = new java.util.concurrent.ConcurrentHashMap<>();
            ipFor.entrySet().parallelStream().forEach(e -> {
                GeoIpService.Place p = geo.locate(e.getValue());
                if (p != null) out.put(e.getKey(), p);
            });
            return out;
        } catch (RuntimeException e) {
            log.warn("Lead list places lookup failed: {}", e.toString());
            return java.util.Map.of();
        }
    }

    /** Payload flag set on an inbound text that was tied to a website tap, so its own source may be shown. */
    public static final String TAP_MATCHED_KEY = "_tap_matched";

    /** A website text shows the source of the tap behind it; a text we could not tie to a tap (or an
     * ambiguous one) shows none, never the person's first-touch source. */
    static Touch touchOf(long id, String channel, String source, String detail, String createdAt,
                         java.util.Map<String, String> payload) {
        return touchOf(id, channel, source, detail, createdAt, payload, null);
    }

    static Touch touchOf(long id, String channel, String source, String detail, String createdAt,
                         java.util.Map<String, String> payload, java.util.Map<String, String> attribution) {
        if (!"SMS".equals(channel) && !"Text".equals(channel)) return new Touch(id, channel, source, detail, createdAt, payload, attribution);
        boolean matched = payload != null && payload.containsKey(TAP_MATCHED_KEY);
        java.util.Map<String, String> shown = null;
        if (payload != null) {
            shown = new java.util.LinkedHashMap<>(payload);
            shown.remove(TAP_MATCHED_KEY);
            if (shown.isEmpty()) shown = null;
        }
        return new Touch(id, channel, matched ? source : null, detail, createdAt, shown, attribution);
    }

    private java.util.Map<String, String> parsePayload(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return json.readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<java.util.LinkedHashMap<String, String>>() {});
        } catch (Exception e) {
            return null;
        }
    }

    /** Website visits behind this person: every form step and booking with its traffic and device data. */
    private List<Origin> origins(LeadView lead) {
        String phone = lead.phoneNumber();
        String email = lead.email() == null ? null : lead.email().toLowerCase();
        if (phone == null && email == null) return List.of();
        java.util.Map<String, String> places = new java.util.HashMap<>();
        List<String> visitors = visitorIds(lead);
        String byVisitor = visitors.isEmpty() ? "" : " OR visitor_id IN (" + uuidMarks(visitors.size()) + ")";
        List<Object> originArgs = new java.util.ArrayList<>(List.of(business.id(), phone == null ? "" : phone, email == null ? "" : email, email == null ? "" : email));
        originArgs.addAll(visitors);
        return jdbc.query("""
                SELECT submission_type, occurred_at, landing_page_slug, landing_path, variant_name, traffic_source,
                       utm_source, utm_medium, utm_campaign, utm_term, utm_content, gclid, fbclid, referrer,
                       device_type, os_name, os_version, browser_name, browser_version, ip_address, service_name
                FROM marketing.submissions
                WHERE business_id = ? AND (customer_phone = ? OR (?::text <> '' AND lower(customer_email) = ?)""" + byVisitor + """
                )
                ORDER BY occurred_at DESC LIMIT 20
                """, (rs, i) -> {
            String ip = rs.getString("ip_address");
            String where = ip == null ? null : places.computeIfAbsent(ip, k -> {
                String d = places.size() < 6 ? geo.describe(k, null) : null;
                return d == null ? "" : d;
            });
            String slug = rs.getString("landing_page_slug");
            return new Origin(rs.getString("submission_type"), iso(rs.getTimestamp("occurred_at")),
                    slug != null ? slug : rs.getString("landing_path"), rs.getString("variant_name"),
                    rs.getString("traffic_source"), rs.getString("utm_source"), rs.getString("utm_medium"),
                    rs.getString("utm_campaign"), rs.getString("utm_term"), rs.getString("utm_content"),
                    rs.getString("gclid") != null, rs.getString("fbclid") != null, rs.getString("referrer"),
                    rs.getString("device_type"), join(rs.getString("os_name"), rs.getString("os_version")),
                    join(rs.getString("browser_name"), rs.getString("browser_version")), ip,
                    where == null || where.isEmpty() ? null : where, rs.getString("service_name"));
        }, originArgs.toArray());
    }

    private static String uuidMarks(int n) {
        return String.join(", ", java.util.Collections.nCopies(n, "?::uuid"));
    }

    /** Browsers (visitor ids) tied to this person by a form, a text-consent tick or the lead row itself. */
    private List<String> visitorIds(LeadView lead) {
        String phone = lead.phoneNumber() == null ? "" : lead.phoneNumber();
        String email = lead.email() == null ? "" : lead.email().toLowerCase();
        if (phone.isEmpty() && email.isEmpty()) return List.of();
        return jdbc.queryForList("""
                SELECT v::text FROM (
                    SELECT visitor_id AS v FROM marketing.submissions
                     WHERE business_id = ? AND visitor_id IS NOT NULL AND (customer_phone = ? OR (?::text <> '' AND lower(customer_email) = ?))
                    UNION
                    SELECT visitor_id FROM lead_intake
                     WHERE business_id = ? AND visitor_id IS NOT NULL AND (phone_number = ? OR (?::text <> '' AND lower(email) = ?))
                    UNION
                    SELECT visitor_id FROM marketing.sms_consent
                     WHERE business_id = ? AND visitor_id IS NOT NULL AND phone_number = ?
                ) x LIMIT 12
                """, String.class, business.id(), phone, email, email, business.id(), phone, email, email, business.id(), phone);
    }

    private static final java.util.Set<String> OWN_HOSTS = java.util.Set.of("pmu-annakara.com", "akluxnails.com");

    private static String firstParam(String query, String key) {
        if (query == null) return null;
        for (String part : query.split("&")) {
            int eq = part.indexOf('=');
            if (eq > 0 && part.substring(0, eq).equals(key)) {
                try {
                    String v = java.net.URLDecoder.decode(part.substring(eq + 1), java.nio.charset.StandardCharsets.UTF_8);
                    return v.isBlank() ? null : v;
                } catch (IllegalArgumentException e) {
                    return null;
                }
            }
        }
        return null;
    }

    /** Source of this visit alone: its own landing URL parameters and referrer when the site sent them,
     * otherwise the attribution stored on the row. */
    static Visit visitOf(java.sql.ResultSet rs, boolean first) throws java.sql.SQLException {
        String landingUrl = rs.getString("landing_url");
        String q = landingUrl != null && landingUrl.contains("?") ? landingUrl.substring(landingUrl.indexOf('?') + 1) : null;
        String rawRef = landingUrl != null ? rs.getString("visit_referrer") : rs.getString("referrer");
        String referrer = rawRef == null || rawRef.isBlank() || OWN_HOSTS.stream().anyMatch(h -> rawRef.toLowerCase().contains(h)) ? null : rawRef;
        String src, med, camp, term, content, gclid, gbraid, wbraid, fbclid, msclkid;
        if (landingUrl != null) {
            src = firstParam(q, "utm_source"); med = firstParam(q, "utm_medium"); camp = firstParam(q, "utm_campaign");
            term = firstParam(q, "utm_term"); content = firstParam(q, "utm_content");
            gclid = firstParam(q, "gclid"); gbraid = firstParam(q, "gbraid"); wbraid = firstParam(q, "wbraid");
            fbclid = firstParam(q, "fbclid"); msclkid = firstParam(q, "msclkid");
        } else {
            src = rs.getString("utm_source"); med = rs.getString("utm_medium"); camp = rs.getString("utm_campaign");
            term = rs.getString("utm_term"); content = rs.getString("utm_content");
            gclid = rs.getString("gclid"); gbraid = rs.getString("gbraid"); wbraid = rs.getString("wbraid");
            fbclid = rs.getString("fbclid"); msclkid = rs.getString("msclkid");
        }
        String label = com.salonreview.landing.LandingTracking.classify(new com.salonreview.landing.LandingTracking(
                null, null, referrer, src, med, camp, term, content, fbclid, gclid, null, null, gbraid, wbraid, msclkid, null, null, false));
        String utm = java.util.stream.Stream.of(src, med, camp, term, content).filter(x -> x != null && !x.isBlank())
                .collect(java.util.stream.Collectors.joining(" / "));
        String click = gclid != null ? "gclid (Google Ads)" : gbraid != null || wbraid != null ? "gbraid/wbraid (Google Ads)"
                : fbclid != null ? "fbclid (Meta)" : msclkid != null ? "msclkid (Microsoft Ads)" : null;
        String landing = landingUrl != null ? landingUrl : rs.getString("landing_path");
        return new Visit(iso(rs.getTimestamp("occurred_at")), landing, label, referrer, utm.isEmpty() ? null : utm, click,
                join(rs.getString("device_type"), rs.getString("browser_name")), first);
    }

    private Journey journey(LeadView lead) {
        try {
            List<String> ids = visitorIds(lead);
            if (ids.isEmpty()) return new Journey(null, List.of(), List.of(), 0);
            List<Object> a = new java.util.ArrayList<>();
            a.add(business.id());
            a.addAll(ids);
            String in = uuidMarks(ids.size());
            List<java.util.Map.Entry<Boolean, Visit>> rows = new java.util.ArrayList<>();
            jdbc.query("""
                    SELECT occurred_at, landing_path, landing_url, referrer, visit_referrer, utm_source, utm_medium,
                           utm_campaign, utm_term, utm_content, gclid, gbraid, wbraid, fbclid, msclkid,
                           device_type, browser_name, is_first_visit
                    FROM marketing.visits WHERE business_id = ? AND visitor_id IN (%s)
                    ORDER BY occurred_at ASC LIMIT 100
                    """.formatted(in), rs -> {
                rows.add(java.util.Map.entry(rs.getBoolean("is_first_visit"), visitOf(rs, false)));
            }, a.toArray());
            if (rows.isEmpty() && ids.isEmpty()) return new Journey(null, List.of(), List.of(), 0);
            Visit first = null;
            List<Visit> visits = new java.util.ArrayList<>();
            for (int i = 0; i < rows.size(); i++) {
                Visit v = rows.get(i).getValue();
                boolean isFirst = i == 0;
                Visit marked = new Visit(v.at(), v.landing(), v.trafficSource(), v.referrer(), v.utm(), v.adClick(), v.device(), isFirst);
                if (isFirst) first = marked;
                visits.add(marked);
            }
            java.util.Collections.reverse(visits);
            List<Object> pa = new java.util.ArrayList<>();
            pa.add(business.id());
            pa.addAll(ids);
            Integer total = jdbc.queryForObject("SELECT count(*) FROM marketing.events WHERE business_id = ? AND event_type = 'page_view' AND session_id IN (%s)"
                    .formatted(in), Integer.class, pa.toArray());
            List<PageView> pages = jdbc.query("""
                    SELECT created_at, metadata->>'path' AS path, metadata->>'query' AS query FROM marketing.events
                    WHERE business_id = ? AND event_type = 'page_view' AND session_id IN (%s)
                    ORDER BY created_at DESC LIMIT 200
                    """.formatted(in), (rs, i) -> new PageView(iso(rs.getTimestamp("created_at")),
                    (rs.getString("path") == null ? "/" : rs.getString("path")) + (rs.getString("query") == null || rs.getString("query").isBlank() ? "" : "?" + rs.getString("query"))), pa.toArray());
            return new Journey(first, visits, pages, total == null ? pages.size() : total);
        } catch (RuntimeException e) {
            log.warn("Lead {} journey lookup failed: {}", lead.id(), e.toString());
            return new Journey(null, List.of(), List.of(), 0);
        }
    }

    /** The lead's Square customer plus duplicate profiles of the same person (same phone or email in this business). */
    private List<String> customerIds(LeadView lead) {
        return customerIdsOf(lead.squareCustomerId(), lead.phoneNumber(), lead.email());
    }

    /** Same as {@link #customerIds(LeadView)}, from the raw fields of a lead row. */
    /** Merged Square profiles of one business: old id to the surviving id, and the surviving id to its old ones. */
    private record Aliases(java.util.Map<String, String> currentOf, java.util.Map<String, List<String>> oldOf) {
    }

    private final TtlCache<Long, Aliases> aliasIndex = new TtlCache<>(60_000);

    private Aliases loadAliases(long businessId) {
        java.util.Map<String, String> currentOf = new java.util.HashMap<>();
        java.util.Map<String, List<String>> oldOf = new java.util.HashMap<>();
        jdbc.query("SELECT old_id, current_id FROM square_customer_alias WHERE business_id = ? AND current_id IS NOT NULL", rs -> {
            currentOf.put(rs.getString(1), rs.getString(2));
            oldOf.computeIfAbsent(rs.getString(2), k -> new java.util.ArrayList<>()).add(rs.getString(1));
        }, businessId);
        return new Aliases(currentOf, oldOf);
    }

    List<String> customerIdsOf(String squareCustomerId, String phoneNumber, String emailAddress) {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        if (squareCustomerId == null) return List.of();
        ids.add(squareCustomerId);
        String digits = phoneNumber == null ? "" : phoneNumber.replaceAll("\\D", "");
        String phone = digits.length() < 10 ? null : digits.substring(digits.length() - 10);
        String email = emailAddress == null || emailAddress.isBlank() ? null : emailAddress.trim().toLowerCase();
        if (phone != null || email != null) {
            ids.addAll(jdbc.queryForList("""
                    SELECT square_customer_id FROM square_customer WHERE business_id = ?
                      AND ((?::text IS NOT NULL AND right(regexp_replace(coalesce(phone_number, ''), '\\D', '', 'g'), 10) = ?)
                           OR (?::text IS NOT NULL AND lower(email_address) = ?))
                    """, String.class, business.id(), phone, phone, email, email));
        }
        // Square merged profiles: an id that is gone maps to the profile that survived, and the other ids of that
        // profile (old ones on earlier payments) belong to the same person.
        // One cached read of the whole alias table (a few hundred rows) instead of two queries for every lead.
        var aliases = aliasIndex.get(business.id(), () -> loadAliases(business.id()));
        for (String id : List.copyOf(ids)) {
            String current = aliases.currentOf().get(id);
            if (current != null) ids.add(current);
        }
        for (String id : List.copyOf(ids)) ids.addAll(aliases.oldOf().getOrDefault(id, List.of()));
        return List.copyOf(ids);
    }

    private static String marks(int n) {
        return String.join(", ", java.util.Collections.nCopies(n, "?"));
    }

    private Object[] args(long businessId, List<String> ids, Object... tail) {
        List<Object> a = new java.util.ArrayList<>();
        a.add(businessId);
        a.addAll(ids);
        a.addAll(List.of(tail));
        return a.toArray();
    }

    /** Appointments of the linked Square customer, read from the webhook-fed mirror (no Square call
     * except cached catalog names for the service labels). */
    List<Appointment> appointments(LeadView lead) {
        List<String> customers = customerIds(lead);
        if (customers.isEmpty()) return List.of();
        List<Object[]> rows = new java.util.ArrayList<>();
        jdbc.query("""
                SELECT square_booking_id, status, start_at, appointment_segments_json::text AS segments, seller_note, customer_note
                FROM square_booking WHERE business_id = ? AND square_customer_id IN (%s)
                ORDER BY start_at DESC NULLS LAST LIMIT 20
                """.formatted(marks(customers.size())), rs -> {
            rows.add(new Object[]{rs.getString(1), rs.getString(2), iso(rs.getTimestamp(3)), rs.getString(4), blankToNull(rs.getString(5)), blankToNull(rs.getString(6))});
        }, args(business.id(), customers));
        java.util.Set<String> variationIds = new java.util.LinkedHashSet<>();
        List<List<String>> perRow = new java.util.ArrayList<>();
        for (Object[] r : rows) {
            List<String> ids = new java.util.ArrayList<>();
            try {
                if (r[3] != null) json.readTree((String) r[3]).forEach(n -> {
                    String v = n.path("serviceVariationId").asText(null);
                    if (v != null) ids.add(v);
                });
            } catch (Exception ignored) {
                // unreadable segments: show the appointment without service names
            }
            variationIds.addAll(ids);
            perRow.add(ids);
        }
        java.util.Map<String, String> names = java.util.Map.of();
        if (!variationIds.isEmpty()) {
            try {
                names = squares.forBusiness(business.id()).catalogNames(variationIds);
            } catch (Exception e) {
                log.warn("Lead appointment service names unavailable: {}", e.toString());
            }
        }
        java.util.Map<String, java.math.BigDecimal> prices = java.util.Map.of();
        if (!variationIds.isEmpty()) {
            try {
                prices = squares.forBusiness(business.id()).catalogPrices(variationIds);
            } catch (Exception e) {
                log.warn("Lead appointment prices unavailable: {}", e.toString());
            }
        }
        java.util.Map<String, String> techs = new java.util.HashMap<>();
        jdbc.query("SELECT m.square_team_member_id, COALESCE(NULLIF(p.display_name, ''), p.name) FROM provider_square_member m "
                + "JOIN providers p ON p.id = m.provider_id WHERE p.business_id = ?", rs -> {
            techs.put(rs.getString(1), rs.getString(2));
        }, business.id());
        java.util.Map<java.time.LocalDate, java.math.BigDecimal> paidByDay = paidByDay(customers);
        java.time.ZoneId la = java.time.ZoneId.of("America/Los_Angeles");
        List<Appointment> out = new java.util.ArrayList<>();
        for (int i = 0; i < rows.size(); i++) {
            Object[] r = rows.get(i);
            java.util.Map<String, String> n = names;
            String services = perRow.get(i).stream().map(n::get).filter(java.util.Objects::nonNull).distinct()
                    .collect(java.util.stream.Collectors.joining(", "));
            String tech = null;
            Integer minutes = null;
            java.math.BigDecimal price = null;
            if (!perRow.get(i).isEmpty() && perRow.get(i).stream().allMatch(prices::containsKey)) {
                price = perRow.get(i).stream().map(prices::get).reduce(java.math.BigDecimal.ZERO, java.math.BigDecimal::add);
            }
            try {
                if (r[3] != null) {
                    int total = 0;
                    java.util.LinkedHashSet<String> names2 = new java.util.LinkedHashSet<>();
                    for (var seg : json.readTree((String) r[3])) {
                        total += seg.path("durationMinutes").asInt(0);
                        String tm = techs.get(seg.path("teamMemberId").asText(""));
                        if (tm != null) names2.add(tm);
                    }
                    minutes = total > 0 ? total : null;
                    tech = names2.isEmpty() ? null : String.join(", ", names2);
                }
            } catch (Exception ignored) {
                // unreadable segments: no technician or duration
            }
            java.math.BigDecimal paid = null;
            if (r[2] != null && "ACCEPTED".equals(r[1])) {
                paid = paidByDay.get(java.time.OffsetDateTime.parse((String) r[2]).atZoneSameInstant(la).toLocalDate());
            }
            String kind = null;
            if (!services.isEmpty() && services.toLowerCase().contains("consultation")) {
                kind = services.toLowerCase().contains("online") ? "ONLINE" : "OFFLINE";
            }
            out.add(new Appointment((String) r[0], (String) r[1], (String) r[2], services.isEmpty() ? null : services, tech, minutes, paid, kind, (String) r[4], (String) r[5], price));
        }
        return out;
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }

    private List<Refund> refunds(LeadView lead) {
        List<String> customers = customerIds(lead);
        if (customers.isEmpty()) return List.of();
        return jdbc.query("SELECT id, refunded_at, amount_cents, reason, decision FROM square_refund WHERE business_id = ? "
                        + "AND square_customer_id IN (" + marks(customers.size()) + ") ORDER BY refunded_at DESC LIMIT 50",
                (rs, i) -> new Refund(String.valueOf(rs.getLong(1)), rs.getTimestamp(2).toInstant().toString(),
                        java.math.BigDecimal.valueOf(rs.getLong(3), 2), rs.getString(4), rs.getString(5)), args(business.id(), customers));
    }

    private List<Payment> payments(LeadView lead) {
        List<String> customers = customerIds(lead);
        if (customers.isEmpty()) return List.of();
        java.time.ZoneId la = java.time.ZoneId.of("America/Los_Angeles");
        java.util.Set<java.time.LocalDate> visitDays = new java.util.HashSet<>();
        // Days of procedures that already happened. A payment on a consultation day (or on the day of a future procedure)
        // is not payment for a finished visit, so it counts as paid in advance, like any other deposit.
        jdbc.query("SELECT start_at FROM square_booking b WHERE business_id = ? AND status = 'ACCEPTED' AND start_at IS NOT NULL "
                + "AND start_at <= now() AND NOT " + ConsultationCatalog.isConsultationSql("b", consultations.ids(business.id()))
                + " AND square_customer_id IN (" + marks(customers.size()) + ")",
                rs -> { visitDays.add(rs.getTimestamp(1).toInstant().atZone(la).toLocalDate()); }, args(business.id(), customers));
        List<Payment> out = new java.util.ArrayList<>();
        jdbc.query("""
                SELECT p.square_payment_id, p.created_at, p.total_money, p.tip_money,
                       (SELECT string_agg(DISTINCT e->>'name', ', ') FROM jsonb_array_elements(COALESCE(o.line_items_json, '[]'::jsonb)) e) AS items
                FROM square_payment p LEFT JOIN square_order o ON o.business_id = p.business_id AND o.square_order_id = p.square_order_id
                WHERE p.business_id = ? AND p.status = 'COMPLETED' AND p.created_at IS NOT NULL
                  AND p.square_customer_id IN (%s) ORDER BY p.created_at DESC LIMIT 50
                """.formatted(marks(customers.size())), rs -> {
            var at = rs.getTimestamp(2).toInstant();
            if (visitDays.contains(at.atZone(la).toLocalDate())) return;
            java.math.BigDecimal tip = rs.getBigDecimal(4) == null ? java.math.BigDecimal.ZERO : rs.getBigDecimal(4);
            out.add(new Payment(rs.getString(1), at.toString(), rs.getBigDecimal(3).subtract(tip), tip, rs.getString(5)));
        }, args(business.id(), customers));
        return out;
    }

    private java.util.Map<java.time.LocalDate, java.math.BigDecimal> paidByDay(List<String> customerIds) {
        java.util.Map<java.time.LocalDate, java.math.BigDecimal> out = new java.util.HashMap<>();
        if (customerIds.isEmpty()) return out;
        jdbc.query("""
                SELECT (created_at AT TIME ZONE 'America/Los_Angeles')::date AS d, sum(total_money) - COALESCE(sum(tip_money), 0) AS amount
                FROM square_payment WHERE business_id = ? AND square_customer_id IN (%s) AND status = 'COMPLETED'
                GROUP BY 1
                """.formatted(marks(customerIds.size())), rs -> {
            out.put(rs.getDate(1).toLocalDate(), rs.getBigDecimal(2));
        }, args(business.id(), customerIds));
        return out;
    }

    /** Lifetime money and visits of the linked Square customer, from the payment mirror (tips reported apart). */
    /**
     * Procedures still ahead (accepted, in the future, not a consultation) with their catalog prices, and what was
     * paid in advance toward them: payments outside any visit day (deposits) made after the last visit that already happened.
     */
    static Outlook outlook(List<Appointment> appointments, Spend spend, List<Payment> payments, Instant now) {
        java.math.BigDecimal zero = java.math.BigDecimal.ZERO;
        Instant lastVisit = appointments.stream().filter(a -> "ACCEPTED".equals(a.status()) && a.consultKind() == null && a.startAt() != null)
                .map(a -> Instant.parse(a.startAt())).filter(t -> !t.isAfter(now)).max(Instant::compareTo).orElse(null);
        List<Upcoming> upcoming = appointments.stream()
                .filter(a -> "ACCEPTED".equals(a.status()) && a.consultKind() == null && a.startAt() != null
                        && Instant.parse(a.startAt()).isAfter(now))
                .sorted(java.util.Comparator.comparing(Appointment::startAt))
                .map(a -> new Upcoming(a.services(), a.startAt(), a.technician(), a.price())).toList();
        java.math.BigDecimal estimate = upcoming.stream().map(Upcoming::price).filter(java.util.Objects::nonNull)
                .reduce(zero, java.math.BigDecimal::add);
        boolean partial = upcoming.stream().anyMatch(u -> u.price() == null);
        java.math.BigDecimal inAdvance = payments.stream()
                .filter(p -> lastVisit == null || Instant.parse(p.at()).isAfter(lastVisit))
                .map(Payment::amount).reduce(zero, java.math.BigDecimal::add);
        java.math.BigDecimal prepaid = upcoming.isEmpty() ? zero : inAdvance.min(estimate.signum() > 0 ? estimate : inAdvance);
        java.math.BigDecimal remaining = upcoming.isEmpty() ? zero : estimate.subtract(prepaid).max(zero);
        // spend.total is every completed payment (tips apart), deposits included, so nothing is added on top.
        java.math.BigDecimal collected = spend == null ? zero : spend.total();
        return new Outlook(collected, upcoming, estimate, prepaid, remaining, partial);
    }

    /** Money picture of one lead without loading its whole card (used for per-campaign totals). */
    Outlook outlookOf(LeadView lead) {
        List<String> customers = customerIds(lead);
        if (customers.isEmpty()) return null;
        List<Payment> payments = payments(lead);
        Outlook o = outlook(appointments(lead), spend(lead), payments, Instant.now());
        // Money "from this lead": only what was paid from the lead's first day on. A client who came back through an ad
        // after paying years ago must not bring the old payments with them (the lead card keeps the lifetime total).
        // The exception is a deposit paid earlier toward the procedure the lead then booked: it already lowers what is
        // left to collect, so it has to count as collected, or the money would be in neither number.
        Instant since = Instant.parse(lead.createdAt()).atZone(java.time.ZoneId.of(LEAD_TZ)).toLocalDate()
                .atStartOfDay(java.time.ZoneId.of(LEAD_TZ)).toInstant();
        java.math.BigDecimal collected = collectedSince(customers, since).add(prepaidBefore(o, payments, since));
        return new Outlook(collected, o.upcoming(), o.estimate(), o.prepaid(), o.remaining(), o.partial());
    }

    /** The part of the prepaid amount that was paid before {@code since}. */
    static java.math.BigDecimal prepaidBefore(Outlook o, List<Payment> payments, Instant since) {
        java.math.BigDecimal zero = java.math.BigDecimal.ZERO;
        if (o.prepaid().signum() <= 0) return zero;
        java.math.BigDecimal fromSince = payments.stream().filter(p -> !Instant.parse(p.at()).isBefore(since))
                .map(Payment::amount).reduce(zero, java.math.BigDecimal::add);
        return o.prepaid().subtract(fromSince).max(zero);
    }

    /** The site's deposit flow (Book now, Book a procedure) writes this policy note on the booking it reserves. */
    static final String SITE_DEPOSIT_NOTE = "Deposit policy accepted online%";

    /** True when one of the customers reserved a procedure through the site's deposit flow from {@code since} on. */
    boolean siteDepositSince(List<String> customers, Instant since) {
        if (customers.isEmpty()) return false;
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM square_booking WHERE business_id = ? "
                + "AND created_at >= ? AND seller_note LIKE '" + SITE_DEPOSIT_NOTE + "' AND square_customer_id IN (" + marks(customers.size()) + "))",
                Boolean.class, withSince(business.id(), customers, since)));
    }

    /** Did the lead pay a deposit through the site (not by invoice) since its first day? */
    boolean siteDeposit(LeadView lead) {
        List<String> customers = customerIds(lead);
        Instant since = Instant.parse(lead.createdAt()).atZone(java.time.ZoneId.of(LEAD_TZ)).toLocalDate()
                .atStartOfDay(java.time.ZoneId.of(LEAD_TZ)).toInstant();
        return siteDepositSince(customers, since);
    }

    /** Everything the lead's client paid since the lead's first day (the same figure Collected uses). */
    java.math.BigDecimal collectedSinceFirstDay(LeadView lead) {
        List<String> customers = customerIds(lead);
        if (customers.isEmpty()) return java.math.BigDecimal.ZERO;
        Instant since = Instant.parse(lead.createdAt()).atZone(java.time.ZoneId.of(LEAD_TZ)).toLocalDate()
                .atStartOfDay(java.time.ZoneId.of(LEAD_TZ)).toInstant();
        return collectedSince(customers, since);
    }

    /** Completed payments (tips apart) of the customers from {@code since} on. */
    java.math.BigDecimal collectedSince(List<String> customers, Instant since) {
        if (customers.isEmpty()) return java.math.BigDecimal.ZERO;
        return jdbc.queryForObject("SELECT COALESCE(sum(total_money - COALESCE(tip_money, 0)), 0) FROM square_payment WHERE business_id = ? "
                + "AND status = 'COMPLETED' AND created_at >= ? AND square_customer_id IN (" + marks(customers.size()) + ")",
                java.math.BigDecimal.class, withSince(business.id(), customers, since));
    }

    private Object[] withSince(long businessId, List<String> ids, Instant since) {
        List<Object> a = new java.util.ArrayList<>();
        a.add(businessId);
        a.add(Timestamp.from(since));
        a.addAll(ids);
        return a.toArray();
    }

    private Spend spend(LeadView lead) {
        java.math.BigDecimal zero = java.math.BigDecimal.ZERO;
        List<String> customers = customerIds(lead);
        if (customers.isEmpty()) return new Spend(zero, zero, 0, null, null, null);
        var days = paidByDay(customers);
        java.math.BigDecimal total = days.values().stream().reduce(zero, java.math.BigDecimal::add);
        java.math.BigDecimal tips = jdbc.queryForObject("SELECT COALESCE(sum(tip_money), 0) FROM square_payment WHERE business_id = ? "
                + "AND square_customer_id IN (" + marks(customers.size()) + ") AND status = 'COMPLETED'", java.math.BigDecimal.class,
                args(business.id(), customers));
        var sorted = days.keySet().stream().sorted().toList();
        String next = jdbc.query("SELECT min(start_at) FROM square_booking WHERE business_id = ? AND square_customer_id IN ("
                        + marks(customers.size()) + ") AND status = 'ACCEPTED' AND start_at > now()",
                rs -> rs.next() ? iso(rs.getTimestamp(1)) : null, args(business.id(), customers));
        return new Spend(total, tips, days.size(), sorted.isEmpty() ? null : sorted.get(0).toString(),
                sorted.isEmpty() ? null : sorted.get(sorted.size() - 1).toString(), next);
    }

    /** This submission's own source: a Google click id wins, then the source classified when the form arrived, then the UTM source. */
    static String academySource(String gclid, String classified, String utmSource) {
        if (gclid != null && !gclid.isBlank()) return "Google Ads";
        if (classified != null && !classified.isBlank() && !"Unknown".equalsIgnoreCase(classified.trim())) return classified;
        return utmSource;
    }

    private static void put(java.util.Map<String, String> m, String k, String v) {
        if (v != null && !v.isBlank()) m.put(k, v.trim());
    }

    private static String yesNo(boolean b) {
        return b ? "yes" : "no";
    }

    private List<Form> forms(LeadView lead, List<Touch> touches) {
        List<Form> out = new java.util.ArrayList<>();
        String[] mailArr = emailsOf(lead).toArray(new String[0]);
        String tail = phoneTail(lead);
        out.addAll(jdbc.query("""
                SELECT a.id, a.kind, a.created_at, a.name, a.phone, a.email, a.course_name, a.message, a.source_page_url, a.utm_source,
                       a.utm_medium, a.utm_campaign, a.gclid, a.sms_consent, a.email_consent, a.status,
                       (SELECT li.traffic_source FROM lead_intake li WHERE li.business_id = a.business_id
                          AND li.external_id = 'academy:' || a.id LIMIT 1) AS submission_source
                FROM academy_lead a WHERE a.id IN (""" + ACADEMY_OF_LEAD + ") ORDER BY a.created_at",
                (rs, i) -> {
                    java.util.Map<String, String> f = new java.util.LinkedHashMap<>();
                    boolean course = "course_request".equals(rs.getString("kind"));
                    put(f, "Form", course ? "Academy course request" : "Academy newsletter signup");
                    put(f, "Name", rs.getString("name"));
                    put(f, "Phone", rs.getString("phone"));
                    put(f, "Email", rs.getString("email"));
                    put(f, "Course", rs.getString("course_name"));
                    put(f, "Message", rs.getString("message"));
                    put(f, "Page", rs.getString("source_page_url"));
                    put(f, "Source", academySource(rs.getString("gclid"), rs.getString("submission_source"), rs.getString("utm_source")));
                    put(f, "UTM medium", rs.getString("utm_medium"));
                    put(f, "UTM campaign", rs.getString("utm_campaign"));
                    put(f, "OK to text", yesNo(rs.getBoolean("sms_consent")));
                    put(f, "OK to email", yesNo(rs.getBoolean("email_consent")));
                    if ("duplicate".equals(rs.getString("status"))) put(f, "Funnel", "not restarted: repeat request within 14 days");
                    return new Form("a" + rs.getLong("id"), "academy", iso(rs.getTimestamp("created_at")), f);
                }, business.id(), tail, tail, mailArr, mailArr));
        if (touches.stream().anyMatch(t -> "Form".equals(t.channel()))) {
            out.addAll(jdbc.query("""
                    SELECT id, created_at, phone_number, given_name, email_address, original_traffic_source, marketing_traffic_source,
                           utm_source, utm_medium, utm_campaign, referrer, landing_page_slug, variant_name, device_type, os_name,
                           browser_name, sms_marketing_consent, email_marketing_consent, booking_service_name
                    FROM marketing.contacts WHERE business_id = ?
                      AND ((?::text IS NOT NULL AND right(regexp_replace(coalesce(phone_number, ''), '\\D', '', 'g'), 10) = ?)
                           OR (cardinality(?::text[]) > 0 AND lower(email_address) = ANY(?::text[])))
                    ORDER BY created_at
                    """, (rs, i) -> {
                        java.util.Map<String, String> f = new java.util.LinkedHashMap<>();
                        put(f, "Form", "Website contact form");
                        put(f, "Name", rs.getString("given_name"));
                        put(f, "Phone", rs.getString("phone_number"));
                        put(f, "Email", rs.getString("email_address"));
                        put(f, "Service", rs.getString("booking_service_name"));
                        put(f, "Landing page", rs.getString("landing_page_slug"));
                        put(f, "Variant", rs.getString("variant_name"));
                        put(f, "Source", rs.getString("original_traffic_source") != null ? rs.getString("original_traffic_source") : rs.getString("marketing_traffic_source"));
                        put(f, "UTM source", rs.getString("utm_source"));
                        put(f, "UTM medium", rs.getString("utm_medium"));
                        put(f, "UTM campaign", rs.getString("utm_campaign"));
                        put(f, "Referrer", rs.getString("referrer"));
                        put(f, "Device", join(join(rs.getString("device_type"), rs.getString("os_name")), rs.getString("browser_name")));
                        if (rs.getObject("sms_marketing_consent") != null) put(f, "OK to text", yesNo(rs.getBoolean("sms_marketing_consent")));
                        if (rs.getObject("email_marketing_consent") != null) put(f, "OK to email", yesNo(rs.getBoolean("email_marketing_consent")));
                        return new Form("c" + rs.getString("id"), "contact", iso(rs.getTimestamp("created_at")), f);
                    }, business.id(), tail, tail, mailArr, mailArr));
        }
        return out;
    }

    private static final java.util.Map<String, String> FUNNEL_EMAIL = java.util.Map.of(
            "confirm_email", "Academy auto funnel: request confirmation",
            "reviews_email", "Academy auto funnel: student reviews (day 1)",
            "checkin", "Academy auto funnel: check-in (day 3)",
            "payment_email", "Academy auto funnel: payment plans (day 7)");

    /** Ids at or below this are rows of mailchimp_sent_email; ids between it and 0 are Academy funnel touches. */
    private static final long LOG_ID_BASE = 1_000_000_000L;

    private static String phoneTail(LeadView lead) {
        String d = lead.phoneNumber() == null ? "" : lead.phoneNumber().replaceAll("\\D", "");
        return d.length() < 10 ? null : d.substring(d.length() - 10);
    }

    /** The lead's own email plus the emails of its Square customer profiles. */
    private List<String> emailsOf(LeadView lead) {
        java.util.LinkedHashSet<String> out = new java.util.LinkedHashSet<>();
        if (lead.email() != null && !lead.email().isBlank()) out.add(lead.email().trim().toLowerCase());
        List<String> ids = customerIds(lead);
        if (!ids.isEmpty()) {
            out.addAll(jdbc.queryForList("SELECT lower(email_address) FROM square_customer WHERE business_id = ? AND square_customer_id IN ("
                    + marks(ids.size()) + ") AND coalesce(email_address, '') <> ''", String.class, args(business.id(), ids)));
        }
        return List.copyOf(out);
    }

    private static String logKind(String title, String subject) {
        String t = title == null ? "" : title;
        if (t.startsWith("consultation_follow_up info")) return "Consultation follow-up: info email";
        if (t.startsWith("consultation_follow_up offer")) return "Consultation follow-up: last-chance offer";
        if (t.startsWith("lead_follow_up")) return "Website lead nudge: email";
        return subject != null && !subject.isBlank() ? subject : t;
    }

    private static final String ACADEMY_OF_LEAD = """
            SELECT id FROM academy_lead WHERE business_id = ?
              AND ((?::text IS NOT NULL AND right(regexp_replace(coalesce(phone, ''), '\\D', '', 'g'), 10) = ?)
                   OR (cardinality(?::text[]) > 0 AND lower(email) = ANY(?::text[])))
            """;

    private static final long FEED_ID_BASE = 10_000_000_000_000L;
    private static final java.time.Duration FEED_TTL = java.time.Duration.ofMinutes(5);
    private record CachedFeed(java.time.Instant at, List<com.salonreview.sms.MailchimpClient.MemberEvent> events) {}
    private final java.util.concurrent.ConcurrentHashMap<String, CachedFeed> feedCache = new java.util.concurrent.ConcurrentHashMap<>();

    /** Mailchimp's own record of sends, opens and clicks for these addresses, cached for a few minutes. Never fails the card. */
    private List<com.salonreview.sms.MailchimpClient.MemberEvent> mailchimpFeed(List<String> mails) {
        if (mailchimpClient == null || mailchimpConfigs == null || mails.isEmpty()) return List.of();
        var config = mailchimpConfigs.findByBusinessId(business.id()).filter(com.salonreview.domain.MailchimpConfig::isConfigured).orElse(null);
        if (config == null || config.getAudienceId() == null || config.getAudienceId().isBlank()) return List.of();
        List<com.salonreview.sms.MailchimpClient.MemberEvent> all = new java.util.ArrayList<>();
        for (String mail : mails) {
            String key = business.id() + "|" + mail;
            CachedFeed c = feedCache.get(key);
            if (c == null || c.at().plus(FEED_TTL).isBefore(java.time.Instant.now())) {
                try {
                    c = new CachedFeed(java.time.Instant.now(), mailchimpClient.fetchMemberActivity(config, mail));
                    feedCache.put(key, c);
                } catch (java.io.IOException | RuntimeException e) {
                    log.warn("Mailchimp activity for a lead email unavailable: {}", e.toString());
                    if (c == null) continue;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    continue;
                }
            }
            all.addAll(c.events());
        }
        return all;
    }

    private record Activity(String openedAt, String clickedAt) {}

    private static Activity feedActivity(List<com.salonreview.sms.MailchimpClient.MemberEvent> feed, String campaignId) {
        java.time.Instant open = null, click = null;
        for (var e : feed) {
            if (!e.campaignId().equals(campaignId)) continue;
            if (e.type().equals("open") && (open == null || e.at().isBefore(open))) open = e.at();
            if (e.type().equals("click") && (click == null || e.at().isBefore(click))) click = e.at();
        }
        return new Activity(open == null ? null : open.toString(), click == null ? null : click.toString());
    }

    private static long feedCode(String campaignId) {
        try { return FEED_ID_BASE + Long.parseLong(campaignId, 16); } catch (NumberFormatException e) { return 0; }
    }

    List<EmailSent> emails(LeadView lead) {
        List<String> mails = emailsOf(lead);
        String[] mailArr = mails.toArray(new String[0]);
        String tail = phoneTail(lead);
        List<com.salonreview.sms.MailchimpClient.MemberEvent> feed = mailchimpFeed(mails);
        java.util.Set<String> known = new java.util.HashSet<>();
        List<EmailSent> out = new java.util.ArrayList<>(jdbc.query("""
                SELECT id, automation_key, created_at, opened_at, email_clicked_at, content_html IS NOT NULL AS has_content
                FROM winback_email_send WHERE business_id = ? AND state = 'SENT'
                  AND (square_customer_id = ? OR (?::text IS NOT NULL AND lower(email_address) = lower(?::text)))
                ORDER BY created_at DESC LIMIT 100
                """, (rs, i) -> new EmailSent(rs.getLong("id"), rs.getString("automation_key"), iso(rs.getTimestamp("created_at")),
                iso(rs.getTimestamp("opened_at")), iso(rs.getTimestamp("email_clicked_at")), rs.getBoolean("has_content")),
                business.id(), lead.squareCustomerId() == null ? "" : lead.squareCustomerId(), lead.email(), lead.email()));
        // Academy funnel emails: Mailchimp campaigns tracked per touch, listed with the negative touch id.
        out.addAll(jdbc.query("""
                SELECT t.id, t.step, t.created_at, t.opened_at, t.clicked_at FROM academy_lead_touch t
                WHERE t.channel = 'email' AND t.state = 'sent' AND t.campaign_id IS NOT NULL
                  AND t.lead_id IN (""" + ACADEMY_OF_LEAD + ")",
                (rs, i) -> new EmailSent(-rs.getLong("id"), FUNNEL_EMAIL.getOrDefault(rs.getString("step"), "Academy auto funnel: " + rs.getString("step")),
                iso(rs.getTimestamp("created_at")), iso(rs.getTimestamp("opened_at")), iso(rs.getTimestamp("clicked_at")), true),
                business.id(), tail, tail, mailArr, mailArr));
        // Every other single-recipient Mailchimp email (consultation follow-up, website nudge, ...).
        if (!mails.isEmpty()) {
            out.addAll(jdbc.query("""
                    SELECT e.id, e.campaign_title, e.subject, e.sent_at, e.campaign_id FROM mailchimp_sent_email e
                    WHERE e.business_id = ? AND lower(e.email) = ANY(?::text[])
                      AND NOT EXISTS (SELECT 1 FROM winback_email_send w WHERE w.mailchimp_campaign_id = e.campaign_id)
                      AND NOT EXISTS (SELECT 1 FROM academy_lead_touch t WHERE t.campaign_id = e.campaign_id)
                    ORDER BY e.sent_at DESC LIMIT 100
                    """, (rs, i) -> {
                        known.add(rs.getString("campaign_id"));
                        var act = feedActivity(feed, rs.getString("campaign_id"));
                        return new EmailSent(-(LOG_ID_BASE + rs.getLong("id")), logKind(rs.getString("campaign_title"), rs.getString("subject")),
                                iso(rs.getTimestamp("sent_at")), act.openedAt(), act.clickedAt(), true);
                    }, business.id(), (Object) mailArr));
        }
        // Emails sent straight from Mailchimp (campaigns, journeys) that our own tables do not know about.
        known.addAll(jdbc.queryForList("SELECT mailchimp_campaign_id FROM winback_email_send WHERE business_id = ? AND mailchimp_campaign_id IS NOT NULL AND lower(email_address) = ANY(?::text[])",
                String.class, business.id(), (Object) mailArr));
        known.addAll(jdbc.queryForList("SELECT t.campaign_id FROM academy_lead_touch t WHERE t.campaign_id IS NOT NULL AND t.lead_id IN (" + ACADEMY_OF_LEAD + ")",
                String.class, business.id(), tail, tail, mailArr, mailArr));
        feed.stream().filter(e -> e.type().equals("sent") && !known.contains(e.campaignId())).forEach(sent -> {
            known.add(sent.campaignId());
            var act = feedActivity(feed, sent.campaignId());
            long code = feedCode(sent.campaignId());
            if (code > 0) out.add(new EmailSent(-code, sent.title() == null || sent.title().isBlank() ? "Mailchimp" : sent.title().trim(),
                    sent.at().toString(), act.openedAt(), act.clickedAt(), true));
        });
        out.sort(java.util.Comparator.comparing(EmailSent::sentAt, java.util.Comparator.nullsLast(java.util.Comparator.reverseOrder())));
        return out;
    }

    /** Stored HTML of one email sent to this lead (checked against the lead's customer id or email). */
    /** A file of one of this person's own emails (the same set the card lists). */
    public java.util.Optional<com.salonreview.attachment.AttachmentFile> emailAttachment(long leadId, long attachmentId) {
        LeadView lead = find(leadId);
        boolean theirs = new com.salonreview.email.EmailStore(jdbc).forPerson(business.id(), lead.phoneNumber(), emailsOf(lead))
                .stream().anyMatch(e -> e.attachments().stream().anyMatch(a -> a.id() == attachmentId));
        return theirs ? new com.salonreview.attachment.AttachmentStore(jdbc).open(business.id(), attachmentId)
                : java.util.Optional.empty();
    }

    public String emailHtml(long leadId, long emailId) {
        LeadView lead = find(leadId);
        if (emailId < 0) return campaignEmailHtml(lead, -emailId);
        List<String> html = jdbc.queryForList("""
                SELECT content_html FROM winback_email_send WHERE id = ? AND business_id = ? AND content_html IS NOT NULL
                  AND (square_customer_id = ? OR (?::text IS NOT NULL AND lower(email_address) = lower(?::text)))
                """, String.class, emailId, business.id(), lead.squareCustomerId() == null ? "" : lead.squareCustomerId(),
                lead.email(), lead.email());
        if (html.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such email");
        return html.get(0);
    }

    private String campaignEmailHtml(LeadView lead, long code) {
        String[] mailArr = emailsOf(lead).toArray(new String[0]);
        String tail = phoneTail(lead);
        List<String> campaigns;
        if (code > FEED_ID_BASE) {
            campaigns = mailchimpFeed(java.util.Arrays.asList(mailArr)).stream().map(com.salonreview.sms.MailchimpClient.MemberEvent::campaignId)
                    .filter(id -> feedCode(id) == code).distinct().toList();
        } else if (code > LOG_ID_BASE) {
            campaigns = jdbc.queryForList("SELECT campaign_id FROM mailchimp_sent_email WHERE id = ? AND business_id = ? AND lower(email) = ANY(?::text[])",
                    String.class, code - LOG_ID_BASE, business.id(), (Object) mailArr);
        } else {
            campaigns = jdbc.queryForList("SELECT t.campaign_id FROM academy_lead_touch t WHERE t.id = ? AND t.campaign_id IS NOT NULL AND t.lead_id IN ("
                    + ACADEMY_OF_LEAD + ")", String.class, code, business.id(), tail, tail, mailArr, mailArr);
        }
        var config = mailchimpConfigs.findByBusinessId(business.id()).filter(com.salonreview.domain.MailchimpConfig::isConfigured).orElse(null);
        if (campaigns.isEmpty() || config == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such email");
        try {
            String html = mailchimpClient.fetchCampaignHtml(config, campaigns.get(0));
            if (html == null || html.isBlank()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such email");
            return html;
        } catch (java.io.IOException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Mailchimp is unavailable");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, "Mailchimp is unavailable");
        }
    }

    private static String join(String a, String b) {
        if (a == null) return null;
        return b == null ? a : a + " " + b;
    }

    /** Lead id for a phone number, used by the Telegram "Open lead" link. */
    public Long lookupByPhone(String phone) {
        String digits = phone == null ? "" : phone.replaceAll("\\D", "");
        if (digits.isEmpty()) return null;
        List<Long> ids = jdbc.queryForList("SELECT id FROM (SELECT l.*, " + KEY
                + " AS k FROM lead_intake l WHERE business_id = ? AND outcome <> 'DUPLICATE') t WHERE k = ? "
                + "ORDER BY created_at, id LIMIT 1", Long.class, business.id(), digits);
        return ids.isEmpty() ? null : ids.get(0);
    }

    public void update(long id, UpdateRequest req, String by) {
        if (OUTDATED.equals(req.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Outdated is a system archive: leads can leave it, never enter it");
        }
        if (req.status() != null && !STATUSES.contains(req.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown status");
        }
        String reason = req.lostReason() == null ? null : req.lostReason().trim().toUpperCase();
        String comment = req.lostComment() == null || req.lostComment().isBlank() ? null : req.lostComment().trim();
        if ("LOST".equals(req.status())) {
            if (reason == null || !LOST_REASONS.contains(reason)) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "lost reason required");
            }
            if ("OTHER".equals(reason) && comment == null) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "comment required for reason OTHER");
            }
        }
        boolean reasonOnly = req.status() == null && reason != null;
        if (reasonOnly) {
            if (!"LOST".equals(find(id).status())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "lost reason applies only to lost leads");
            if (!LOST_REASONS.contains(reason)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown lost reason");
            if ("OTHER".equals(reason) && comment == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "comment required for reason OTHER");
        }
        String source = req.source() == null || req.source().isBlank() ? null : req.source().trim();
        if (source != null) {
            if (!SOURCES.contains(source)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown source");
            if (!find(id).sourceEditable()) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "source is known and locked");
        }
        Timestamp callback = null;
        if (req.callbackAt() != null && !req.callbackAt().isBlank()) {
            try {
                callback = Timestamp.from(Instant.parse(req.callbackAt()));
            } catch (Exception e) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "callbackAt must be an ISO instant");
            }
        }
        boolean clear = Boolean.TRUE.equals(req.clearCallback());
        LeadView current = find(id);
        if (clear && "CONTACTED".equals(req.status() != null ? req.status() : current.status())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An In progress lead needs a next step: set a new reminder instead of clearing it");
        }
        if ("CONTACTED".equals(req.status()) && callback == null && !clear
                && (current.callbackAt() == null || Instant.parse(current.callbackAt()).isBefore(Instant.now()))) {
            callback = Timestamp.from(Instant.now().plus(java.time.Duration.ofDays(FOLLOW_UP_DAYS)));
        }
        jdbc.update("""
                UPDATE lead_intake SET
                  status = COALESCE(?::text, status),
                  lost_reason = CASE WHEN ?::text = 'LOST' THEN ?::text WHEN ?::text IS NOT NULL THEN NULL ELSE lost_reason END,
                  lost_comment = CASE WHEN ?::text = 'LOST' THEN ?::text WHEN ?::text IS NOT NULL THEN NULL ELSE lost_comment END,
                  lost_at = CASE WHEN ?::text = 'LOST' THEN now() WHEN ?::text IS NOT NULL THEN NULL ELSE lost_at END,
                  updated_by = ?, updated_at = now()
                WHERE id = ? AND business_id = ?
                """, req.status(), req.status(), reason, req.status(), req.status(), comment, req.status(),
                req.status(), req.status(), by, id, business.id());
        if (reasonOnly) {
            jdbc.update("UPDATE lead_intake SET lost_reason = ?, lost_comment = ?, updated_by = ?, updated_at = now() WHERE id = ? AND business_id = ?",
                    reason, comment, by, id, business.id());
            addEvent(id, "LOST_REASON", comment == null ? reason : reason + ": " + comment, by);
        }
        if (req.status() != null && !"NEW".equals(req.status()) && !"CONTACTED".equals(req.status())) closeReminders(id);
        if (clear) closeReminders(id);
        else if (callback != null) replaceReminders(id, callback.toInstant(), "MANUAL", by, false);
        if (source != null) {
            jdbc.update("UPDATE lead_intake SET source = ?, source_manual = TRUE WHERE id = ? AND business_id = ?", source, id, business.id());
            addEvent(id, "SOURCE", source, by);
            String customer = find(id).squareCustomerId();
            if (customer != null) intake.tagSource(business.id(), customer, source);
        }
        if (req.status() != null) addEvent(id, "STATUS", req.status(), by);
        if ("LOST".equals(req.status())) addEvent(id, "LOST_REASON", comment == null ? reason : reason + ": " + comment, by);
        if (callback != null) addEvent(id, "CALLBACK", callback.toInstant().toString(), by);
        if (clear) addEvent(id, "CALLBACK_CLEARED", null, by);
    }

    static final java.time.LocalTime DEFAULT_REMINDER_TIME = java.time.LocalTime.of(9, 0);
    static final int MAX_REMINDER_DAYS = 365;

    /** Resolves "N days" or a calendar date plus an optional time of day (Pacific time, 9:00 by default) to an instant. */
    static Instant reminderDue(Integer days, String date, String time, Instant now) {
        try {
            java.time.LocalDate day;
            if (date != null && !date.isBlank()) day = java.time.LocalDate.parse(date.trim());
            else if (days != null) day = now.atZone(PT).toLocalDate().plusDays(days);
            else throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "days or date required");
            java.time.LocalTime at = time == null || time.isBlank() ? DEFAULT_REMINDER_TIME : java.time.LocalTime.parse(time.trim());
            Instant due = day.atTime(at).atZone(PT).toInstant();
            if (!due.isAfter(now)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reminder must be in the future");
            if (due.isAfter(now.plus(java.time.Duration.ofDays(MAX_REMINDER_DAYS)))) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "reminder is too far ahead");
            return due;
        } catch (java.time.format.DateTimeParseException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "bad date or time");
        }
    }

    private static String cleanNote(String note) {
        if (note == null || note.isBlank()) return null;
        String n = note.trim();
        if (n.length() > 500) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "note is too long");
        return n;
    }

    private static final String REMINDER_COLUMNS = "id, due_at, note, origin, created_by, fired_at";

    private final RowMapper<Reminder> reminderMapper = (rs, i) -> new Reminder(rs.getLong("id"), iso(rs.getTimestamp("due_at")),
            rs.getString("note"), rs.getString("origin"), rs.getString("created_by"), rs.getTimestamp("fired_at") != null);

    /** Open reminders of the person, soonest first. */
    public List<Reminder> reminders(long leadId) {
        return jdbc.query("SELECT " + REMINDER_COLUMNS + " FROM lead_reminders WHERE lead_id = ? AND business_id = ? AND done_at IS NULL ORDER BY due_at, id",
                reminderMapper, leadId, business.id());
    }

    /** lead_intake.callback_at stays the soonest open reminder: list sorting, overdue flags and the digest read it. */
    private void syncCallback(long leadId) {
        jdbc.update("""
                UPDATE lead_intake li SET
                  callback_at = n.due_at,
                  callback_reminded = COALESCE(n.fired_at IS NOT NULL, FALSE)
                FROM (SELECT l.id, (SELECT due_at FROM lead_reminders r WHERE r.lead_id = l.id AND r.done_at IS NULL ORDER BY due_at, id LIMIT 1) AS due_at,
                             (SELECT fired_at FROM lead_reminders r WHERE r.lead_id = l.id AND r.done_at IS NULL ORDER BY due_at, id LIMIT 1) AS fired_at
                      FROM lead_intake l WHERE l.id = ?) n
                WHERE li.id = n.id AND li.business_id = ?
                """, leadId, business.id());
    }

    private long addReminder(long leadId, Instant due, String note, String origin, String by, boolean fired) {
        long id = jdbc.queryForObject("""
                INSERT INTO lead_reminders (business_id, lead_id, due_at, note, origin, created_by, fired_at)
                VALUES (?, ?, ?, ?, ?, ?, CASE WHEN ? THEN now() END) RETURNING id
                """, Long.class, business.id(), leadId, Timestamp.from(due), note, origin, by, fired);
        syncCallback(leadId);
        return id;
    }

    /** Closes every open reminder and leaves exactly this one (single-callback semantics for system and legacy writers). */
    private void replaceReminders(long leadId, Instant due, String origin, String by, boolean fired) {
        jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE lead_id = ? AND business_id = ? AND done_at IS NULL", leadId, business.id());
        addReminder(leadId, due, null, origin, by, fired);
    }

    private void closeReminders(long leadId) {
        jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE lead_id = ? AND business_id = ? AND done_at IS NULL", leadId, business.id());
        syncCallback(leadId);
    }

    public Reminder addReminder(long id, ReminderRequest req, String by) {
        LeadView lead = find(id);
        if (!"NEW".equals(lead.status()) && !"CONTACTED".equals(lead.status())) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "lead is closed");
        Instant due = reminderDue(req.days(), req.date(), req.time(), Instant.now());
        long rid = addReminder(lead.id(), due, cleanNote(req.note()), "MANUAL", by, false);
        addEvent(lead.id(), "CALLBACK", due.toString(), by);
        noteEvent(lead.id(), cleanNote(req.note()), by);
        return reminders(lead.id()).stream().filter(r -> r.id() == rid).findFirst().orElseThrow();
    }

    public void editReminder(long id, long reminderId, ReminderRequest req, String by) {
        LeadView lead = find(id);
        Instant due = null;
        if (req.days() != null || (req.date() != null && !req.date().isBlank())) due = reminderDue(req.days(), req.date(), req.time(), Instant.now());
        else if (req.time() != null && !req.time().isBlank()) {
            Instant cur = jdbc.query("SELECT due_at FROM lead_reminders WHERE id = ? AND lead_id = ? AND business_id = ? AND done_at IS NULL",
                    rs -> rs.next() ? rs.getTimestamp(1).toInstant() : null, reminderId, lead.id(), business.id());
            if (cur == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such reminder");
            due = reminderDue(null, cur.atZone(PT).toLocalDate().toString(), req.time(), Instant.now());
        }
        String note = req.note() == null ? null : cleanNote(req.note());
        String oldNote = jdbc.query("SELECT note FROM lead_reminders WHERE id = ? AND lead_id = ? AND business_id = ?",
                rs -> rs.next() ? rs.getString(1) : null, reminderId, lead.id(), business.id());
        boolean clearNote = req.note() != null && note == null;
        int n = jdbc.update("""
                UPDATE lead_reminders SET due_at = COALESCE(?::timestamptz, due_at),
                  fired_at = CASE WHEN ?::timestamptz IS NOT NULL THEN NULL ELSE fired_at END,
                  note = CASE WHEN ? THEN NULL WHEN ?::text IS NOT NULL THEN ?::text ELSE note END
                WHERE id = ? AND lead_id = ? AND business_id = ? AND done_at IS NULL
                """, due == null ? null : Timestamp.from(due), due == null ? null : Timestamp.from(due), clearNote, note, note,
                reminderId, lead.id(), business.id());
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such reminder");
        syncCallback(lead.id());
        if (due != null) addEvent(lead.id(), "CALLBACK", due.toString(), by);
        if (note != null && !note.equals(oldNote)) noteEvent(lead.id(), note, by);
    }

    /** A note typed into a reminder is also a regular note, so it shows among all the lead's notes. */
    private void noteEvent(long leadId, String note, String by) {
        if (note != null && !note.isBlank()) addEvent(leadId, "NOTE", note, by);
    }

    public void deleteReminder(long id, long reminderId, String by) {
        LeadView lead = find(id);
        if ("CONTACTED".equals(lead.status()) && reminders(lead.id()).size() <= 1) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "An In progress lead needs a next step: set another reminder first, or change the status");
        }
        int n = jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE id = ? AND lead_id = ? AND business_id = ? AND done_at IS NULL",
                reminderId, lead.id(), business.id());
        if (n == 0) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such reminder");
        syncCallback(lead.id());
        if (reminders(lead.id()).isEmpty()) addEvent(lead.id(), "CALLBACK_CLEARED", null, by);
    }

    /**
     * The manager got through: the lead is CONTACTED, reminders that were due are done, and the next follow-up is
     * scheduled (2 days by default; the caller picks days or a date, or none).
     */
    public void reachedOut(long id, ReachedOutRequest req, String by) {
        LeadView lead = find(id);
        if (!"NEW".equals(lead.status()) && !"CONTACTED".equals(lead.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "lead is closed");
        }
        boolean none = req != null && Boolean.TRUE.equals(req.none());
        String skipReason = none && req.skipReason() != null ? req.skipReason().trim().toUpperCase() : null;
        if (none && (skipReason == null || !SKIP_REASONS.contains(skipReason))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "skipReason is required without a follow-up");
        }
        Instant now = Instant.now();
        Instant due;
        String note;
        if (none) {
            // An In progress lead always has a next step: "no follow-up" still leaves a check-in reminder, so it is never forgotten.
            due = reminderDue(SKIP_CHECK_DAYS, null, null, now);
            note = SKIP_CHECK_NOTE + skipReason + ". Check whether the client wrote or booked.";
        } else {
            boolean picked = req != null && (req.days() != null || (req.date() != null && !req.date().isBlank()));
            due = reminderDue(picked ? req.days() : Integer.valueOf(FOLLOW_UP_DAYS), picked ? req.date() : null, req == null ? null : req.time(), now);
            note = req == null ? null : cleanNote(req.note());
        }
        jdbc.update("UPDATE lead_intake SET status = 'CONTACTED', updated_by = ?, updated_at = now() WHERE id = ? AND business_id = ?",
                by, lead.id(), business.id());
        jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE lead_id = ? AND business_id = ? AND done_at IS NULL AND due_at <= now()",
                lead.id(), business.id());
        addReminder(lead.id(), due, note, none ? "SKIP_CHECK" : "REACHED_OUT", by, false);
        if ("NEW".equals(lead.status())) addEvent(lead.id(), "STATUS", "CONTACTED", by);
        addEvent(lead.id(), "REACHED_OUT", none ? "none:" + skipReason : String.valueOf(java.time.temporal.ChronoUnit.DAYS.between(now.atZone(PT).toLocalDate(), due.atZone(PT).toLocalDate())), by);
        addEvent(lead.id(), "CALLBACK", due.toString(), by);
        noteEvent(lead.id(), note, by);
    }

    /** Today 10:00 Pacific when that is still ahead, otherwise tomorrow 10:00. */
    static Instant nextAutoNextStepTime(Instant now) {
        java.time.ZonedDateTime today = now.atZone(PT).toLocalDate().atTime(AUTO_NEXT_STEP_HOUR, 0).atZone(PT);
        return today.toInstant().isAfter(now) ? today.toInstant() : today.plusDays(1).toInstant();
    }

    /**
     * Every In progress (CONTACTED) lead must have a next step, a reminder that is still open. The app refuses to remove it,
     * and this check, run every few minutes, puts one on any lead that slipped through (older data, any other path): a reminder
     * at 10:00 with a note saying why it was set.
     */
    public int ensureNextSteps() {
        int total = 0;
        for (long businessId : intake.enabledBusinesses()) total += ensureNextSteps(businessId);
        return total;
    }

    int ensureNextSteps(long businessId) {
        List<Long> ids = jdbc.queryForList("""
                SELECT l.id FROM lead_intake l
                WHERE l.business_id = ? AND l.status = 'CONTACTED' AND l.outcome <> 'DUPLICATE'
                  AND NOT EXISTS (SELECT 1 FROM lead_reminders r WHERE r.lead_id = l.id AND r.done_at IS NULL)
                """, Long.class, businessId);
        if (ids.isEmpty()) return 0;
        Instant due = nextAutoNextStepTime(Instant.now());
        for (long id : ids) {
            jdbc.update("INSERT INTO lead_reminders (business_id, lead_id, due_at, note, origin, created_by) VALUES (?, ?, ?, ?, 'AUTO_NEXT_STEP', 'System')",
                    businessId, id, Timestamp.from(due), AUTO_NEXT_STEP_NOTE);
            jdbc.update("UPDATE lead_intake SET callback_at = ?, callback_reminded = FALSE WHERE id = ? AND business_id = ?", Timestamp.from(due), id, businessId);
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'CALLBACK', ?, 'System')", id, businessId, due.toString());
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'NOTE', ?, 'System')", id, businessId, AUTO_NEXT_STEP_NOTE);
        }
        log.info("Set an automatic next step on {} In progress leads of business {}", ids.size(), businessId);
        return ids.size();
    }

    static final Set<String> ATTEMPT_CHANNELS = Set.of("CALL", "SMS", "MESSAGE");

    /** One unanswered attempt: logs it, makes sure the lead is CONTACTED and schedules the next try in 2 days. */
    /**
     * "Handled outside SMS": the client wrote, a person dealt with it another way (email, call, WhatsApp, a country the
     * texting number cannot reach). Logged as a contact so the chat leaves the needs-reply queue, for a lead in any status,
     * and changes nothing else: no status change, no reminder.
     */
    public void markHandled(long id, String by) {
        LeadView lead = find(id);
        addEvent(lead.id(), "CALL", "Handled outside SMS", by);
    }

    public void recordAttempt(long id, String channel, String by) {
        String ch = channel == null || channel.isBlank() ? null : channel.trim().toUpperCase();
        if (ch != null && !ATTEMPT_CHANNELS.contains(ch)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown channel");
        LeadView lead = find(id);
        if (!"NEW".equals(lead.status()) && !"CONTACTED".equals(lead.status())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "lead is closed");
        }
        jdbc.update("UPDATE lead_intake SET status = 'CONTACTED', updated_by = ?, updated_at = now() WHERE id = ? AND business_id = ?",
                by, lead.id(), business.id());
        replaceReminders(lead.id(), Instant.now().plus(java.time.Duration.ofDays(FOLLOW_UP_DAYS)), "ATTEMPT", by, false);
        if ("NEW".equals(lead.status())) addEvent(id, "STATUS", "CONTACTED", by);
        addEvent(id, "ATTEMPT", ch, by);
    }

    /**
     * Moves leads to BOOKED when their Square customer has an accepted procedure (consultations do not count):
     * made after the lead's last touch, or still upcoming for a lead that is not LOST.
     */
    public int autoBook() {
        int total = 0;
        for (long businessId : intake.enabledBusinesses()) total += autoBook(businessId, null);
        return total;
    }

    /** Immediate variant for one Square customer, called when a booking webhook lands so the lead never sits in NEW. */
    public int autoBookCustomer(long businessId, String squareCustomerId) {
        if (squareCustomerId == null || squareCustomerId.isBlank() || !intake.enabledBusinesses().contains(businessId)) return 0;
        return autoBook(businessId, squareCustomerId);
    }

    private int autoBook(long businessId, String onlyCustomer) {
        var rows = jdbc.queryForList("""
                WITH keyed AS (
                  SELECT l.*, %s AS k FROM lead_intake l WHERE outcome <> 'DUPLICATE' AND business_id = ?
                ), agg AS (
                  SELECT k, (array_agg(square_customer_id ORDER BY (square_customer_id IS NULL), created_at))[1] AS customer,
                         max(created_at) AS last_touch
                  FROM keyed GROUP BY k
                ), f AS (
                  SELECT DISTINCT ON (k) * FROM keyed ORDER BY k, created_at, id
                )
                UPDATE lead_intake li SET status = 'BOOKED', callback_at = NULL, lost_reason = NULL, lost_comment = NULL,
                       lost_at = NULL, updated_by = 'Square', updated_at = now()
                FROM f JOIN agg ON agg.k = f.k
                WHERE li.id = f.id AND f.status IN ('NEW', 'CONTACTED', 'LOST', 'OUTDATED') AND agg.customer IS NOT NULL
                  AND (?::text IS NULL OR agg.customer = ?)
                  AND EXISTS (SELECT 1 FROM square_booking b WHERE b.business_id = f.business_id
                              AND b.square_customer_id = agg.customer AND b.status = 'ACCEPTED' AND NOT %s
                              AND NOT EXISTS (SELECT 1 FROM lead_events le WHERE le.lead_id = f.id AND le.type = 'LAPSED' AND le.created_at > b.created_at)
                              AND (CASE WHEN f.status = 'OUTDATED' THEN b.created_at >= now() - interval '3 days'
                                        WHEN f.legacy AND f.status = 'NEW' AND agg.last_touch = f.created_at THEN TRUE
                                        ELSE b.created_at >= agg.last_touch - interval '2 hours'
                                             OR (f.status <> 'LOST' AND b.start_at > now()) END))
                RETURNING li.id, li.business_id
                """.formatted(KEY, ConsultationCatalog.isConsultationSql("b", consultations.ids(businessId))), businessId, onlyCustomer, onlyCustomer);
        for (var r : rows) {
            jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE lead_id = ? AND done_at IS NULL", ((Number) r.get("id")).longValue());
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'STATUS', 'BOOKED', 'Square')",
                    ((Number) r.get("id")).longValue(), ((Number) r.get("business_id")).longValue());
        }
        return rows.size();
    }

    /** A cancellation is only acted on once it is this old, so a cancel-and-rebook reschedule never flips the lead. */
    static final int CANCEL_GRACE_MINUTES = 30;
    /** Cancellations older than this are left alone (they were handled by hand long ago). */
    static final int CANCEL_LOOKBACK_DAYS = 14;

    public int autoLostCancelled() {
        int total = 0;
        for (long businessId : intake.enabledBusinesses()) total += autoLostCancelled(businessId);
        return total;
    }

    /**
     * BOOKED leads whose procedure was cancelled in Square, with no other procedure booked, pending or ever kept, go to LOST
     * right away. The reason stays empty: the system cannot know it, so the lead lands in the manager's action list asking for
     * it (see lostReasonPending in the leads UI). Rebooking later moves the lead back to BOOKED through autoBook.
     * Regulars with a past visit and clients with another active booking are never touched; neither is a lead whose BOOKED
     * status was set after the cancellation.
     */
    int autoLostCancelled(long businessId) {
        String consultIds = ConsultationCatalog.isConsultationSql("c", consultations.ids(businessId));
        String consultOther = ConsultationCatalog.isConsultationSql("b", consultations.ids(businessId));
        var rows = jdbc.queryForList("""
                WITH keyed AS (
                  SELECT l.*, %s AS k FROM lead_intake l WHERE outcome <> 'DUPLICATE' AND business_id = ?
                ), agg AS (
                  SELECT k, (array_agg(square_customer_id ORDER BY (square_customer_id IS NULL), created_at))[1] AS customer
                  FROM keyed GROUP BY k
                ), f AS (
                  SELECT DISTINCT ON (k) * FROM keyed ORDER BY k, created_at, id
                )
                UPDATE lead_intake li SET status = 'LOST', callback_at = NULL, lost_reason = NULL, lost_comment = NULL,
                       lost_at = now(), updated_by = 'Square', updated_at = now()
                FROM f JOIN agg ON agg.k = f.k
                WHERE li.id = f.id AND f.status = 'BOOKED' AND agg.customer IS NOT NULL
                  AND EXISTS (SELECT 1 FROM square_booking c WHERE c.business_id = f.business_id
                              AND c.square_customer_id = agg.customer
                              AND c.status IN ('CANCELLED_BY_CUSTOMER', 'CANCELLED_BY_SELLER') AND NOT %s
                              AND c.updated_at < now() - make_interval(mins => ?)
                              AND c.updated_at > now() - make_interval(days => ?)
                              AND c.updated_at > COALESCE((SELECT max(le.created_at) FROM lead_events le
                                                           WHERE le.lead_id = f.id AND le.type = 'STATUS' AND le.text = 'BOOKED'), '-infinity'))
                  AND NOT EXISTS (SELECT 1 FROM square_booking b WHERE b.business_id = f.business_id
                                  AND b.square_customer_id = agg.customer AND b.status IN ('ACCEPTED', 'PENDING', 'NO_SHOW') AND NOT %s)
                RETURNING li.id, li.business_id, agg.customer AS customer
                """.formatted(KEY, consultIds, consultOther), businessId, CANCEL_GRACE_MINUTES, CANCEL_LOOKBACK_DAYS);
        for (var r : rows) {
            long id = ((Number) r.get("id")).longValue();
            jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE lead_id = ? AND done_at IS NULL", id);
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'STATUS', 'LOST', 'Square')",
                    id, businessId);
            String when = jdbc.query("""
                    SELECT start_at FROM square_booking WHERE business_id = ? AND square_customer_id = ?
                      AND status IN ('CANCELLED_BY_CUSTOMER', 'CANCELLED_BY_SELLER') ORDER BY updated_at DESC LIMIT 1
                    """, rs -> rs.next() && rs.getTimestamp(1) != null
                    ? java.time.format.DateTimeFormatter.ofPattern("MMM d, h:mm a", java.util.Locale.US)
                            .format(rs.getTimestamp(1).toInstant().atZone(ZoneId.of(LEAD_TZ))) : null,
                    businessId, r.get("customer"));
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'NOTE', ?, 'Square')",
                    id, businessId, "The procedure" + (when == null ? "" : " on " + when) + " was cancelled in Square. Lead closed automatically. Reason not recorded yet: please add it.");
        }
        return rows.size();
    }

    private List<Sms> sms(LeadView lead) {
        String digits = lead.phoneNumber() == null ? "" : lead.phoneNumber().replaceAll("\\D", "");
        if (digits.length() < 10) return List.of();
        List<Sms> rows = jdbc.query("""
                SELECT id, direction, body, created_at, COALESCE(delivery_status, status) AS st FROM sms_message
                WHERE business_id = ? AND right(regexp_replace(phone_number, '\\D', '', 'g'), 10) = ?
                ORDER BY created_at DESC LIMIT 100
                """, (rs, i) -> new Sms(rs.getLong("id"), rs.getString("direction"), rs.getString("body"),
                iso(rs.getTimestamp("created_at")), rs.getString("st"), new java.util.ArrayList<>()), business.id(), digits.substring(digits.length() - 10));
        if (rows.isEmpty()) return rows;
        java.util.Map<Long, Sms> byId = new java.util.HashMap<>();
        rows.forEach(r -> byId.put(r.id(), r));
        String ids = rows.stream().map(r -> String.valueOf(r.id())).collect(java.util.stream.Collectors.joining(","));
        jdbc.query("SELECT sms_message_id, content_type, access_token FROM sms_message_media WHERE sms_message_id IN (" + ids + ") ORDER BY id",
                rs -> {
                    String type = rs.getString("content_type");
                    Sms m = byId.get(rs.getLong("sms_message_id"));
                    if (m != null && type != null && type.toLowerCase().startsWith("image/")) {
                        m.media().add(new SmsMedia(publicBaseUrl + "/api/public/sms-media/" + rs.getString("access_token"), type));
                    }
                });
        return rows;
    }

    private String squareNote(LeadView lead) {
        if (lead.squareCustomerId() == null) return null;
        try {
            return squares.forBusiness(business.id()).customerNote(lead.squareCustomerId());
        } catch (RuntimeException e) {
            return null;
        }
    }

    public LostReport lostReport(int days) {
        return lostReport(days, null, null);
    }

    /** from/to are America/Los_Angeles calendar days (inclusive); when from is set they replace the rolling days window. */
    public LostReport lostReport(int days, java.time.LocalDate from, java.time.LocalDate to) {
        int d = Math.max(1, Math.min(days, 730));
        java.time.ZoneId la = java.time.ZoneId.of(LEAD_TZ);
        java.time.LocalDate today = java.time.LocalDate.now(la);
        Timestamp start;
        Timestamp end;
        if (from != null) {
            java.time.LocalDate last = to == null ? today : to;
            if (last.isBefore(from)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "to is before from");
            if (java.time.temporal.ChronoUnit.DAYS.between(from, last) > 1100) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "period too long");
            start = Timestamp.from(from.atStartOfDay(la).toInstant());
            end = Timestamp.from(last.plusDays(1).atStartOfDay(la).toInstant());
            d = (int) Math.max(1, java.time.temporal.ChronoUnit.DAYS.between(from, last) + 1);
        } else {
            start = Timestamp.from(Instant.now().minus(java.time.Duration.ofDays(d)));
            end = Timestamp.from(today.plusDays(1).atStartOfDay(la).toInstant());
        }
        List<LostRow> byReason = jdbc.query("""
                SELECT lost_reason, count(*) FROM lead_intake
                WHERE business_id = ? AND status = 'LOST' AND lost_reason IS NOT NULL AND outcome <> 'DUPLICATE' AND lost_at >= ? AND lost_at < ?
                GROUP BY lost_reason ORDER BY count(*) DESC
                """, (rs, i) -> new LostRow(rs.getString(1), null, rs.getInt(2)), business.id(), start, end);
        List<LostRow> bySource = jdbc.query("""
                SELECT lost_reason, source, count(*) FROM lead_intake
                WHERE business_id = ? AND status = 'LOST' AND lost_reason IS NOT NULL AND outcome <> 'DUPLICATE' AND lost_at >= ? AND lost_at < ?
                GROUP BY lost_reason, source ORDER BY count(*) DESC, source
                """, (rs, i) -> new LostRow(rs.getString(1), rs.getString(2), rs.getInt(3)), business.id(), start, end);
        List<LostLead> lostLeads = jdbc.query("""
                SELECT id, name, right(regexp_replace(COALESCE(phone_number, ''), '\\D', '', 'g'), 4) AS last4, channel, source,
                       lost_reason, lost_comment, lost_at
                FROM lead_intake
                WHERE business_id = ? AND status = 'LOST' AND lost_reason IS NOT NULL AND outcome <> 'DUPLICATE'
                  AND lost_at >= ? AND lost_at < ?
                ORDER BY lost_at DESC, id DESC LIMIT 1000
                """, (rs, i) -> new LostLead(rs.getLong("id"), rs.getString("name"), rs.getString("last4"),
                rs.getString("channel"), rs.getString("source"), rs.getString("lost_reason"), rs.getString("lost_comment"),
                iso(rs.getTimestamp("lost_at"))), business.id(), start, end);
        return new LostReport(d, byReason.stream().mapToInt(LostRow::count).sum(), byReason, bySource, lostLeads);
    }

    public void addManualEvent(long id, EventRequest req, String by) {
        if (req.type() == null || !MANUAL_EVENT_TYPES.contains(req.type())) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "unknown event type");
        }
        if (req.text() == null || req.text().isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "text required");
        }
        find(id);
        addEvent(id, req.type(), req.text().trim(), by);
    }

    void addEvent(long leadId, String type, String text, String by) {
        jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, ?, ?, ?)",
                leadId, business.id(), type, text, by);
    }

    public boolean isAcademy(long id) {
        return find(canonicalId(id)).academy();
    }

    public boolean isOutdated(long id) {
        return OUTDATED.equals(find(canonicalId(id)).status());
    }

    /** True when the business has at least one academy lead, i.e. the Academy sub-section exists. */
    public boolean hasAcademyLeads(long businessId) {
        return Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM lead_intake WHERE business_id = ? AND channel = 'Academy')", Boolean.class, businessId));
    }

    public LeadView lead(long id) {
        return find(canonicalId(id));
    }

    /** One person is one lead card (their earliest row); every later touch row of the same person opens that card. */
    public long canonicalId(long id) {
        String key;
        try {
            key = leadKey(id);
        } catch (EmptyResultDataAccessException e) {
            return id;
        }
        List<Long> ids = jdbc.queryForList("SELECT id FROM (SELECT l.id, l.created_at, " + KEY + " AS k FROM lead_intake l "
                + "WHERE l.business_id = ? AND l.outcome <> 'DUPLICATE') t WHERE k = ? ORDER BY created_at, id LIMIT 1",
                Long.class, business.id(), key);
        return ids.isEmpty() ? id : ids.get(0);
    }

    LeadView find(long id) {
        try {
            String onePerson = LEADS_SELECT.replace("WHERE business_id = ? AND outcome <> 'DUPLICATE'",
                    "WHERE business_id = ? AND outcome <> 'DUPLICATE' AND " + KEY + " = ?");
            return jdbc.queryForObject("SELECT * FROM (" + leadsSql(business.id(), true, onePerson) + ") y WHERE id = ?", leadMapper,
                    business.id(), leadKey(id), business.id(), id);
        } catch (EmptyResultDataAccessException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no such lead");
        }
    }

    /** Manual Academy tag for the whole person (PMU business only): true/false forces it, null returns to the automatic rule. */
    public void setAcademy(long id, Boolean value) {
        if (business.id() != 2L) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Academy tag exists only for the PMU business");
        String key = leadKey(id);
        jdbc.update("UPDATE lead_intake l SET academy_override = ? WHERE l.business_id = ? AND l.outcome <> 'DUPLICATE' AND " + KEY + " = ?",
                value, business.id(), key);
    }

    /** Explicit owner per displayed lead id; a person's rows share one owner (the latest assignment wins). */
    java.util.Map<Long, Long> explicitOwners() {
        java.util.Map<String, Long> byKey = new java.util.HashMap<>();
        java.util.List<Object[]> rows = new java.util.ArrayList<>();
        jdbc.query("SELECT l.id, l.owner_user_id, " + KEY + " AS k FROM lead_intake l WHERE l.business_id = ? AND l.outcome <> 'DUPLICATE' ORDER BY l.id",
                rs -> {
                    String k = rs.getString("k");
                    Long o = (Long) rs.getObject("owner_user_id");
                    if (o != null) byKey.put(k, o);
                    rows.add(new Object[]{rs.getLong("id"), k});
                }, business.id());
        java.util.Map<Long, Long> out = new java.util.HashMap<>();
        for (Object[] r : rows) {
            Long o = byKey.get((String) r[1]);
            if (o != null) out.put((Long) r[0], o);
        }
        return out;
    }

    void setOwner(long id, Long userId) {
        String key = leadKey(id);
        jdbc.update("UPDATE lead_intake l SET owner_user_id = ? WHERE l.business_id = ? AND l.outcome <> 'DUPLICATE' AND " + KEY + " = ?",
                userId, business.id(), key);
    }

    private String leadKey(long id) {
        return jdbc.queryForObject("SELECT " + KEY + " FROM lead_intake l WHERE l.id = ?", String.class, id);
    }

    private static final int[] CONSULT_STEPS_DAYS = {1, 3, 7};
    private static final int UNANSWERED_HOURS = 2;

    /**
     * Schedules the next touch for leads nobody scheduled: one day after a consultation without a procedure
     * (then 3 and 7 days), and two hours after a client text that stayed unanswered.
     */
    public void scheduleFollowUps() {
        for (long businessId : intake.enabledBusinesses()) {
            try {
                scheduleFollowUps(businessId);
            } catch (RuntimeException e) {
                log.warn("Follow-up scheduling failed for business {}: {}", businessId, e.toString());
            }
        }
    }

    static final java.time.ZoneId PT = java.time.ZoneId.of("America/Los_Angeles");
    private static final int WORK_START_HOUR = 9;
    private static final int WORK_END_HOUR = 20;
    private static final int CONSULT_MAX_AGE_DAYS = 30;

    /** Pushes an automatic reminder into working hours (09:00 to 20:00 Pacific) so nobody is pinged at night. */
    static Instant workingTime(Instant t) {
        java.time.ZonedDateTime z = t.atZone(PT);
        if (z.getHour() >= WORK_END_HOUR) {
            z = z.plusDays(1).withHour(WORK_START_HOUR).withMinute(0).withSecond(0).withNano(0);
        } else if (z.getHour() < WORK_START_HOUR) {
            z = z.withHour(WORK_START_HOUR).withMinute(0).withSecond(0).withNano(0);
        }
        return z.toInstant();
    }

    /**
     * Next automatic callback for an open lead, or null to leave it alone. Never overrides a callback the team set
     * after the client's last text, never resurrects a callback the team cleared, and ignores old consultations.
     */
    static Instant followUpTarget(LeadView l, Instant inbound, Instant clearedAt, Instant now) {
        if (!"NEW".equals(l.status()) && !"CONTACTED".equals(l.status())) return null;
        Instant current = l.callbackAt() == null ? null : Instant.parse(l.callbackAt());
        Instant activity = Instant.parse(l.activityAt() != null ? l.activityAt() : l.createdAt());
        if (inbound != null && !inbound.isBefore(activity) && (clearedAt == null || clearedAt.isBefore(inbound))) {
            Instant t = workingTime(inbound.plus(java.time.Duration.ofHours(UNANSWERED_HOURS)));
            if (current == null || current.isAfter(t)) return t;
        }
        if (current == null && ("DONE".equals(l.consultState()) || "NO_SHOW".equals(l.consultState())) && l.consultAt() != null) {
            Instant consult = Instant.parse(l.consultAt());
            if (consult.isBefore(now.minus(java.time.Duration.ofDays(CONSULT_MAX_AGE_DAYS)))) return null;
            if (clearedAt != null && clearedAt.isAfter(consult)) return null;
            int step = CONSULT_STEPS_DAYS[Math.min(l.attempts(), CONSULT_STEPS_DAYS.length - 1)];
            return workingTime(consult.plus(java.time.Duration.ofDays(step)));
        }
        return null;
    }

    static final int LAPSED_DAYS = 30;

    /**
     * Nails clients marked BOOKED whose last visit was {@value #LAPSED_DAYS}+ days ago with nothing booked ahead go back to
     * CONTACTED with a callback due now, once per lapse. The LAPSED event also stops autoBook from re-booking them on the old visit.
     */
    int reopenLapsed(long businessId, Instant now) {
        if (!tracksLastVisit(businessId)) return 0;
        java.util.Map<Long, Instant> done = new java.util.HashMap<>();
        jdbc.query("SELECT lead_id, max(created_at) AS at FROM lead_events WHERE business_id = ? AND type = 'LAPSED' GROUP BY lead_id",
                rs -> { done.put(rs.getLong("lead_id"), rs.getTimestamp("at").toInstant()); }, businessId);
        int n = 0;
        for (LeadView l : listFor(businessId, "BOOKED")) {
            if (l.lastVisitAt() == null) continue;
            Instant last = Instant.parse(l.lastVisitAt());
            if (!last.isBefore(now.minus(java.time.Duration.ofDays(LAPSED_DAYS)))) continue;
            Instant prev = done.get(l.id());
            if (prev != null && prev.isAfter(last)) continue;
            jdbc.update("UPDATE lead_intake SET status = 'CONTACTED', lost_reason = NULL, "
                    + "lost_comment = NULL, lost_at = NULL, updated_by = 'System', updated_at = now() WHERE id = ? AND business_id = ?", l.id(), businessId);
            jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE lead_id = ? AND business_id = ? AND done_at IS NULL", l.id(), businessId);
            jdbc.update("INSERT INTO lead_reminders (business_id, lead_id, due_at, origin, fired_at, created_by) VALUES (?, ?, now(), 'LAPSED', now(), 'System')", businessId, l.id());
            jdbc.update("UPDATE lead_intake SET callback_at = now(), callback_reminded = TRUE WHERE id = ? AND business_id = ?", l.id(), businessId);
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'STATUS', 'CONTACTED', 'System')", l.id(), businessId);
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'LAPSED', ?, 'System')", l.id(), businessId, last.toString());
            n++;
        }
        return n;
    }

    private void scheduleFollowUps(long businessId) {
        reopenLapsed(businessId, Instant.now());
        java.util.Map<String, Instant> unanswered = new java.util.HashMap<>();
        jdbc.query("""
                SELECT p, created_at FROM (
                  SELECT DISTINCT ON (p) m.*, right(regexp_replace(m.phone_number, '\\D', '', 'g'), 10) AS p
                  FROM sms_message m WHERE m.business_id = ? AND m.created_at > now() - interval '14 days'
                  ORDER BY p, m.created_at DESC, m.id DESC) x
                WHERE direction = 'INBOUND' AND reply_flow_id IS NULL AND rating IS NULL
                  AND body !~* '^\\s*(stop|stopall|unsubscribe|cancel|end|quit|help)\\s*$'
                  AND created_at < now() - make_interval(hours => ?)
                """, rs -> {
            unanswered.put(rs.getString("p"), rs.getTimestamp("created_at").toInstant());
        }, businessId, UNANSWERED_HOURS);
        java.util.Map<Long, Instant> cleared = new java.util.HashMap<>();
        jdbc.query("SELECT lead_id, max(created_at) AS at FROM lead_events WHERE business_id = ? AND type = 'CALLBACK_CLEARED' GROUP BY lead_id",
                rs -> {
                    cleared.put(rs.getLong("lead_id"), rs.getTimestamp("at").toInstant());
                }, businessId);
        Instant now = Instant.now();
        for (LeadView l : listFor(businessId, null)) {
            String digits = l.phoneNumber() == null ? "" : l.phoneNumber().replaceAll("\\D", "");
            Instant inbound = digits.length() >= 10 ? unanswered.get(digits.substring(digits.length() - 10)) : null;
            Instant target = followUpTarget(l, inbound, cleared.get(l.id()), now);
            if (target == null) continue;
            boolean stale = target.isBefore(now.minus(java.time.Duration.ofDays(1)));
            jdbc.update("UPDATE lead_reminders SET done_at = now() WHERE lead_id = ? AND business_id = ? AND done_at IS NULL AND origin IN ('AUTO', 'LEGACY')", l.id(), businessId);
            jdbc.update("INSERT INTO lead_reminders (business_id, lead_id, due_at, origin, fired_at, created_by) VALUES (?, ?, ?, 'AUTO', CASE WHEN ? THEN now() END, 'System')",
                    businessId, l.id(), Timestamp.from(target), stale);
            jdbc.update("""
                    UPDATE lead_intake SET updated_by = 'System',
                      callback_at = (SELECT due_at FROM lead_reminders r WHERE r.lead_id = lead_intake.id AND r.done_at IS NULL ORDER BY due_at, id LIMIT 1),
                      callback_reminded = COALESCE((SELECT fired_at IS NOT NULL FROM lead_reminders r WHERE r.lead_id = lead_intake.id AND r.done_at IS NULL ORDER BY due_at, id LIMIT 1), FALSE)
                    WHERE id = ? AND business_id = ?""", l.id(), businessId);
            jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, 'CALLBACK', ?, 'System')",
                    l.id(), businessId, target.toString());
        }
    }

    static final java.util.Set<Integer> DIGEST_HOURS = java.util.Set.of(8, 11, 14, 17);
    static final int DIGEST_MAX_LINES = 15;
    private final java.util.Map<Long, Integer> digestRetry = new java.util.concurrent.ConcurrentHashMap<>();

    /** Digest runs at HH:00 for the primary send and HH:05 / HH:10 only for businesses whose delivery failed. */
    static boolean isDigestHour(java.time.ZonedDateTime now) {
        return DIGEST_HOURS.contains(now.getHour()) && now.getMinute() < 15;
    }

    /**
     * One Telegram message per business at 08, 11, 14 and 17 PT listing reminders that came due since the last digest.
     * A reminder is marked fired only after the message is delivered, so each fires once; a failed delivery retries
     * within the same hour and otherwise lands in the next digest.
     */
    public void sendDueReminders() {
        sendDueReminders(java.time.ZonedDateTime.now(PT));
    }

    void sendDueReminders(java.time.ZonedDateTime now) {
        if (!isDigestHour(now)) {
            digestRetry.clear();
            return;
        }
        boolean primary = now.getMinute() < 5;
        int slot = now.getDayOfYear() * 100 + now.getHour();
        var businesses = jdbc.queryForList("""
                SELECT DISTINCT li.business_id FROM lead_reminders r JOIN lead_intake li ON li.id = r.lead_id
                WHERE r.due_at <= now() AND r.fired_at IS NULL AND r.done_at IS NULL AND li.status IN ('NEW', 'CONTACTED')
                """, Long.class);
        for (long businessId : businesses) {
            if (!primary && !Integer.valueOf(slot).equals(digestRetry.get(businessId))) continue;
            try {
                if (sendDigest(businessId, now.toInstant())) digestRetry.remove(businessId);
                else digestRetry.put(businessId, slot);
            } catch (RuntimeException e) {
                log.warn("Reminder digest failed for business {}: {}", businessId, e.toString());
                digestRetry.put(businessId, slot);
            }
        }
    }

    record DigestItem(long leadId, String who, String source, String notes, long overdueMinutes) {}

    /** Academy leads get their own message so they never mix with procedure leads; either group retries on its own. */
    private boolean sendDigest(long businessId, Instant now) {
        Timestamp cutoff = Timestamp.from(now);
        var rows = jdbc.queryForList("""
                SELECT li.id, li.name, li.phone_number, li.email, li.source,
                       string_agg(NULLIF(r.note, ''), '; ' ORDER BY r.due_at) AS notes, min(r.due_at) AS due
                FROM lead_reminders r JOIN lead_intake li ON li.id = r.lead_id
                WHERE li.business_id = ? AND r.due_at <= ? AND r.fired_at IS NULL AND r.done_at IS NULL AND li.status IN ('NEW', 'CONTACTED')
                GROUP BY li.id ORDER BY min(r.due_at)
                """, businessId, cutoff);
        if (rows.isEmpty()) return true;
        var all = listFor(businessId, null);
        java.util.Map<Long, Boolean> academyById = new java.util.HashMap<>();
        for (LeadView l : all) academyById.put(l.id(), l.academy());
        java.util.List<DigestItem> procItems = new java.util.ArrayList<>();
        java.util.List<DigestItem> academyItems = new java.util.ArrayList<>();
        java.util.List<Long> procIds = new java.util.ArrayList<>();
        java.util.List<Long> academyIds = new java.util.ArrayList<>();
        for (var row : rows) {
            long id = ((Number) row.get("id")).longValue();
            String phone = row.get("phone_number") == null ? null : row.get("phone_number").toString();
            boolean isAcademy = Boolean.TRUE.equals(academyById.get(id));
            String who = row.get("name") != null ? row.get("name").toString() : phone != null ? phone : String.valueOf(row.get("email"));
            if (isAcademy) {
                String last4 = phone == null ? null : phone.replaceAll("\\D", "");
                last4 = last4 == null || last4.isEmpty() ? null : last4.substring(Math.max(0, last4.length() - 4));
                who = row.get("name") != null ? row.get("name").toString() : "Без имени";
                if (last4 != null) who += ", тел. ***" + last4;
            } else if (row.get("name") != null && phone != null) who += " " + phone;
            long mins = Math.max(0, java.time.Duration.between(((Timestamp) row.get("due")).toInstant(), now).toMinutes());
            DigestItem item = new DigestItem(id, who, row.get("source") == null ? null : row.get("source").toString(),
                    row.get("notes") == null ? null : row.get("notes").toString(), mins);
            if (isAcademy) {
                academyItems.add(item);
                academyIds.add(id);
            } else {
                procItems.add(item);
                procIds.add(id);
            }
        }
        String link = publicBaseUrl + "/admin/leads?business=" + businessId;
        boolean ok = true;
        if (!procItems.isEmpty()) {
            var group = all.stream().filter(l -> !l.academy()).toList();
            ok &= deliverDigest(businessId, false, procItems, procIds, group, link, cutoff);
        }
        if (!academyItems.isEmpty()) {
            var group = all.stream().filter(LeadView::academy).toList();
            ok &= deliverDigest(businessId, true, academyItems, academyIds, group, link, cutoff);
        }
        return ok;
    }

    private boolean deliverDigest(long businessId, boolean academy, java.util.List<DigestItem> items, java.util.List<Long> ids,
                                  java.util.List<LeadView> group, String link, Timestamp cutoff) {
        int fresh = (int) group.stream().filter(l -> "NEW".equals(l.status())).count();
        int noStep = (int) group.stream().filter(l -> ("NEW".equals(l.status()) || "CONTACTED".equals(l.status())) && l.callbackAt() == null).count();
        String text = academy ? academyDigestText(items, link)
                : digestText(items, fresh, noStep, link, businessName(businessId));
        boolean delivered = telegram.sendPlainText(businessId, text);
        if (telegramLog != null) {
            telegramLog.record(businessId, "lead_reminder_digest", "", businessId == 2 && !academy ? "pmu" : academy ? "academy" : "nails", delivered);
        }
        if (!delivered) {
            log.info("Reminder digest ({}) for business {} not delivered, will retry", academy ? "academy" : "procedures", businessId);
            return false;
        }
        Long[] idArray = ids.toArray(new Long[0]);
        jdbc.update("UPDATE lead_reminders SET fired_at = now() WHERE due_at <= ? AND fired_at IS NULL AND done_at IS NULL AND lead_id = ANY(?)",
                cutoff, idArray);
        jdbc.update("""
                UPDATE lead_intake SET callback_reminded = COALESCE((SELECT fired_at IS NOT NULL FROM lead_reminders r
                  WHERE r.lead_id = lead_intake.id AND r.done_at IS NULL ORDER BY due_at, id LIMIT 1), TRUE) WHERE id = ANY(?)""", (Object) idArray);
        return true;
    }

    private String businessName(long businessId) {
        var names = jdbc.queryForList("SELECT name FROM business WHERE id = ?", String.class, businessId);
        return names.isEmpty() || names.get(0) == null ? "Business " + businessId : names.get(0);
    }

    static String digestText(java.util.List<DigestItem> items, int newLeads, int noNextStep, String link, String title) {
        StringBuilder t = new StringBuilder(title).append(". Callback reminders: ").append(items.size()).append(" overdue");
        t.append("\nNew leads waiting: ").append(newLeads).append("\nActive leads with no next step: ").append(noNextStep).append("\n");
        int shown = Math.min(items.size(), DIGEST_MAX_LINES);
        for (int i = 0; i < shown; i++) {
            DigestItem it = items.get(i);
            t.append("\n- ").append(it.who()).append(", ").append(overdue(it.overdueMinutes()));
            if (it.source() != null) t.append(", ").append(it.source());
            if (it.notes() != null) t.append("\n  Note: ").append(it.notes().length() > 80 ? it.notes().substring(0, 80) + "..." : it.notes());
        }
        if (items.size() > shown) t.append("\n+").append(items.size() - shown).append(" more");
        return t.append("\n\nOpen CRM: ").append(link).toString();
    }

    /** Self-contained Russian message that Alex forwards to the Academy lead owner: no counts or details from other directions. */
    static String academyDigestText(java.util.List<DigestItem> items, String listLink) {
        int q = listLink.indexOf('?');
        String base = q < 0 ? listLink : listLink.substring(0, q);
        String query = q < 0 ? "" : listLink.substring(q);
        StringBuilder t = new StringBuilder("Академия. Напоминания по лидам: ").append(items.size()).append(", срок наступил");
        int shown = Math.min(items.size(), DIGEST_MAX_LINES);
        for (int i = 0; i < shown; i++) {
            DigestItem it = items.get(i);
            t.append("\n\n- ").append(it.who()).append(", ").append(overdueRu(it.overdueMinutes()));
            if (it.notes() != null) t.append("\n  Причина: ").append(it.notes().length() > 120 ? it.notes().substring(0, 120) + "..." : it.notes());
            t.append("\n  ").append(base).append("/").append(it.leadId()).append(query);
        }
        if (items.size() > shown) t.append("\n\n+ еще ").append(items.size() - shown);
        return t.append("\n\nВсе лиды: ").append(listLink).toString();
    }

    private static String overdueRu(long mins) {
        if (mins < 60) return "просрочено на " + mins + " мин";
        if (mins < 48 * 60) return "просрочено на " + (mins / 60) + " ч";
        return "просрочено на " + (mins / 1440) + " дн";
    }

    private static String overdue(long mins) {
        if (mins < 60) return mins + " min overdue";
        if (mins < 48 * 60) return (mins / 60) + " h overdue";
        return (mins / 1440) + " d overdue";
    }

    private static String iso(Timestamp t) {
        return t == null ? null : t.toInstant().toString();
    }

    /** Fetches a call recording server-side: Ringostat redirects browsers sending a Referer to its login page. */
    public byte[] recordingBytes(long touchId) {
        String payload = jdbc.query("SELECT payload FROM lead_intake WHERE id = ?",
                rs -> rs.next() ? rs.getString(1) : null, touchId);
        java.util.Map<String, String> map = payload == null ? null : parsePayload(payload);
        if (map == null) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        for (var e : map.entrySet()) {
            String v = e.getValue();
            if (e.getKey().matches("(?i).*(record|audio|mp3).*") && v != null && v.startsWith("https://app.ringostat.com/recordings/")) {
                try {
                    var req = java.net.http.HttpRequest.newBuilder(java.net.URI.create(v)).timeout(java.time.Duration.ofSeconds(30)).GET().build();
                    var res = java.net.http.HttpClient.newHttpClient().send(req, java.net.http.HttpResponse.BodyHandlers.ofByteArray());
                    if (res.statusCode() == 200) return res.body();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                } catch (java.io.IOException | RuntimeException ex) {
                    break;
                }
                throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_GATEWAY);
            }
        }
        throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
    }
}
