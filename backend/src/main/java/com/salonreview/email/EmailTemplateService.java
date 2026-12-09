package com.salonreview.email;

import com.salonreview.domain.Business;
import com.salonreview.domain.PreVisitNurtureSend;
import com.salonreview.domain.Provider;
import com.salonreview.domain.SquareBookingMirror;
import com.salonreview.marketing.ConsultationCatalog;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.ProviderRepository;
import com.salonreview.repo.SquareBookingMirrorRepository;
import com.salonreview.sms.CheckoutReviewLinks;
import com.salonreview.sms.CheckoutReviewRatingSigner;
import com.salonreview.sms.ConsultationFollowUpLinks;
import com.salonreview.sms.MailchimpEmailTemplateService;
import com.salonreview.sms.PreVisitNurtureContent;
import com.salonreview.sms.PreVisitNurtureScheduler;
import com.salonreview.sms.PromoConfigService;
import com.salonreview.square.SquareClientProvider;
import com.salonreview.util.Names;
import com.salonreview.util.PhoneNumbers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.util.HtmlUtils;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The designed letters a manager can send to one client from Messages: the same HTML files the automations send,
 * filled from what is already known about this client (local data only), with every gap shown as a field to fill in.
 * Mass one-offs (win-back blasts, the thank-you offer, promos) are deliberately not listed.
 */
@Service
public class EmailTemplateService {

    private static final Logger log = LoggerFactory.getLogger(EmailTemplateService.class);
    private static final ZoneId PACIFIC = ZoneId.of("America/Los_Angeles");
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("EEEE, MMMM d", Locale.US);
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("h:mm a", Locale.US);
    private static final int CONSULTATION_MINUTES = 30;

    public record Option(String key, String name) {
    }

    /** One value the manager can see and change. {@code type}: text, url, date, time, select. */
    public record Field(String key, String label, String type, String value, boolean required, boolean missing,
                        List<String> options) {
    }

    public record Rendered(String template, String name, String subject, String html, String text, List<Field> fields,
                           List<String> missing, String warning) {
    }

    private record Def(String key, String name) {
    }

    private static final Map<Long, List<Def>> CATALOG = Map.of(
            1L, List.of(
                    new Def("lead_follow_up", "Still thinking it over (lead follow-up)"),
                    new Def("pre_visit_nurture_welcome", "Welcome: you're booked"),
                    new Def("pre_visit_nurture_reminder", "Reminder: see you tomorrow"),
                    new Def("checkout_review_request", "How was your visit (review)"),
                    new Def("same_day_rebooking_discount", "Same-day rebooking offer"),
                    new Def("repeat_customer_winback", "Come back offer: regular client"),
                    new Def("lapsed_customer_winback", "Come back offer: lapsed client")),
            2L, List.of(
                    new Def("consultation_follow_up_info", "After consultation: what helps you decide"),
                    new Def("consultation_follow_up_offer", "After consultation: $75 OFF offer"),
                    new Def("lead_follow_up", "Started booking (lead follow-up)"),
                    new Def("pre_visit_nurture_consultation_welcome", "Consultation: welcome"),
                    new Def("pre_visit_nurture_consultation_meet_artist", "Consultation: meet your artist"),
                    new Def("pre_visit_nurture_consultation_prep", "Consultation: how to prepare"),
                    new Def("pre_visit_nurture_consultation_reminder", "Consultation: reminder"),
                    new Def("touchup_reminder", "Touch-up reminder"),
                    new Def("color_booster_reminder", "Color booster reminder"),
                    new Def("checkout_review_request", "How was your visit (review)"),
                    new Def("academy_request_confirmation", "Academy: we got your request"),
                    new Def("academy_reviews", "Academy: what students say"),
                    new Def("academy_checkin", "Academy: any questions?"),
                    new Def("academy_payment_plans", "Academy: payment plans")));

    private final MailchimpEmailTemplateService templates;
    private final PreVisitNurtureContent content;
    private final ConsultationFollowUpLinks consultationLinks;
    private final CheckoutReviewRatingSigner ratingSigner;
    private final PromoConfigService promos;
    private final EmailDirectory directory;
    private final BusinessRepository businesses;
    private final ProviderRepository providers;
    private final SquareBookingMirrorRepository bookings;
    private final ConsultationCatalog consultations;
    private final SquareClientProvider squares;
    private final JdbcTemplate jdbc;
    private final String publicBaseUrl;

