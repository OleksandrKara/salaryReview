package com.salonreview.signnow;

import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.Business;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.BusinessRepository;
import com.salonreview.repo.SignNowConnectionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Real Postgres, fake SignNow. Not transactional (the invite limit commits on its own), so it
 * deletes what it creates. */
@SpringBootTest
class AgreementDatabaseTest {

    private static final Instant NOW = Instant.parse("2026-12-01T20:00:00Z");
    private static final LocalDate START = LocalDate.of(2027, 1, 15);

    @Autowired private BusinessRepository businesses;
    @Autowired private SignNowConnectionRepository connections;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;

    private final SeoCredentialCipher cipher = new SeoCredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private final AgreementPdf pdf = new AgreementPdf();
    private FakeSignNow signNow;
    private FakeCatalog site;
    private AgreementDocuments documents;
    private AgreementService service;
    private AgreementTrialService trials;
    private long b;
    private long lead;

    @BeforeEach
    void setUp() {
        b = businesses.save(Business.builder().name("Agreements").shortCode("ag-" + System.nanoTime())
                .timezone("America/Los_Angeles").active(true).build()).getId();
        lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, outcome) "
                + "VALUES (?, 'Academy', 'Other', 'fake@example.com', 'MATCHED') RETURNING id", Long.class, b);
        signNow = new FakeSignNow();
        SignNowClient client = new SignNowClient(signNow);
        SignNowConnectionService connectionService =
                new SignNowConnectionService(connections, cipher, client, transactionManager);
        documents = new AgreementDocuments(connections, connectionService, client, transactionManager,
                "https://example.test/");
        site = new FakeCatalog(NOW);
        AgreementCourseCatalog catalog = site.catalog();
        SignNowInviteUsageService usage = new SignNowInviteUsageService(jdbc, transactionManager, clock);
        service = new AgreementService(jdbc, documents, client, usage, connections, cipher, catalog, pdf, clock);
        trials = new AgreementTrialService(jdbc, documents, service, client, cipher, connections, catalog, pdf);
        connections.save(SignNowConnection.builder().businessId(b).clientId("id")
                .clientSecretEncrypted(cipher.encrypt("secret")).refreshTokenEncrypted(cipher.encrypt("refresh-0"))
                .accountEmail("owner@example.com").build());
    }

    @AfterEach
    void cleanUp() {
        for (String table : List.of("agreements", "signnow_trial", "signnow_invite_usage", "signnow_connection",
                "lead_events", "lead_intake")) {
            jdbc.update("DELETE FROM " + table + " WHERE business_id = ?", b);
        }
        jdbc.update("DELETE FROM business WHERE id = ?", b);
    }

    private AgreementService.Form form(String course, String tuition) {
        return new AgreementService.Form("Jane Fake", "fake@example.com", null, course, START,
                tuition == null ? null : new BigDecimal(tuition), null, null);
    }

    private AgreementService.Form form() {
        return form(FakeCatalog.BROWS, null);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql + " AND business_id = ?", Integer.class, b);
    }

    private int invites() {
        return count("SELECT count(*) FROM signnow_invite_usage WHERE true");
    }

    private List<String> events() {
        return jdbc.queryForList("SELECT text FROM lead_events WHERE business_id = ? AND type = 'CONTRACT' ORDER BY id",
                String.class, b);
    }

    private String documentId(long agreement) {
        return jdbc.queryForObject("SELECT signnow_document_id FROM agreements WHERE id = ?", String.class, agreement);
    }

    private static String code(Throwable e) {
        return ((AgreementException) e).code();
    }

    @Test
    @DisplayName("create: own PDF with Schedule A uploaded, values locked, checkboxes, link, invite, snapshot")
    void create() throws Exception {
        AgreementService.Agreement a = service.create(b, lead, form(), "anna");

        assertThat(a.status()).isEqualTo("SENT");
        assertThat(a.version()).isEqualTo(1);
        assertThat(a.courseSlug()).isEqualTo(FakeCatalog.BROWS);
        assertThat(a.courseName()).isEqualTo("Brows Basic Course (Shading, Ombre)");
        assertThat(a.tuition()).isEqualByComparingTo("2470");
        assertThat(a.deposit()).isEqualByComparingTo("1000");
        assertThat(a.balance()).isEqualByComparingTo("1470");
        assertThat(a.balanceDueDate()).isEqualTo(START.minusDays(14));
        assertThat(a.certificateName()).isEqualTo("Jane Fake");
        assertThat(a.promoConsent()).isNull();
        assertThat(a.signingLink()).isEqualTo("https://signnow.test/s/" + documentId(a.id()));
        var fields = signNow.documents.get(documentId(a.id())).path("fields");
        assertThat(fields).hasSize(14);
        assertThat(fields.findValuesAsText("prefilled_text")).containsExactlyInAnyOrder("Jane Fake",
                "fake@example.com", "Jane Fake", "Brows Basic Course (Shading, Ombre)", "January 15, 2027", "$2,470",
                "$1,000", "$1,470", "January 1, 2027", "December 1, 2026");
        assertThat(uploadedText()).contains("ScheduleA:CourseDescription", "Captured:December1,2026");
        assertThat(signNow.count("POST", "/invite")).isZero();
        assertThat(invites()).isEqualTo(1);
        assertThat(events()).containsExactly("Agreement created: Brows Basic Course (Shading, Ombre), $2,470");
        assertThat(signNow.subscriptions).hasSize(2).allSatisfy(s -> assertThat(s)
                .contains("https://example.test/api/public/webhooks/signnow/"));

        var row = jdbc.queryForMap("SELECT course_slug, course_snapshot->>'duration' AS duration, "
                + "course_snapshot->>'sourceUrl' AS source, course_snapshot->>'fetchedAt' AS fetched, "
                + "course_snapshot->>'version' AS version, jsonb_array_length(course_snapshot->'program') AS lines, "
                + "course_snapshot_sha256 AS sha, agreement_version FROM agreements WHERE id = ?", a.id());
        assertThat(row.get("course_slug")).isEqualTo(FakeCatalog.BROWS);
        assertThat(row.get("duration")).isEqualTo("2 full days + a short 3rd day");
        assertThat(row.get("source")).isEqualTo("https://site.test/academy/courses/" + FakeCatalog.BROWS + "/");
        assertThat(row.get("fetched")).isEqualTo(NOW.toString());
        assertThat((String) row.get("version")).hasSize(64);
        assertThat(row.get("lines")).isEqualTo(6);
        assertThat((String) row.get("sha")).hasSize(64);
        assertThat(row.get("agreement_version")).isEqualTo(pdf.version());
    }

    @Test
    @DisplayName("a website change leaves the made agreement alone and gives the next one a new version")
    void websiteChange() {
        AgreementService.Agreement first = service.create(b, lead, form(), "anna");
        String stored = jdbc.queryForObject("SELECT course_snapshot::text FROM agreements WHERE id = ?",
                String.class, first.id());

        site.edit(FakeCatalog.BROWS, c -> c.put("duration", "3 full days"));
        assertThat(service.create(b, lead, form(), "anna").id()).isEqualTo(first.id()); // still cached
        site.expire();
        AgreementService.Agreement second = service.create(b, lead, form(), "anna");

        assertThat(second.id()).isNotEqualTo(first.id());
        assertThat(second.version()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT course_snapshot::text FROM agreements WHERE id = ?", String.class,
                first.id())).isEqualTo(stored).doesNotContain("3 full days");
        assertThat(jdbc.queryForObject("SELECT course_snapshot->>'duration' FROM agreements WHERE id = ?",
                String.class, second.id())).isEqualTo("3 full days");
    }

    @Test
    @DisplayName("an unreadable course list stops creation before SignNow is touched; the live agreement stays")
    void catalogDown() {
        AgreementService.Agreement live = service.create(b, lead, form(), "anna");
        site.expire();
        site.down = true;
        int calls = signNow.sent.size();

        assertThatThrownBy(() -> service.create(b, lead, form(FakeCatalog.BB_GLOW, null), "anna"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("CATALOG"));
        assertThatThrownBy(() -> trials.create(b, null)).satisfies(e -> assertThat(code(e)).isEqualTo("CATALOG"));

        assertThat(signNow.sent).hasSize(calls);
        assertThat(service.get(b, lead, live.id()).status()).isEqualTo("SENT");
        assertThat(invites()).isEqualTo(1);
    }

    @Test
    @DisplayName("signed: the optional photo checkbox is read, and left unknown when SignNow cannot tell")
    void promoConsent() {
        record Case(String refund, String promo, Boolean expected) {
        }
        for (Case c : List.of(new Case("1", "1", true), new Case("1", null, false), new Case("1", "0", false),
                new Case(null, null, null))) {
            AgreementService.Agreement a = service.create(b, lead, form(), "anna");
            signNow.checkboxValues.put("refund_ack", c.refund());
            signNow.checkboxValues.put("promo_consent", c.promo());
            signNow.sign(documentId(a.id()), 1_796_000_000L);
            service.pollOpen();

            AgreementService.Agreement signed = service.get(b, lead, a.id());
            assertThat(signed.status()).isEqualTo("SIGNED");
            assertThat(signed.promoConsent()).isEqualTo(c.expected());
            assertThat(jdbc.queryForObject("SELECT checkbox_readout FROM agreements WHERE id = ?", String.class,
                    a.id())).contains("refund_ack", "promo_consent");
            jdbc.update("DELETE FROM agreements WHERE id = ?", a.id());
        }
        AgreementService.Agreement a = service.create(b, lead, form(), "anna");
        signNow.failValues = true;
        signNow.sign(documentId(a.id()), 1_796_000_000L);
        service.pollOpen();
        assertThat(service.get(b, lead, a.id()).status()).isEqualTo("SIGNED");
        assertThat(service.get(b, lead, a.id()).promoConsent()).isNull();
    }

    private String uploadedText() throws java.io.IOException {
        String body = new String(signNow.lastUpload, StandardCharsets.ISO_8859_1);
        byte[] file = body.substring(body.indexOf("%PDF-"), body.lastIndexOf("\r\n------")).getBytes(StandardCharsets.ISO_8859_1);
        try (var doc = org.apache.pdfbox.Loader.loadPDF(file)) {
            return new org.apache.pdfbox.text.PDFTextStripper().getText(doc).replaceAll("\\s+", "");
        }
    }

    @Test
    @DisplayName("a second course of the same student is a separate live agreement; only the same course is replaced")
    void twoCourses() {
        AgreementService.Agreement brows = service.create(b, lead, form(), "anna");
        AgreementService.Agreement glow = service.create(b, lead, form(FakeCatalog.BB_GLOW, "399"), "anna");

        assertThat(glow.id()).isNotEqualTo(brows.id());
        assertThat(glow.version()).isEqualTo(1);
        assertThat(service.list(b, lead)).extracting(AgreementService.Agreement::status).containsExactly("SENT", "SENT");
        assertThat(service.get(b, lead, brows.id()).signingLink()).isNotNull();
        assertThat(signNow.deleted).isEmpty();
        assertThat(invites()).isEqualTo(2);

        // The same course on another date is one more agreement, not a new version.
        AgreementService.Agreement later = service.create(b, lead, new AgreementService.Form("Jane Fake", "fake@example.com",
                null, FakeCatalog.BROWS, START.plusDays(14), null, null, null), "anna");
        assertThat(later.version()).isEqualTo(1);
        assertThat(service.get(b, lead, brows.id()).status()).isEqualTo("SENT");

        AgreementService.Agreement brows2 = service.create(b, lead, form(FakeCatalog.BROWS, "2170"), "anna");
        assertThat(brows2.version()).isEqualTo(2);
        assertThat(service.get(b, lead, brows.id()).status()).isEqualTo("VOIDED");
        assertThat(service.get(b, lead, glow.id()).status()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("same values return the same agreement; changed values void the old one and delete its document")
    void versions() {
        AgreementService.Agreement first = service.create(b, lead, form(), "anna");
        String firstDocument = documentId(first.id());

        assertThat(service.create(b, lead, form(), "anna").id()).isEqualTo(first.id());
        assertThat(invites()).isEqualTo(1);

        AgreementService.Agreement second = service.create(b, lead,
                form(FakeCatalog.BROWS, "2170"), "anna");

        assertThat(second.version()).isEqualTo(2);
        assertThat(signNow.deleted).contains(firstDocument);
        assertThat(service.list(b, lead)).extracting(AgreementService.Agreement::status).containsExactly("SENT", "VOIDED");
        assertThat(service.get(b, lead, first.id()).signingLink()).isNull();
        assertThat(invites()).isEqualTo(2);
        assertThat(service.list(b + 1_000_000, lead)).isEmpty();
        assertThatThrownBy(() -> service.revoke(b + 1_000_000, lead, second.id(), "x"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("NOT_FOUND"));
    }

    @Test
    @DisplayName("validation: course, future start, deposit not above price, due date window, email")
    void validation() {
        LocalDate today = LocalDate.of(2026, 12, 1);
        String course = FakeCatalog.BB_GLOW;
        record Bad(AgreementService.Form form, String code) {
        }
        for (Bad bad : List.of(
                new Bad(new AgreementService.Form(" ", "a@b.co", null, course, START, null, null, null), "STUDENT_NAME"),
                new Bad(new AgreementService.Form("A", "nope", null, course, START, null, null, null), "STUDENT_EMAIL"),
                new Bad(new AgreementService.Form("A", "a@b.co", null, null, START, null, null, null), "COURSE"),
                new Bad(new AgreementService.Form("A", "a@b.co", null, course, today, null, null, null), "START_DATE"),
                new Bad(new AgreementService.Form("A", "a@b.co", null, course, START, BigDecimal.ZERO, null, null), "TUITION"),
                new Bad(new AgreementService.Form("A", "a@b.co", null, course, START, new BigDecimal("399.999"), null, null), "TUITION"),
                new Bad(new AgreementService.Form("A", "a@b.co", null, course, START, null, new BigDecimal("400"), null), "DEPOSIT"),
                new Bad(new AgreementService.Form("A", "a@b.co", null, course, START, null, null, START.plusDays(1)), "BALANCE_DUE_DATE"),
                new Bad(new AgreementService.Form("A", "a@b.co", null, course, START, null, null, today.minusDays(1)), "BALANCE_DUE_DATE"))) {
            assertThatThrownBy(() -> service.terms(bad.form()))
                    .satisfies(e -> assertThat(code(e)).as(bad.code()).isEqualTo(bad.code()));
        }
        // A course cheaper than the default deposit, starting in five days.
        AgreementService.Terms soon = service.terms(new AgreementService.Form("A", "a@b.co", "Cert", course,
                today.plusDays(5), null, null, null));
        assertThat(soon.deposit()).isEqualByComparingTo("399");
        assertThat(soon.balance()).isEqualByComparingTo("0");
        assertThat(soon.balanceDueDate()).isEqualTo(today);
        assertThat(soon.fieldValues()).containsEntry("balance", "$0").containsEntry("certificate_name", "Cert");
        assertThat(AgreementService.money(new BigDecimal("1234.50"))).isEqualTo("$1,234.50");
    }

    @Test
    @DisplayName("at 240 invites nothing is sent to SignNow and the live agreement stays")
    void limit() {
        AgreementService.Agreement live = service.create(b, lead, form(), "anna");
        jdbc.update("INSERT INTO signnow_invite_usage (business_id, created_at, document_id) "
                + "SELECT ?, ?::timestamptz, 'seed' FROM generate_series(1, 239)", b, "2026-03-01T12:00:00Z");
        long uploads = signNow.count("POST", "/document");

        assertThatThrownBy(() -> service.create(b, lead, form(FakeCatalog.BB_GLOW, null), "anna"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("LIMIT"));

        assertThat(signNow.count("POST", "/document")).isEqualTo(uploads);
        assertThat(service.get(b, lead, live.id()).status()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("an unlocked value or a failed link leaves no document, no row and no invite")
    void failedCreation() {
        signNow.dropRequired = true;
        assertThatThrownBy(() -> service.create(b, lead, form(), "anna")).hasMessageContaining("refund_ack is not required");
        signNow.dropRequired = false;
        signNow.dropLock = true;
        assertThatThrownBy(() -> service.create(b, lead, form(), "anna")).hasMessageContaining("is not locked");
        signNow.dropLock = false;
        signNow.failLink = true;
        assertThatThrownBy(() -> service.create(b, lead, form(), "anna")).isInstanceOf(SignNowException.class);

        assertThat(signNow.documents).isEmpty();
        assertThat(service.list(b, lead)).isEmpty();
        assertThat(invites()).isZero();
        assertThat(events()).isEmpty();
        signNow.failLink = false;
        assertThat(service.create(b, lead, form(), "anna").status()).isEqualTo("SENT");
    }

    @Test
    @DisplayName("poll: viewed, then signed with the PDF stored and one history event")
    void signing() {
        AgreementService.Agreement a = service.create(b, lead, form(), "anna");
        String doc = documentId(a.id());

        signNow.view(doc, "owner@example.com");
        service.pollOpen();
        assertThat(service.get(b, lead, a.id()).status()).isEqualTo("SENT");

        signNow.view(doc, "guest@example.com");
        service.pollOpen();
        assertThat(service.get(b, lead, a.id()).status()).isEqualTo("VIEWED");

        signNow.sign(doc, 1_796_000_000L);
        signNow.failDownload = true;
        service.pollOpen();
        assertThat(service.get(b, lead, a.id()).status()).isEqualTo("VIEWED");
        assertThat(service.get(b, lead, a.id()).lastError()).isNotNull();

        signNow.failDownload = false;
        service.pollOpen();
        service.pollOpen();
        AgreementService.Agreement signed = service.get(b, lead, a.id());
        assertThat(signed.status()).isEqualTo("SIGNED");
        assertThat(signed.signedAt()).isEqualTo(Instant.ofEpochSecond(1_796_000_000L));
        assertThat(signed.hasSignedPdf()).isTrue();
        assertThat(signed.lastError()).isNull();
        assertThat(new String(service.signedPdf(b, lead, a.id()), StandardCharsets.UTF_8)).startsWith("%PDF-signed");
        assertThat(service.signedPdf(b + 1_000_000, lead, a.id())).isNull();
        assertThat(jdbc.queryForObject("SELECT audit_trail FROM agreements WHERE id = ?", String.class, a.id()))
                .contains("document_viewed");
        assertThat(events()).filteredOn(t -> t.startsWith("Agreement signed")).hasSize(1);
        assertThat(signNow.count("DELETE", "/v2/event-subscriptions/")).isEqualTo(2);

        assertThatThrownBy(() -> service.revoke(b, lead, a.id(), "anna"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("ALREADY_SIGNED"));
        assertThatThrownBy(() -> service.create(b, lead, form(), "anna"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("ALREADY_SIGNED"));
        // New values make a new version; the signed one stays signed and its document stays.
        service.create(b, lead, form(FakeCatalog.BB_GLOW, null), "anna");
        assertThat(service.list(b, lead)).extracting(AgreementService.Agreement::status).containsExactly("SENT", "SIGNED");
        assertThat(signNow.documents).containsKey(doc);
    }

    @Test
    @DisplayName("revoke deletes the document, but never one the student has just signed")
    void revoke() {
        AgreementService.Agreement a = service.create(b, lead, form(), "anna");
        signNow.sign(documentId(a.id()), 1_796_000_000L);

        assertThatThrownBy(() -> service.revoke(b, lead, a.id(), "anna"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("ALREADY_SIGNED"));
        assertThat(service.get(b, lead, a.id()).status()).isEqualTo("SIGNED");

        AgreementService.Agreement next = service.create(b, lead, form(FakeCatalog.BB_GLOW, null), "anna");
        String doc = documentId(next.id());
        assertThat(service.revoke(b, lead, next.id(), "anna").status()).isEqualTo("VOIDED");
        assertThat(signNow.deleted).contains(doc);
        assertThat(events()).last().isEqualTo("Agreement revoked: BB Glow");
    }

    @Test
    @DisplayName("webhook: only a correct signature triggers a status read; declined is recorded")
    void webhook() {
        AgreementService.Agreement a = service.create(b, lead, form(), "anna");
        signNow.decline(documentId(a.id()));
        var row = jdbc.queryForMap("SELECT webhook_token, webhook_secret_encrypted FROM agreements WHERE id = ?", a.id());
        String token = (String) row.get("webhook_token");
        String secret = cipher.decrypt((String) row.get("webhook_secret_encrypted"));
        byte[] body = "{\"meta\":{\"event\":\"document.complete\"}}".getBytes(StandardCharsets.UTF_8);

        assertThat(service.webhook(token, body, null)).isFalse();
        assertThat(service.webhook(token, body, SignNowWebhookSignature.sign("wrong", body))).isFalse();
        assertThat(service.webhook("unknown", body, SignNowWebhookSignature.sign(secret, body))).isFalse();
        assertThat(service.get(b, lead, a.id()).status()).isEqualTo("SENT");

        assertThat(service.webhook(token, body, SignNowWebhookSignature.sign(secret, body))).isTrue();
        assertThat(service.get(b, lead, a.id()).status()).isEqualTo("DECLINED");
    }

    @Test
    @DisplayName("a creation that crashed is removed after 15 minutes, with its document")
    void staleDraft() {
        String orphan = signNow.newDocument(); // any existing document
        jdbc.update("""
                INSERT INTO agreements (business_id, lead_id, signnow_document_id, status, student_name, student_email,
                    certificate_name, course_name, course_slug, start_date, tuition, deposit, balance_due_date, webhook_token, created_at)
                VALUES (?, ?, ?, 'DRAFT', 'A', 'a@b.co', 'A', 'Brows', ?, '2027-01-15', 399, 399, '2027-01-01', ?, ?::timestamptz)
                """, b, lead, orphan, FakeCatalog.BROWS, "stale-" + b, "2026-12-01T19:00:00Z");
        assertThatThrownBy(() -> service.create(b, lead, form(), "anna"))
                .satisfies(e -> assertThat(code(e)).isEqualTo("BUSY"));

        service.pollOpen();

        assertThat(service.list(b, lead)).isEmpty();
        assertThat(signNow.deleted).contains(orphan);
    }

    @Test
    @DisplayName("queued test agreement: old template removed, locked document and link, no lead or invite records; clean-up")
    void trial() {
        String legacy = signNow.newDocument();
        jdbc.update("UPDATE signnow_connection SET agreement_template_id = ?, agreement_template_version = 'old' "
                + "WHERE business_id = ?", legacy, b);
        jdbc.update("INSERT INTO signnow_trial (business_id, command) VALUES (?, 'CREATE')", b);
        trials.runQueued();

        AgreementTrialService.Trial trial = trials.get(b);
        assertThat(trial.command()).isNull();
        assertThat(trial.signingLink()).startsWith("https://signnow.test/s/");
        assertThat(trial.report()).contains("\"fieldsFilledAndLocked\":true", "\"webhookSubscriptions\":2", "\"status\":\"SENT\"");
        assertThat(trial.report()).contains("\"course\":\"Brows Basic Course (Shading, Ombre)\"", "\"promoConsent\":\"unknown\"");
        assertThat(signNow.deleted).contains(legacy);
        assertThat(connections.findById(b).orElseThrow().getAgreementTemplateId()).isNull();
        assertThat(trial.hasPdf()).isTrue();
        assertThat(invites()).isZero();
        assertThat(count("SELECT count(*) FROM agreements WHERE true")).isZero();
        assertThat(events()).isEmpty();
        assertThatThrownBy(() -> trials.create(b, null)).satisfies(e -> assertThat(code(e)).isEqualTo("TRIAL_EXISTS"));

        var row = jdbc.queryForMap("SELECT webhook_token, webhook_secret_encrypted FROM signnow_trial WHERE business_id = ?", b);
        String token = (String) row.get("webhook_token");
        byte[] body = "{\"meta\":{\"event\":\"document.open\"}}".getBytes(StandardCharsets.UTF_8);
        assertThat(signNow.subscriptions).allSatisfy(s -> assertThat(s).contains(token));
        assertThat(trials.webhook("trial-unknown", body, "x")).isFalse();
        assertThat(trials.webhook(token, body, "x")).isFalse();
        assertThat(trials.webhook(token, body, SignNowWebhookSignature.sign(
                cipher.decrypt((String) row.get("webhook_secret_encrypted")), body))).isTrue();
        signNow.view(trial.documentId(), "guest@example.com");
        jdbc.update("UPDATE signnow_trial SET command = 'CHECK' WHERE business_id = ?", b);
        trials.runQueued();
        assertThat(trials.get(b).report()).contains("\"status\":\"VIEWED\"", "document_viewed (not owner)",
                "document.open (bad signature), document.open (signature ok)").doesNotContain("guest@");

        jdbc.update("UPDATE signnow_trial SET command = 'CLEANUP' WHERE business_id = ?", b);
        trials.runQueued();

        assertThat(trials.get(b)).isNull();
        assertThat(signNow.deleted).contains(trial.documentId());
    }
}
