package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.SignNowConnectionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.security.SecureRandom;
import java.sql.Date;
import java.sql.Timestamp;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Enrollment agreements of Academy leads. The caller has already checked that the lead belongs to
 * the business and may be seen; every query here is scoped by business id.
 *
 * <p>An agreement is never edited: changed values make a new version and the unsigned one before it
 * is deleted in SignNow, which kills its link. A signed agreement stays as it is.
 */
@Service
public class AgreementService {

    private static final Logger log = LoggerFactory.getLogger(AgreementService.class);
    static final ZoneId ZONE = ZoneId.of("America/Los_Angeles");
    public static final BigDecimal DEFAULT_DEPOSIT = BigDecimal.valueOf(1000);
    public static final int BALANCE_DAYS_BEFORE_START = 14;
    private static final BigDecimal MAX_TUITION = BigDecimal.valueOf(100_000);
    private static final Pattern EMAIL = Pattern.compile("[^\\s@]+@[^\\s@]+\\.[^\\s@]+");
    private static final DateTimeFormatter LONG_DATE = DateTimeFormatter.ofPattern("MMMM d, yyyy", Locale.US);
    private static final String COLUMNS = "id, business_id, lead_id, signnow_document_id, status, student_name, "
            + "student_email, certificate_name, course_name, start_date, tuition, deposit, balance_due_date, "
            + "signing_link, signed_at, signed_pdf IS NOT NULL AS has_pdf, webhook_token, webhook_secret_encrypted, "
            + "webhook_subscription_ids, last_error, created_by, created_at, last_status_at, course_slug, "
            + "course_snapshot_sha256, agreement_version, promo_consent";

    /** What the form sends. Tuition, deposit and due date may be left out. */
    public record Form(String studentName, String studentEmail, String certificateName, String courseSlug,
                       LocalDate startDate, BigDecimal tuition, BigDecimal deposit, LocalDate balanceDueDate) {
    }

    /** A validated form with the calculated values. */
    public record Terms(String studentName, String studentEmail, String certificateName, String courseSlug,
                        String courseName, LocalDate startDate, BigDecimal tuition, BigDecimal deposit, BigDecimal balance,
                        LocalDate balanceDueDate) {
        /** The text of each agreement field that follows from the terms. */
        Map<String, String> fieldValues() {
            Map<String, String> v = new LinkedHashMap<>();
            v.put("student_name", studentName);
            v.put("student_email", studentEmail);
            v.put("certificate_name", certificateName);
            v.put("course_name", courseName);
            v.put("start_date", LONG_DATE.format(startDate));
            v.put("tuition", money(tuition));
            v.put("deposit", money(deposit));
            v.put("balance", money(balance));
            v.put("balance_due_date", LONG_DATE.format(balanceDueDate));
            return v;
        }
    }

    /** The validated terms with the course they were made for, as it stands now. */
    public record Draft(Terms terms, AgreementCourseCatalog.Snapshot course) {
        /** Every value filled into the document. */
        Map<String, String> documentValues() {
            Map<String, String> v = terms.fieldValues();
            v.put("course_snapshot_date", LONG_DATE.format(course.fetchedAt().atZone(ZONE)));
            return v;
        }
    }

    /** {@code promoConsent}: the optional photo and video checkbox of a signed agreement, {@code null}
     * when unknown. */
    public record Agreement(long id, int version, String status, String studentName, String studentEmail,
                            String certificateName, String courseSlug, String courseName, LocalDate startDate, BigDecimal tuition,
                            BigDecimal deposit, BigDecimal balance, LocalDate balanceDueDate, String signingLink,
                            Instant signedAt, boolean hasSignedPdf, String lastError, String createdBy,
                            Instant createdAt, Instant lastStatusAt, Boolean promoConsent) {
    }

    private record Row(long id, long businessId, long leadId, String documentId, String status, Terms terms,
                       String signingLink, Instant signedAt, boolean hasPdf, String webhookToken,
                       String webhookSecretEncrypted, String subscriptionIds, String lastError, String createdBy,
                       Instant createdAt, Instant lastStatusAt, String courseSha, String agreementVersion,
                       Boolean promoConsent) {
        boolean open() {
            return "SENT".equals(status) || "VIEWED".equals(status);
        }

        Agreement view(int version) {
            return new Agreement(id, version, status, terms.studentName(), terms.studentEmail(),
                    terms.certificateName(), terms.courseSlug(), terms.courseName(), terms.startDate(), terms.tuition(), terms.deposit(),
                    terms.balance(), terms.balanceDueDate(), open() ? signingLink : null, signedAt, hasPdf, lastError,
                    createdBy, createdAt, lastStatusAt, promoConsent);
        }
    }