    public EmailTemplateService(MailchimpEmailTemplateService templates, PreVisitNurtureContent content,
                                ConsultationFollowUpLinks consultationLinks, CheckoutReviewRatingSigner ratingSigner,
                                PromoConfigService promos, EmailDirectory directory, BusinessRepository businesses,
                                ProviderRepository providers, SquareBookingMirrorRepository bookings,
                                ConsultationCatalog consultations, SquareClientProvider squares, JdbcTemplate jdbc,
                                @Value("${app.public-base-url}") String publicBaseUrl) {
        this.templates = templates;
        this.content = content;
        this.consultationLinks = consultationLinks;
        this.ratingSigner = ratingSigner;
        this.promos = promos;
        this.directory = directory;
        this.businesses = businesses;
        this.providers = providers;
        this.bookings = bookings;
        this.consultations = consultations;
        this.squares = squares;
        this.jdbc = jdbc;
        this.publicBaseUrl = publicBaseUrl;
    }

    public List<Option> options(long businessId) {
        return CATALOG.getOrDefault(businessId, List.of()).stream()
                .filter(d -> templates.has(businessId, d.key()))
                .map(d -> new Option(d.key(), d.name())).toList();
    }

    /**
     * @param overrides what the manager typed; a key that is absent takes the value found for this client, an empty
     *                  string means "left blank".
     */
    public Rendered render(long businessId, String key, String to, String template, Map<String, String> overrides) {
        Def def = CATALOG.getOrDefault(businessId, List.of()).stream().filter(d -> d.key().equals(template)).findFirst()
                .orElseThrow(() -> bad("Unknown email template"));
        String raw = templates.render(businessId, def.key(), Map.of()).orElseThrow(() -> bad("Unknown email template"));
        String html = EmailTemplateRenderer.personal(raw);
        Form form = new Form(businessId, client(businessId, key, to), overrides == null ? Map.of() : overrides);
        Set<String> tokens = EmailTemplateRenderer.tokens(html);
        Map<String, String> values = new HashMap<>();
        Map<String, String> labels = new HashMap<>();
        for (String token : tokens) fill(form, def.key(), token, values, labels);

        String subject = subject(form, def.key());
        html = EmailTemplateRenderer.fill(html, values, labels);
        html = EmailTemplateRenderer.withPreheader(html, preview(form, def.key()));
        List<String> missing = form.fields.values().stream().filter(Field::missing).map(Field::label).toList();
        return new Rendered(def.key(), def.name(), subject, html, EmailTemplateRenderer.text(html),
                List.copyOf(form.fields.values()), missing, form.warnings.isEmpty() ? null : String.join(" ", form.warnings));
    }

    // --- Client facts -------------------------------------------------------------------------

    private record Client(String phoneTail, String address, String firstName, List<String> squareIds) {
    }

    private Client client(long businessId, String key, String to) {
        boolean emailKey = PhoneNumbers.isEmailKey(key);
        String address = to != null && !to.isBlank() ? to.trim().toLowerCase(Locale.ROOT)
                : emailKey ? key.substring(PhoneNumbers.EMAIL_PREFIX.length())
                : directory.addressFor(businessId, key).orElse("");
        String tail = emailKey ? "" : PhoneNumbers.last10Digits(key);
        if (tail.isEmpty() && !address.isEmpty()) {
            tail = directory.byAddress(businessId, address).map(EmailDirectory.Person::phone)
                    .map(PhoneNumbers::last10Digits).orElse("");
        }
        String byPhone = "right(regexp_replace(coalesce(%s, ''), '\\D', '', 'g'), 10) = ?";
        String name = first("""
                SELECT name FROM (
                    SELECT 1 AS rank, given_name AS name FROM square_customer WHERE business_id = ? AND %s
                    UNION ALL SELECT 2, given_name FROM marketing.contacts WHERE business_id = ? AND %s
                    UNION ALL SELECT 3, name FROM lead_intake WHERE business_id = ? AND %s
                    UNION ALL SELECT 4, name FROM academy_lead WHERE business_id = ? AND %s
                ) p WHERE coalesce(trim(name), '') <> '' ORDER BY rank LIMIT 1
                """.formatted(byPhone.formatted("phone_number"), byPhone.formatted("phone_number"),
                        byPhone.formatted("phone_number"), byPhone.formatted("phone")),
                tail, businessId);
        if (name == null && !address.isEmpty()) {
            name = directory.byAddress(businessId, address).map(EmailDirectory.Person::name).orElse(null);
        }
        List<String> ids = jdbc.queryForList("SELECT square_customer_id FROM square_customer WHERE business_id = ? AND ("
                        + "(? <> '' AND right(regexp_replace(coalesce(phone_number, ''), '\\D', '', 'g'), 10) = ?) "
                        + "OR (? <> '' AND lower(email_address) = ?))",
                String.class, businessId, tail, tail, address, address);
        return new Client(tail, address, firstName(name), ids);
    }

