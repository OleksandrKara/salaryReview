package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.SignNowConnectionRepository;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A test agreement on a fictional student: the real PDF with Schedule A, upload, fill, lock, link and
 * webhook path,
 * without any lead, event or invite record. The owner opens the link to check the result and then
 * deletes it, which also deletes the document in SignNow.
 */
@Service
public class AgreementTrialService {

    public record Trial(String command, String documentId, String signingLink, String report, boolean hasPdf,
                        Instant updatedAt) {
    }

    private final JdbcTemplate jdbc;
    private final AgreementDocuments documents;
    private final AgreementService agreements;
    private final SignNowClient client;
    private final SeoCredentialCipher cipher;
    private final SignNowConnectionRepository connections;
    private final AgreementCourseCatalog catalog;
    private final AgreementPdf agreementPdf;
    private final ObjectMapper json = new ObjectMapper();

    public AgreementTrialService(JdbcTemplate jdbc, AgreementDocuments documents, AgreementService agreements,
                                 SignNowClient client, SeoCredentialCipher cipher,
                                 SignNowConnectionRepository connections, AgreementCourseCatalog catalog,
                                 AgreementPdf agreementPdf) {
        this.jdbc = jdbc;
        this.documents = documents;
        this.agreements = agreements;
        this.client = client;
        this.cipher = cipher;
        this.connections = connections;
        this.catalog = catalog;
        this.agreementPdf = agreementPdf;
    }

    public Trial get(long businessId) {
        return jdbc.query("SELECT command, document_id, signing_link, report, pdf IS NOT NULL, updated_at "
                + "FROM signnow_trial WHERE business_id = ?", rs -> rs.next()
                ? new Trial(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getBoolean(5),
                rs.getTimestamp(6).toInstant()) : null, businessId);
    }

    /** The unsigned test PDF as SignNow renders it, to check the field positions. */
    public byte[] pdf(long businessId) {
        return jdbc.query("SELECT pdf FROM signnow_trial WHERE business_id = ?",
                rs -> rs.next() ? rs.getBytes(1) : null, businessId);
    }

    /** @param courseSlug the course for Schedule A, or {@code null} for the first one of the list */
    public Trial create(long businessId, String courseSlug) {
        Trial existing = get(businessId);
        if (existing != null && existing.documentId() != null) {
            throw new AgreementException(HttpStatus.CONFLICT, "TRIAL_EXISTS", "Delete the current test agreement first");
        }
        documents.requireConnected(businessId);
        String slug = courseSlug == null || courseSlug.isBlank()
                ? catalog.catalog().courses().get(0).slug() : courseSlug;
        AgreementService.Draft draft = agreements.draft(new AgreementService.Form("Test Student",
                "test.student@example.com", null, slug, agreements.today().plusDays(45), null, null, null));
        Map<String, String> values = draft.documentValues();
        AgreementPdf.Rendered rendered = agreementPdf.render(values, draft.course());
        SignNowConnectionService.Session s = documents.session(businessId);
        documents.removeLegacyTemplate(s, businessId);
        AgreementDocuments.Created created;
        try {
            created = documents.createDocument(s, rendered, "TEST agreement - delete me", values,
                    draft.terms().studentName(), documentId -> save(businessId, documentId));
        } catch (RuntimeException e) {
            // The half-made document is already deleted: forget it so a new test can start.
            jdbc.update("UPDATE signnow_trial SET document_id = NULL WHERE business_id = ?", businessId);
            throw e;
        }
        String token = "trial-" + businessId + "-" + java.util.UUID.randomUUID().toString().replace("-", "");
        String secret = java.util.UUID.randomUUID().toString();
        jdbc.update("UPDATE signnow_trial SET signing_link = ?, webhook_token = ?, webhook_secret_encrypted = ? "
                + "WHERE business_id = ?", created.link(), token, cipher.encrypt(secret), businessId);
        String subscriptions = documents.subscribe(s, created.documentId(), token, secret);
        jdbc.update("UPDATE signnow_trial SET subscription_ids = ? WHERE business_id = ?", subscriptions, businessId);
        read(s, businessId, created.documentId(), subscriptions);
        return get(businessId);
    }

    /** Reads the test document again, e.g. after its link was opened. */
    public Trial check(long businessId) {
        Trial trial = get(businessId);
        if (trial == null || trial.documentId() == null) {
            throw new AgreementException(HttpStatus.NOT_FOUND, "NOT_FOUND", "There is no test agreement");
        }
        read(documents.session(businessId), businessId, trial.documentId(), jdbc.queryForObject(
                "SELECT subscription_ids FROM signnow_trial WHERE business_id = ?", String.class, businessId));
        return get(businessId);
    }