    private static final RowMapper<Row> ROW = (rs, i) -> {
        BigDecimal tuition = rs.getBigDecimal("tuition");
        BigDecimal deposit = rs.getBigDecimal("deposit");
        Terms terms = new Terms(rs.getString("student_name"), rs.getString("student_email"),
                rs.getString("certificate_name"), rs.getString("course_slug"), rs.getString("course_name"),
                rs.getDate("start_date").toLocalDate(),
                tuition, deposit, tuition.subtract(deposit), rs.getDate("balance_due_date").toLocalDate());
        Timestamp signed = rs.getTimestamp("signed_at");
        return new Row(rs.getLong("id"), rs.getLong("business_id"), rs.getLong("lead_id"),
                rs.getString("signnow_document_id"), rs.getString("status"), terms, rs.getString("signing_link"),
                signed == null ? null : signed.toInstant(), rs.getBoolean("has_pdf"), rs.getString("webhook_token"),
                rs.getString("webhook_secret_encrypted"), rs.getString("webhook_subscription_ids"),
                rs.getString("last_error"), rs.getString("created_by"), rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("last_status_at").toInstant(), rs.getString("course_snapshot_sha256"),
                rs.getString("agreement_version"), rs.getObject("promo_consent", Boolean.class));
    };

    private final JdbcTemplate jdbc;
    private final AgreementDocuments documents;
    private final SignNowClient client;
    private final SignNowInviteUsageService usage;
    private final SignNowConnectionRepository connections;
    private final SeoCredentialCipher cipher;
    private final AgreementCourseCatalog catalog;
    private final AgreementPdf pdf;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();

    @Autowired
    public AgreementService(JdbcTemplate jdbc, AgreementDocuments documents, SignNowClient client,
                            SignNowInviteUsageService usage, SignNowConnectionRepository connections,
                            SeoCredentialCipher cipher, AgreementCourseCatalog catalog, AgreementPdf pdf) {
        this(jdbc, documents, client, usage, connections, cipher, catalog, pdf, Clock.systemUTC());
    }

    AgreementService(JdbcTemplate jdbc, AgreementDocuments documents, SignNowClient client,
                     SignNowInviteUsageService usage, SignNowConnectionRepository connections,
                     SeoCredentialCipher cipher, AgreementCourseCatalog catalog, AgreementPdf pdf, Clock clock) {
        this.jdbc = jdbc;
        this.documents = documents;
        this.client = client;
        this.usage = usage;
        this.connections = connections;
        this.cipher = cipher;
        this.catalog = catalog;
        this.pdf = pdf;
        this.clock = clock;
    }

    public LocalDate today() {
        return LocalDate.now(clock.withZone(ZONE));
    }

    /** Validates the form and fills in the calculated values. */
    public Terms terms(Form form) {
        return draft(form).terms();
    }

    /** {@link #terms} together with the course snapshot it was validated against. Fails when the
     * course list on the website cannot be read. */
    public Draft draft(Form form) {
        if (form == null) throw invalid("FORM", "The form is empty");
        String name = line(form.studentName(), 60, "STUDENT_NAME", "Enter the student's name (up to 60 characters)");
        String email = line(form.studentEmail(), 60, "STUDENT_EMAIL", "Enter the student's email (up to 60 characters)");
        if (!EMAIL.matcher(email).matches()) throw invalid("STUDENT_EMAIL", "The email address is not valid");
        String certificate = form.certificateName() == null || form.certificateName().isBlank() ? name
                : line(form.certificateName(), 60, "CERTIFICATE_NAME", "The certificate name is too long");
        if (form.courseSlug() == null || form.courseSlug().isBlank()) throw invalid("COURSE", "Choose a course");
        AgreementCourseCatalog.Snapshot snapshot = catalog.snapshot(catalog.catalog(), form.courseSlug());
        AgreementCourseCatalog.Course course = snapshot.course();
        LocalDate today = today();
        LocalDate start = form.startDate();
        if (start == null || !start.isAfter(today) || start.isAfter(today.plusYears(2))) {
            throw invalid("START_DATE", "The start date must be in the future");
        }
        BigDecimal price = form.tuition() == null ? course.price() : form.tuition();
        if (price == null) throw invalid("TUITION", "Enter the tuition");
        BigDecimal tuition = amount(price, "TUITION");
        if (tuition.signum() <= 0 || tuition.compareTo(MAX_TUITION) > 0) {
            throw invalid("TUITION", "Enter the tuition");
        }
        BigDecimal deposit = amount(form.deposit() == null ? DEFAULT_DEPOSIT.min(tuition) : form.deposit(), "DEPOSIT");
        if (deposit.signum() < 0) throw invalid("DEPOSIT", "The deposit cannot be negative");
        if (deposit.compareTo(tuition) > 0) throw invalid("DEPOSIT", "The deposit cannot be more than the tuition");
        LocalDate due = form.balanceDueDate() != null ? form.balanceDueDate() : defaultDueDate(start, today);
        if (due.isBefore(today) || due.isAfter(start)) {
            throw invalid("BALANCE_DUE_DATE", "The balance due date must be between today and the start date");
        }
        return new Draft(new Terms(name, email, certificate, course.slug(), course.name(), start, tuition, deposit,
                tuition.subtract(deposit), due), snapshot);
    }