    private String first(String sql, String tail, long businessId) {
        if (tail.isEmpty()) return null;
        return jdbc.queryForList(sql, String.class, businessId, tail, businessId, tail, businessId, tail, businessId, tail)
                .stream().findFirst().orElse(null);
    }

    private static String firstName(String name) {
        if (name == null || name.isBlank()) return null;
        String first = Names.capitalizeFirst(name.trim().split("\\s+")[0]);
        // A number or an address saved as a name is not a name.
        return first == null || first.isBlank() || first.contains("@") || !first.matches(".*\\p{L}.*") ? null : first;
    }

    // --- Fields -------------------------------------------------------------------------------

    /** The fields one template turned out to need, in the order its tokens appear. */
    private final class Form {
        final long businessId;
        final Client client;
        final Map<String, String> overrides;
        final Map<String, Field> fields = new LinkedHashMap<>();
        final Set<String> warnings = new java.util.LinkedHashSet<>();
        private SquareBookingMirror upcoming;
        private boolean upcomingLoaded;

        Form(long businessId, Client client, Map<String, String> overrides) {
            this.businessId = businessId;
            this.client = client;
            this.overrides = overrides;
        }

        /** Declares a field (once) and returns its value, or null when it is empty or unusable. */
        String field(String key, String label, String type, boolean required, List<String> options,
                     java.util.function.Supplier<String> found) {
            Field known = fields.get(key);
            if (known == null) {
                String value = overrides.containsKey(key) ? overrides.get(key) : found.get();
                value = value == null ? "" : value.strip();
                if (value.length() > 500) value = value.substring(0, 500);
                boolean usable = !value.isEmpty() && valid(type, value) && (options.isEmpty() || options.contains(value));
                known = new Field(key, label, type, value, required, required && !usable, options);
                fields.put(key, known);
            }
            String v = known.value();
            return v.isEmpty() || !valid(known.type(), v) || (!known.options().isEmpty() && !known.options().contains(v)) ? null : v;
        }

        String text(String key, String label, java.util.function.Supplier<String> found) {
            return field(key, label, "text", true, List.of(), found);
        }

        String name() {
            return text("FNAME", "First name", () -> client.firstName());
        }

        String artist() {
            List<String> names = content.artistNames(businessId);
            return field("ARTIST", "Artist", "select", true, names, () -> content.artistName(businessId, bookedArtist()));
        }

        String technician() {
            return field("TECHNICIAN", "Technician (optional)", "text", false, List.of(), this::bookedArtist);
        }

        private String bookedArtist() {
            String fromFollowUp = latestFollowUp("artist_name");
            if (fromFollowUp != null) return fromFollowUp;
            SquareBookingMirror booking = upcoming() != null ? upcoming() : lastVisit();
            if (booking == null || booking.getAppointmentSegments() == null || booking.getAppointmentSegments().isEmpty()) return null;
            String member = booking.getAppointmentSegments().get(0).teamMemberId();
            return member == null ? null : providers.findAllByBusinessId(businessId).stream()
                    .filter(p -> p.getSquareTeamMemberIds().contains(member)).findFirst()
                    .map(Provider::getDisplayName).map(Names::firstNameOnly).orElse(null);
        }