    /** A webhook delivery for the test document: records whether its signature verified. */
    public boolean webhook(String token, byte[] body, String signature) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT business_id, webhook_secret_encrypted "
                + "FROM signnow_trial WHERE webhook_token = ?", token);
        if (rows.isEmpty()) return false;
        boolean verified = signature != null && SignNowWebhookSignature.matches(
                cipher.decrypt((String) rows.get(0).get("webhook_secret_encrypted")), body, signature);
        String event;
        try {
            event = json.readTree(body).path("meta").path("event").asText("");
        } catch (java.io.IOException e) {
            event = "";
        }
        event = event.matches("[a-z._]{1,40}") ? event : "unknown";
        jdbc.update("UPDATE signnow_trial SET webhook_events = right(concat_ws(', ', webhook_events, ?::text), 600) "
                + "WHERE business_id = ?", event + (verified ? " (signature ok)" : " (bad signature)"),
                rows.get(0).get("business_id"));
        return verified;
    }

    private void read(SignNowConnectionService.Session s, long businessId, String documentId, String subscriptions) {
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("fieldsFilledAndLocked", true);
        report.put("webhookSubscriptions", subscriptions == null ? 0 : subscriptions.split(",").length);
        byte[] pdf = null;
        try {
            JsonNode document = client.document(s.environment(), s.accessToken(), documentId);
            JsonNode history = client.history(s.environment(), s.accessToken(), documentId);
            String owner = connections.findById(businessId).map(SignNowConnection::getAccountEmail).orElse(null);
            report.put("status", AgreementStatusReader.read(document, history, owner).status());
            JsonNode course = AgreementDocuments.field(document, "course_name");
            if (course != null) report.put("course", course.path("json_attributes").path("prefilled_text").asText());
            List<String> events = new ArrayList<>();
            history.forEach(e -> events.add(e.path("event").asText()
                    + (owner != null && owner.equalsIgnoreCase(e.path("email").asText()) ? "" : " (not owner)")));
            report.put("historyEvents", events);
            pdf = client.downloadSigned(s.environment(), s.accessToken(), documentId);
            report.put("pdfBytes", pdf.length);
            AgreementCheckboxes.Reading checkboxes = AgreementCheckboxes.read(document,
                    client.fieldValues(s.environment(), s.accessToken(), documentId));
            report.put("promoConsent", checkboxes.promoConsent() == null ? "unknown" : checkboxes.promoConsent());
            report.put("checkboxes", json.readTree(checkboxes.raw()));
        } catch (SignNowException e) {
            report.put("readError", e.getMessage());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
        String events = jdbc.queryForObject("SELECT webhook_events FROM signnow_trial WHERE business_id = ?",
                String.class, businessId);
        if (events != null) report.put("webhookDeliveries", events);
        jdbc.update("UPDATE signnow_trial SET report = ?, pdf = ?, updated_at = now() WHERE business_id = ?",
                write(report), pdf, businessId);
    }

    public void cleanUp(long businessId) {
        Trial trial = get(businessId);
        if (trial == null) return;
        if (trial.documentId() != null) {
            SignNowConnectionService.Session s = documents.session(businessId);
            documents.unsubscribeQuietly(s, jdbc.queryForObject(
                    "SELECT subscription_ids FROM signnow_trial WHERE business_id = ?", String.class, businessId));
            client.delete(s.environment(), s.accessToken(), trial.documentId());
        }
        jdbc.update("DELETE FROM signnow_trial WHERE business_id = ?", businessId);
    }

    /** Runs a queued command and keeps its failure as the report. */
    public void runQueued() {
        for (Map<String, Object> row : jdbc.queryForList(
                "SELECT business_id, command FROM signnow_trial WHERE command IS NOT NULL")) {
            long businessId = ((Number) row.get("business_id")).longValue();
            String command = (String) row.get("command");
            jdbc.update("UPDATE signnow_trial SET command = NULL, updated_at = now() WHERE business_id = ?", businessId);
            try {
                if ("CLEANUP".equals(command)) {
                    cleanUp(businessId);
                } else if ("CHECK".equals(command)) {
                    check(businessId);
                } else {
                    create(businessId, null);
                }
            } catch (RuntimeException e) {
                jdbc.update("UPDATE signnow_trial SET report = ?, updated_at = now() WHERE business_id = ?",
                        write(Map.of("command", command, "error", String.valueOf(e.getMessage()))), businessId);
            }
        }
    }

    private void save(long businessId, String documentId) {
        jdbc.update("INSERT INTO signnow_trial (business_id, document_id) VALUES (?, ?) "
                + "ON CONFLICT (business_id) DO UPDATE SET document_id = excluded.document_id, signing_link = NULL, "
                + "report = NULL, pdf = NULL, webhook_events = NULL, updated_at = now()", businessId, documentId);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