    static LocalDate defaultDueDate(LocalDate start, LocalDate today) {
        LocalDate due = start.minusDays(BALANCE_DAYS_BEFORE_START);
        return due.isBefore(today) ? today : due;
    }

    /** Newest first, with version numbers counted from the first agreement of the same course and date. */
    public List<Agreement> list(long businessId, long leadId) {
        List<Row> rows = jdbc.query("SELECT " + COLUMNS + " FROM agreements WHERE business_id = ? AND lead_id = ? "
                + "ORDER BY id DESC", ROW, businessId, leadId);
        // Versions are counted per course and start date: the student's second agreement starts at version 1.
        java.util.Map<String, Integer> perCourse = new java.util.HashMap<>();
        for (Row r : rows) perCourse.merge(r.terms().courseSlug() + "|" + r.terms().startDate(), 1, Integer::sum);
        java.util.List<Agreement> out = new java.util.ArrayList<>();
        for (Row r : rows) {
            String key = r.terms().courseSlug() + "|" + r.terms().startDate();
            out.add(r.view(perCourse.get(key)));
            perCourse.merge(key, -1, Integer::sum);
        }
        return out;
    }

    public Agreement get(long businessId, long leadId, long id) {
        return list(businessId, leadId).stream().filter(a -> a.id() == id).findFirst()
                .orElseThrow(() -> new AgreementException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such agreement"));
    }

    /**
     * Makes the agreement and its signing link. The same values as the live agreement return that
     * one; different values replace it with a new version.
     */
    public Agreement create(long businessId, long leadId, Form form, String by) {
        Draft draft = draft(form);
        Terms terms = draft.terms();
        documents.requireConnected(businessId);
        // A student may have any number of agreements: another course or another start date is a separate
        // agreement. Only the same course on the same date is a new version that replaces the unsigned one.
        String slug = terms.courseSlug();
        Date start = Date.valueOf(terms.startDate());
        Row latestSigned = rows("business_id = ? AND lead_id = ? AND COALESCE(course_slug, '') = ? AND start_date = ? "
                + "AND status = 'SIGNED'", businessId, leadId, slug, start).stream().findFirst().orElse(null);
        Row active = rows("business_id = ? AND lead_id = ? AND COALESCE(course_slug, '') = ? AND start_date = ? "
                + "AND status IN ('DRAFT', 'SENT', 'VIEWED')", businessId, leadId, slug, start).stream().findFirst().orElse(null);
        if (active == null && latestSigned != null && same(latestSigned, draft)) {
            throw new AgreementException(HttpStatus.CONFLICT, "ALREADY_SIGNED",
                    "An agreement with exactly these values is already signed");
        }
        if (active != null) {
            if ("DRAFT".equals(active.status())) throw busy();
            if (same(active, draft)) return get(businessId, leadId, active.id());
        }
        if (usage.usage(businessId).blocked()) throw limit(businessId);
        SignNowConnectionService.Session session = documents.session(businessId);
        // Made before anything is revoked: a course text that cannot be printed changes nothing.
        Map<String, String> values = draft.documentValues();
        AgreementPdf.Rendered rendered = pdf.render(values, draft.course());
        if (active != null) revoke(session, active, by, "Agreement replaced by a new version");

        String token = randomHex();
        String secret = randomHex();
        long id;
        try {
            id = jdbc.queryForObject("""
                    INSERT INTO agreements (business_id, lead_id, status, student_name, student_email,
                        certificate_name, course_name, start_date, tuition, deposit, balance_due_date,
                        webhook_token, webhook_secret_encrypted, created_by, created_at, updated_at, last_status_at,
                        course_slug, course_snapshot, course_snapshot_sha256, agreement_version)
                    VALUES (?, ?, 'DRAFT', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?) RETURNING id
                    """, Long.class, businessId, leadId, terms.studentName(), terms.studentEmail(),
                    terms.certificateName(), terms.courseName(), Date.valueOf(terms.startDate()), terms.tuition(),
                    terms.deposit(), Date.valueOf(terms.balanceDueDate()), token, cipher.encrypt(secret), by, now(),
                    now(), now(), terms.courseSlug(), draft.course().json(), draft.course().sha256(), pdf.version());
        } catch (DuplicateKeyException e) {
            throw busy();
        }
        AgreementDocuments.Created[] created = new AgreementDocuments.Created[1];
        try {
            usage.createWithinLimit(businessId, leadId, () -> {
                created[0] = documents.createDocument(session, rendered,
                        "Enrollment Agreement - " + terms.studentName() + " - " + terms.startDate(),
                        values, terms.studentName(),
                        documentId -> jdbc.update("UPDATE agreements SET signnow_document_id = ? WHERE id = ?",
                                documentId, id));
                return created[0].documentId();
            });
            int updated = jdbc.update("UPDATE agreements SET status = 'SENT', signing_link = ?, updated_at = ?, "
                    + "last_status_at = ? WHERE id = ? AND status = 'DRAFT'", created[0].link(), now(), now(), id);
            if (updated == 0) throw busy();
        } catch (RuntimeException e) {
            if (created[0] != null) documents.deleteQuietly(session, created[0].documentId());
            jdbc.update("DELETE FROM agreements WHERE id = ? AND status = 'DRAFT'", id);
            if (e instanceof ResponseStatusException r && r.getStatusCode() == HttpStatus.CONFLICT) {
                throw limit(businessId);
            }
            throw e;
        }
        event(businessId, leadId, "Agreement created: " + terms.courseName() + ", " + money(terms.tuition()), by);
        String subscriptions = documents.subscribe(session, created[0].documentId(), token, secret);
        if (subscriptions != null) {
            jdbc.update("UPDATE agreements SET webhook_subscription_ids = ? WHERE id = ?", subscriptions, id);
        }
        return get(businessId, leadId, id);
    }

    /** Withdraws the unsigned agreement: its SignNow document, and with it the link, is deleted. */
    public Agreement revoke(long businessId, long leadId, long id, String by) {
        Row row = require(businessId, leadId, id);
        if ("SIGNED".equals(row.status())) {
            throw new AgreementException(HttpStatus.CONFLICT, "ALREADY_SIGNED",
                    "A signed agreement cannot be revoked here");
        }
        if ("VOIDED".equals(row.status())) return get(businessId, leadId, id);
        revoke(documents.session(businessId), row, by, "Agreement revoked");
        return get(businessId, leadId, id);
    }

    private void revoke(SignNowConnectionService.Session session, Row row, String by, String eventText) {
        // The student may have signed a moment ago: a signed document is never deleted.
        if (row.open() && row.documentId() != null) {
            try {
                if ("SIGNED".equals(sync(session, row))) {
                    throw new AgreementException(HttpStatus.CONFLICT, "ALREADY_SIGNED",
                            "The student has just signed this agreement");
                }
            } catch (SignNowException e) {
                if (e.status() != 404) throw e;
            }
        }
        if (row.documentId() != null) {
            documents.unsubscribeQuietly(session, row.subscriptionIds());
            client.delete(session.environment(), session.accessToken(), row.documentId());
        }
        int updated = jdbc.update("UPDATE agreements SET status = 'VOIDED', signing_link = NULL, last_error = NULL, "
                + "updated_at = ?, last_status_at = ? WHERE id = ? AND status <> 'SIGNED' AND status <> 'VOIDED'",
                now(), now(), row.id());
        if (updated > 0) event(row.businessId(), row.leadId(), eventText + ": " + row.terms().courseName(), by);
    }

    /** Asks SignNow where the agreement stands now. */
    public Agreement refresh(long businessId, long leadId, long id) {
        Row row = require(businessId, leadId, id);
        if (row.open()) syncRecordingErrors(documents.session(businessId), row);
        return get(businessId, leadId, id);
    }

    /** The stored signed PDF, or {@code null}. */
    public byte[] signedPdf(long businessId, long leadId, long id) {
        return jdbc.query("SELECT signed_pdf FROM agreements WHERE business_id = ? AND lead_id = ? AND id = ? "
                + "AND status = 'SIGNED'", rs -> rs.next() ? rs.getBytes(1) : null, businessId, leadId, id);
    }

    /** One pass over every agreement waiting for a signature, one sign-in per business. */
    public void pollOpen() {
        // A creation that crashed halfway leaves a DRAFT that would block the lead forever.
        List<Row> stale = rows("status = 'DRAFT' AND created_at < ?",
                Timestamp.from(clock.instant().minusSeconds(900)));
        Map<Long, List<Row>> byBusiness = new LinkedHashMap<>();
        for (Row row : stale) byBusiness.computeIfAbsent(row.businessId(), k -> new java.util.ArrayList<>()).add(row);
        for (Row row : rows("status IN ('SENT', 'VIEWED') ORDER BY last_status_at")) {
            byBusiness.computeIfAbsent(row.businessId(), k -> new java.util.ArrayList<>()).add(row);
        }
        byBusiness.forEach((businessId, list) -> {
            SignNowConnectionService.Session session;
            try {
                session = documents.session(businessId);
            } catch (RuntimeException e) {
                log.warn("SignNow status check skipped for business {}: {}", businessId, e.getMessage());
                return;
            }
            for (Row row : list) {
                try {
                    if ("DRAFT".equals(row.status())) {
                        if (row.documentId() != null) {
                            client.delete(session.environment(), session.accessToken(), row.documentId());
                        }
                        jdbc.update("DELETE FROM agreements WHERE id = ? AND status = 'DRAFT'", row.id());
                    } else {
                        syncRecordingErrors(session, row);
                    }
                } catch (RuntimeException e) {
                    log.warn("SignNow status check failed for agreement {}: {}", row.id(), e.getMessage());
                }
            }
        });
    }

    /** Webhook delivery: {@code false} when the token is unknown or the signature does not match.
     * The payload itself is not trusted; the status is read from SignNow. */
    public boolean webhook(String token, byte[] body, String signature) {
        Row row = rows("webhook_token = ?", token).stream().findFirst().orElse(null);
        if (row == null || row.webhookSecretEncrypted() == null || signature == null
                || !SignNowWebhookSignature.matches(cipher.decrypt(row.webhookSecretEncrypted()), body, signature)) {
            return false;
        }
        if (row.open()) {
            try {
                syncRecordingErrors(documents.session(row.businessId()), row);
            } catch (RuntimeException e) {
                // The poll tries again; an error answer would only get the subscription cancelled.
                log.warn("SignNow webhook for agreement {} not processed: {}", row.id(), e.getMessage());
            }
        }
        return true;
    }

    private void syncRecordingErrors(SignNowConnectionService.Session session, Row row) {
        try {
            sync(session, row);
        } catch (SignNowException e) {
            jdbc.update("UPDATE agreements SET last_error = ?, updated_at = ? WHERE id = ?",
                    e.status() == 404 ? "The document was not found in SignNow" : e.getMessage(), now(), row.id());
        }
    }

    /** Moves an open agreement forward. A signature is recorded only together with the stored PDF. */
    private String sync(SignNowConnectionService.Session session, Row row) {
        JsonNode document = client.document(session.environment(), session.accessToken(), row.documentId());
        JsonNode history = client.history(session.environment(), session.accessToken(), row.documentId());
        String owner = connections.findById(row.businessId()).map(SignNowConnection::getAccountEmail).orElse(null);
        AgreementStatusReader.State state = AgreementStatusReader.read(document, history, owner);
        if ("SIGNED".equals(state.status())) {
            byte[] pdf = client.downloadSigned(session.environment(), session.accessToken(), row.documentId());
            Instant signedAt = state.signedAt() != null ? state.signedAt() : clock.instant();
            AgreementCheckboxes.Reading checkboxes = checkboxes(session, row.documentId(), document);
            int updated = jdbc.update("UPDATE agreements SET status = 'SIGNED', signed_at = ?, signed_pdf = ?, "
                    + "audit_trail = ?, promo_consent = ?, checkbox_readout = ?, last_error = NULL, updated_at = ?, "
                    + "last_status_at = ? "
                    + "WHERE id = ? AND status IN ('SENT', 'VIEWED')", Timestamp.from(signedAt), pdf,
                    history.toString(), checkboxes.promoConsent(), checkboxes.raw(), now(), now(), row.id());
            if (updated > 0) {
                event(row.businessId(), row.leadId(), "Agreement signed: " + row.terms().courseName(), "SignNow");
                documents.unsubscribeQuietly(session, row.subscriptionIds());
            }
            return state.status();
        }
        // VIEWED never falls back to SENT.
        String next = "SENT".equals(state.status()) ? row.status() : state.status();
        if (next.equals(row.status())) {
            if (row.lastError() != null) {
                jdbc.update("UPDATE agreements SET last_error = NULL WHERE id = ?", row.id());
            }
            return next;
        }
        int updated = jdbc.update("UPDATE agreements SET status = ?, last_error = NULL, updated_at = ?, "
                + "last_status_at = ? WHERE id = ? AND status IN ('SENT', 'VIEWED')", next, now(), now(), row.id());
        if (updated > 0 && "DECLINED".equals(next)) {
            event(row.businessId(), row.leadId(), "Agreement declined: " + row.terms().courseName(), "SignNow");
        }
        return next;
    }

    /** A signature is recorded even when the checkboxes cannot be read: the signed PDF shows them. */
    private AgreementCheckboxes.Reading checkboxes(SignNowConnectionService.Session session, String documentId,
                                                   JsonNode document) {
        try {
            return AgreementCheckboxes.read(document,
                    client.fieldValues(session.environment(), session.accessToken(), documentId));
        } catch (SignNowException e) {
            log.warn("SignNow checkbox values of {} not read: {}", documentId, e.getMessage());
            return new AgreementCheckboxes.Reading(null, null);
        }
    }

    private void event(long businessId, long leadId, String text, String by) {
        jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) "
                + "VALUES (?, ?, 'CONTRACT', ?, ?)", leadId, businessId, text, by);
    }

    private Row require(long businessId, long leadId, long id) {
        return rows("business_id = ? AND lead_id = ? AND id = ?", businessId, leadId, id).stream().findFirst()
                .orElseThrow(() -> new AgreementException(HttpStatus.NOT_FOUND, "NOT_FOUND", "No such agreement"));
    }

    private List<Row> rows(String where, Object... args) {
        String order = where.contains("ORDER BY") ? "" : " ORDER BY id DESC";
        return jdbc.query("SELECT " + COLUMNS + " FROM agreements WHERE " + where + order, ROW, args);
    }

    /** Same terms, same wording and the same course text. A new day alone makes no new version. */
    private boolean same(Row existing, Draft draft) {
        return existing.terms().fieldValues().equals(draft.terms().fieldValues())
                && draft.course().sha256().equals(existing.courseSha())
                && pdf.version().equals(existing.agreementVersion());
    }

    private AgreementException limit(long businessId) {
        SignNowInviteUsageService.Usage u = usage.usage(businessId);
        return new AgreementException(HttpStatus.CONFLICT, "LIMIT",
                "SignNow invite limit reached: " + u.used() + " of " + u.blockAt() + " used in " + u.year());
    }

    private static AgreementException busy() {
        return new AgreementException(HttpStatus.CONFLICT, "BUSY",
                "An agreement for this lead is being created right now");
    }

    private Timestamp now() {
        return Timestamp.from(clock.instant());
    }

    private String randomHex() {
        byte[] bytes = new byte[24];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    static String money(BigDecimal value) {
        String pattern = value.stripTrailingZeros().scale() <= 0 ? "#,##0" : "#,##0.00";
        return "$" + new DecimalFormat(pattern, DecimalFormatSymbols.getInstance(Locale.US)).format(value);
    }

    private static BigDecimal amount(BigDecimal value, String code) {
        if (value.stripTrailingZeros().scale() > 2 || value.abs().compareTo(MAX_TUITION) > 0) {
            throw invalid(code, "Enter a normal dollar amount");
        }
        return value.setScale(2, RoundingMode.UNNECESSARY);
    }

    private static String line(String value, int max, String code, String message) {
        String clean = value == null ? "" : value.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        if (clean.isEmpty() || clean.length() > max) throw invalid(code, message);
        return clean;
    }

    private static AgreementException invalid(String code, String message) {
        return new AgreementException(HttpStatus.BAD_REQUEST, code, message);
    }
}