        private String latestFollowUp(String column) {
            if (client.squareIds().isEmpty()) return null;
            return jdbc.queryForList("SELECT " + column + " FROM consultation_follow_up WHERE business_id = ? "
                            + "AND square_customer_id = ANY(?::text[]) ORDER BY consultation_start_at DESC LIMIT 1",
                    String.class, businessId, client.squareIds().toArray(new String[0])).stream()
                    .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        }

        private List<SquareBookingMirror> visits() {
            return client.squareIds().stream()
                    .flatMap(id -> bookings.findByBusinessIdAndSquareCustomerId(businessId, id).stream())
                    .filter(b -> "ACCEPTED".equals(b.getStatus()) && b.getStartAt() != null).toList();
        }

        private SquareBookingMirror lastVisit() {
            return visits().stream().filter(b -> b.getStartAt().isBefore(Instant.now()))
                    .max(Comparator.comparing(SquareBookingMirror::getStartAt)).orElse(null);
        }

        SquareBookingMirror upcoming() {
            if (!upcomingLoaded) {
                upcomingLoaded = true;
                upcoming = visits().stream().filter(b -> b.getStartAt().isAfter(Instant.now()))
                        .min(Comparator.comparing(SquareBookingMirror::getStartAt)).orElse(null);
            }
            return upcoming;
        }

        /** The upcoming booking when it is a consultation, which is what the consultation letters are about. */
        private SquareBookingMirror upcomingConsultation() {
            SquareBookingMirror b = upcoming();
            if (b == null || b.getAppointmentSegments() == null) return null;
            Set<String> ids = consultations.ids(businessId);
            return b.getAppointmentSegments().stream().anyMatch(s -> ids.contains(s.serviceVariationId())) ? b : null;
        }

        LocalDate visitDate() {
            String v = field("VISIT_DATE", "Visit date", "date", true, List.of(), () -> {
                SquareBookingMirror b = upcomingConsultation();
                return b == null ? null : b.getStartAt().atZone(PACIFIC).toLocalDate().toString();
            });
            return v == null ? null : LocalDate.parse(v);
        }

        LocalTime visitTime() {
            String v = field("VISIT_TIME", "Visit time", "time", true, List.of(), () -> {
                SquareBookingMirror b = upcomingConsultation();
                return b == null ? null : b.getStartAt().atZone(PACIFIC).toLocalTime().format(DateTimeFormatter.ofPattern("HH:mm"));
            });
            return v == null ? null : LocalTime.parse(v);
        }

        /** True for a phone consultation, null while unknown. */
        Boolean online() {
            String v = field("FORMAT", "Consultation format", "select", true, List.of("In studio", "Online"), () -> {
                SquareBookingMirror b = upcomingConsultation();
                if (b == null) return null;
                try {
                    String kind = PreVisitNurtureScheduler.visitKind(b, squares.forBusiness(businessId));
                    return kind == null ? null : PreVisitNurtureSend.KIND_CONSULTATION_ONLINE.equals(kind) ? "Online" : "In studio";
                } catch (RuntimeException e) {
                    log.warn("Consultation format unknown for business {}: {}", businessId, e.getClass().getSimpleName());
                    return null;
                }
            });
            return v == null ? null : v.equals("Online");
        }

        String courses() {
            return text("COURSES", "Courses (separate with ;)", () -> {
                if (client.phoneTail().isEmpty() && client.address().isEmpty()) return null;
                return jdbc.queryForList("SELECT coalesce(nullif(trim(course_name), ''), '') FROM academy_lead WHERE business_id = ? "
                                + "AND ((? <> '' AND right(regexp_replace(coalesce(phone, ''), '\\D', '', 'g'), 10) = ?) "
                                + "OR (? <> '' AND lower(email) = ?)) ORDER BY created_at DESC LIMIT 1",
                        String.class, businessId, client.phoneTail(), client.phoneTail(), client.address(), client.address())
                        .stream().findFirst().orElse(null);
            });
        }

        private record LiveOffer(long id, Instant expiresAt) {
        }

        private LiveOffer offer() {
            if (client.squareIds().isEmpty()) return null;
            return jdbc.query("SELECT id, offer_expires_at FROM consultation_follow_up WHERE business_id = ? "
                            + "AND square_customer_id = ANY(?::text[]) AND offer_state = 'SENT' AND offer_expires_at > now() "
                            + "ORDER BY offer_expires_at DESC LIMIT 1",
                    (rs, i) -> new LiveOffer(rs.getLong("id"), rs.getTimestamp("offer_expires_at").toInstant()),
                    businessId, client.squareIds().toArray(new String[0])).stream().findFirst().orElse(null);
        }

        private String offerWarning() {
            return "This client has no active $75 offer in Square, so the discount will not apply by itself. "
                    + "Send this letter only if you will honor the $75.";
        }

        String reviewFlowLink(int rating) {
            if (client.phoneTail().isEmpty()) return null;
            List<Long> flow = jdbc.queryForList("SELECT id FROM sms_reply_flow WHERE business_id = ? AND automation_key = 'checkout_review_request' "
                            + "AND right(regexp_replace(coalesce(phone_number, ''), '\\D', '', 'g'), 10) = ? "
                            + "AND created_at > now() - interval '30 days' ORDER BY created_at DESC LIMIT 1",
                    Long.class, businessId, client.phoneTail());
            if (flow.isEmpty()) return null;
            long expires = Instant.now().plus(Duration.ofDays(7)).getEpochSecond();
            String signature = ratingSigner.sign(flow.get(0), rating, expires);
            return signature == null ? null : publicBaseUrl + "/api/public/checkout-review/rate?flow=" + flow.get(0)
                    + "&rating=" + rating + "&exp=" + expires + "&sig=" + signature;
        }

        Business business() {
            return businesses.findById(businessId).orElse(null);
        }
    }

    private void fill(Form form, String template, String token, Map<String, String> values, Map<String, String> labels) {
        PreVisitNurtureContent.Studio studio = content.studio(form.businessId).orElse(new PreVisitNurtureContent.Studio("", "", ""));
        String value = null;
        String label = token;
        boolean safe = false;
        switch (token) {
            case "FNAME" -> {
                label = "First name";
                value = form.name();
            }
            case "ARTIST", "ARTIST_CAP", "ARTIST_PHOTO_URL", "ARTIST_HEADLINE", "ARTIST_BIO", "ARTIST_QUOTE", "ARTIST_QUOTE_AUTHOR" -> {
                label = "Artist";
                String artist = form.artist();
                if (artist != null) {
                    PreVisitNurtureContent.Artist p = content.artist(form.businessId, artist)
                            .orElse(new PreVisitNurtureContent.Artist("", "", "", "", ""));
                    value = switch (token) {
                        case "ARTIST_PHOTO_URL" -> p.photoUrl();
                        case "ARTIST_HEADLINE" -> p.headline();
                        case "ARTIST_BIO" -> p.bio();
                        case "ARTIST_QUOTE" -> p.quote();
                        case "ARTIST_QUOTE_AUTHOR" -> p.quoteAuthor();
                        default -> artist;
                    };
                }
            }
            case "STUDIO_ADDRESS" -> value = studio.address();
            case "TEXT_NUMBER" -> value = studio.textNumber();
            case "DAY" -> {
                label = "Visit date";
                LocalDate date = form.visitDate();
                value = date == null ? null : date.format(DAY);
            }
            case "RELATIVE_DAY" -> {
                label = "Visit date";
                LocalDate date = form.visitDate();
                value = date == null ? null : relativeDay(date);
            }
            case "TIME" -> {
                label = "Visit time";
                LocalTime time = form.visitTime();
                value = time == null ? null : time.format(TIME);
            }
            case "FORMAT_TITLE", "FORMAT_DETAILS" -> {
                label = "Consultation format";
                Boolean online = form.online();
                String artist = form.artist();
                if (online != null && artist != null) {
                    value = token.equals("FORMAT_TITLE") ? (online ? "Online consultation, by phone" : "In-studio consultation")
                            : online ? cap(artist) + " will call you at the phone number you booked with. There's no need to come to the studio."
                            : "At our studio, " + studio.address() + ". Please arrive 5 minutes early.";
                }
            }
            case "CALENDAR_URL" -> {
                label = "Visit date";
                LocalDate date = form.visitDate();
                LocalTime time = form.visitTime();
                Boolean online = form.online();
                String artist = form.artist();
                if (date != null && time != null && online != null && artist != null) {
                    value = PreVisitNurtureScheduler.calendarUrl(ZonedDateTime.of(date, time, PACIFIC).toInstant(),
                            CONSULTATION_MINUTES, online, artist, studio);
                }
            }
            case "TECHNICIAN_CLAUSE" -> {
                String technician = form.technician();
                boolean winback = template.endsWith("winback") || template.startsWith("same_day");
                value = technician != null ? " with " + technician : "";
                if (winback) value = technician != null ? "with " + technician : "for your next visit";
            }
            case "OFFER_LABEL" -> {
                String technician = form.technician();
                value = technician == null ? "Your next visit" : "Your next visit with " + technician;
            }
            case "DISCOUNT" -> {
                label = "Discount";
                String code = template.startsWith("same_day") ? PromoConfigService.REBOOK_PROMO_CODE : PromoConfigService.WINBACK_PROMO_CODE;
                value = form.text("DISCOUNT", "Discount (for example $5)", () -> promos.get(form.businessId, code)
                        .map(t -> PromoConfigService.formatDollars(t.discountCents())).orElse(null));
                form.warnings.add("Square will not apply this discount by itself: add it at checkout. The letter also says "
                        + "you texted the offer earlier and that it expires tonight.");
            }
            case "LINK" -> {
                label = "Booking link";
                value = form.field("LINK", label, "url", true, List.of(), () -> switch (template) {
                    case "color_booster_reminder" -> "https://pmu-annakara.com/?book=color-booster";
                    case "touchup_reminder" -> "https://pmu-annakara.com/?book=touch-up";
                    default -> {
                        Business b = form.business();
                        yield b == null || b.publicSiteUrl() == null ? null : b.publicSiteUrl() + "/";
                    }
                });
            }
            case "BOOK_URL" -> {
                label = "Booking link";
                var offer = form.offer();
                value = form.field("BOOK_URL", label, "url", true, List.of(),
                        () -> offer == null ? "https://pmu-annakara.com/?book=procedure" : consultationLinks.offerBookUrl(offer.id()));
                if (offer == null) form.warnings.add(form.offerWarning());
            }
            case "EXPIRES" -> {
                label = "Offer end date";
                var offer = form.offer();
                String date = form.field("EXPIRES", label, "date", true, List.of(),
                        () -> offer == null ? null : offer.expiresAt().atZone(PACIFIC).toLocalDate().toString());
                value = date == null ? null : LocalDate.parse(date).format(DAY);
                if (offer == null) form.warnings.add(form.offerWarning());
            }
            case "LINK_1", "LINK_2", "LINK_3", "LINK_4", "LINK_5" -> {
                label = "Review link";
                String signed = form.reviewFlowLink(token.charAt(5) - '0');
                if (signed != null) {
                    value = signed;
                } else {
                    value = form.field("REVIEW_URL", label, "url", true, List.of(), () -> {
                        Business b = form.business();
                        if (b == null) return null;
                        String first = CheckoutReviewLinks.resolve(CheckoutReviewLinks.yelpFirst(b)
                                ? CheckoutReviewLinks.YELP_REVIEW_TARGET : CheckoutReviewLinks.GOOGLE_REVIEW_TARGET, b);
                        return first != null ? first : CheckoutReviewLinks.resolve(CheckoutReviewLinks.FEEDBACK_FORM_TARGET, b);
                    });
                    form.warnings.add("There is no recent review text for this client, so all five faces open the same review page.");
                }
            }
            case "COURSES_TEXT", "COURSES_HTML" -> {
                label = "Courses";
                String courses = form.courses();
                if (courses != null) {
                    value = token.equals("COURSES_TEXT") ? HtmlUtils.htmlEscape(coursesText(courses)) : coursesHtml(courses);
                    safe = true;
                }
            }
            default -> value = form.text(token, token, () -> null);
        }
        labels.put(token, label);
        if (value != null) values.put(token, safe ? value : HtmlUtils.htmlEscape(value));
    }

    /** Subject lines as the automations write them; without a name the name part is dropped. */
    private String subject(Form form, String template) {
        String name = value(form, "FNAME");
        String comma = name == null ? "" : ", " + name;
        String artist = value(form, "ARTIST") == null ? "your artist" : value(form, "ARTIST");
        String date = value(form, "VISIT_DATE");
        String time = value(form, "VISIT_TIME");
        return switch (template) {
            case "consultation_follow_up_info" -> "A few things that help you decide" + comma;
            case "consultation_follow_up_offer" -> "Last chance: $75 OFF your procedure" + comma;
            case "lead_follow_up" -> "Still thinking about it" + comma + "?";
            case "pre_visit_nurture_welcome" -> "You're booked" + comma + "! A little about us";
            case "pre_visit_nurture_reminder" -> "See you tomorrow" + comma + "!";
            case "pre_visit_nurture_consultation_welcome" -> "Your consultation with " + artist + ": what to expect";
            case "pre_visit_nurture_consultation_meet_artist" -> "Meet " + artist + ", your PMU artist";
            case "pre_visit_nurture_consultation_prep" -> "Getting ready for your consultation with " + artist;
            case "pre_visit_nurture_consultation_reminder" -> date == null || time == null ? "Your consultation with " + artist
                    : relativeDay(LocalDate.parse(date)) + " at " + LocalTime.parse(time).format(TIME) + ": your consultation with " + artist;
            case "touchup_reminder" -> "Time for your touch-up" + comma;
            case "color_booster_reminder" -> "Time for your color booster" + comma;
            case "checkout_review_request" -> "How was your visit" + comma + "?";
            case "same_day_rebooking_discount", "repeat_customer_winback", "lapsed_customer_winback" -> "Last call" + comma + " 💛";
            case "academy_request_confirmation" -> "We got your request" + comma;
            case "academy_reviews" -> "What our students say";
            case "academy_checkin" -> "Any questions" + comma + "?";
            case "academy_payment_plans" -> "Secure your spot with $1,000";
            default -> "A note for you";
        };
    }

    private static String preview(Form form, String template) {
        return switch (template) {
            case "consultation_follow_up_info" -> "Does it hurt, real results, and payment plans";
            case "lead_follow_up" -> "No rush, just wanted to say hi";
            case "checkout_review_request" -> "One tap tells us everything, takes 2 seconds";
            case "touchup_reminder", "color_booster_reminder" -> "A personal note from Anna";
            case "academy_request_confirmation" -> "Here's what happens next, plus prices and payment plans.";
            case "academy_reviews" -> "Rated 4.9 on Google by our students.";
            case "academy_checkin" -> "We're happy to help you pick dates or a payment plan.";
            case "academy_payment_plans" -> "Payment plans with Klarna, Affirm and PayPal.";
            case "pre_visit_nurture_welcome" -> "Excited to see you, here's what to expect";
            case "pre_visit_nurture_reminder" -> "Quick reminder + what you need to know before you come in";
            default -> null;
        };
    }

    private static String value(Form form, String key) {
        Field f = form.fields.get(key);
        if (f == null || f.value().isEmpty() || !valid(f.type(), f.value())
                || (!f.options().isEmpty() && !f.options().contains(f.value()))) return null;
        return f.value();
    }

    private static boolean valid(String type, String value) {
        if (value.contains("{{") || value.contains("*|")) return false;
        try {
            switch (type) {
                case "url" -> {
                    return value.matches("(?i)https?://[^\\s\"<>]+\\.[^\\s\"<>]+");
                }
                case "date" -> LocalDate.parse(value);
                case "time" -> LocalTime.parse(value);
                default -> {
                }
            }
            return true;
        } catch (DateTimeParseException e) {
            return false;
        }
    }

    private static String relativeDay(LocalDate date) {
        return PreVisitNurtureScheduler.relativeDay(date, LocalDate.now(PACIFIC), date.atStartOfDay(PACIFIC));
    }

    private static String cap(String s) {
        return s.isEmpty() ? s : Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    private static List<String> courseList(String courses) {
        List<String> out = new ArrayList<>();
        for (String c : courses.split(";")) if (!c.isBlank()) out.add(c.trim());
        return out;
    }

    private static String coursesText(String courses) {
        List<String> c = courseList(courses);
        if (c.size() < 2) return c.isEmpty() ? "PMU training" : c.get(0);
        return String.join(", ", c.subList(0, c.size() - 1)) + " and " + c.get(c.size() - 1);
    }

    private static String coursesHtml(String courses) {
        return String.join("<br>", courseList(courses).stream()
                .map(c -> "&#10003;&nbsp; <b>" + HtmlUtils.htmlEscape(c) + "</b>").toList());
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
