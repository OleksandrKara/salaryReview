package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A test agreement on a fictional student: the real template, fill, lock, link and webhook path,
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
    private final ObjectMapper json = new ObjectMapper();

    public AgreementTrialService(JdbcTemplate jdbc, AgreementDocuments documents, AgreementService agreements,
                                 SignNowClient client) {
        this.jdbc = jdbc;
        this.documents = documents;
        this.agreements = agreements;
        this.client = client;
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

    public Trial create(long businessId) {
        Trial existing = get(businessId);
        if (existing != null && existing.documentId() != null) {
            throw new AgreementException(HttpStatus.CONFLICT, "TRIAL_EXISTS", "Delete the current test agreement first");
        }
        String templateId = documents.requireTemplate(businessId);
        SignNowConnectionService.Session s = documents.session(businessId);
        AgreementService.Terms terms = agreements.terms(new AgreementService.Form("Test Student",
                "test.student@example.com", null, AgreementCourses.ALL.get(0).name(),
                agreements.today().plusDays(45), null, null, null));
        AgreementDocuments.Created created;
        try {
            created = documents.createDocument(s, templateId, "TEST agreement - delete me", terms.fieldValues(),
                    terms.studentName(), documentId -> save(businessId, documentId));
        } catch (RuntimeException e) {
            // The half-made document is already deleted: forget it so a new test can start.
            jdbc.update("UPDATE signnow_trial SET document_id = NULL WHERE business_id = ?", businessId);
            throw e;
        }
        String subscriptions = documents.subscribe(s, created.documentId(), "trial-" + businessId,
                "trial-" + java.util.UUID.randomUUID());
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("fieldsFilledAndLocked", true);
        report.put("webhookSubscriptions", subscriptions == null ? 0 : subscriptions.split(",").length);
        byte[] pdf = null;
        try {
            JsonNode document = client.document(s.environment(), s.accessToken(), created.documentId());
            JsonNode history = client.history(s.environment(), s.accessToken(), created.documentId());
            report.put("status", AgreementStatusReader.read(document, history, null).status().equals("SIGNED")
                    ? "SIGNED" : "NOT_SIGNED");
            List<String> events = new ArrayList<>();
            history.forEach(e -> events.add(e.path("event").asText()));
            report.put("historyEvents", events);
            pdf = client.downloadSigned(s.environment(), s.accessToken(), created.documentId());
            report.put("pdfBytes", pdf.length);
        } catch (SignNowException e) {
            report.put("readError", e.getMessage());
        }
        jdbc.update("UPDATE signnow_trial SET signing_link = ?, subscription_ids = ?, report = ?, pdf = ?, "
                + "updated_at = now() WHERE business_id = ?", created.link(), subscriptions, write(report), pdf,
                businessId);
        return get(businessId);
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
                } else {
                    if (!templateReady(businessId)) documents.createTemplate(businessId);
                    create(businessId);
                }
            } catch (RuntimeException e) {
                jdbc.update("UPDATE signnow_trial SET report = ?, updated_at = now() WHERE business_id = ?",
                        write(Map.of("command", command, "error", String.valueOf(e.getMessage()))), businessId);
            }
        }
    }

    private boolean templateReady(long businessId) {
        try {
            documents.requireTemplate(businessId);
            return true;
        } catch (AgreementException e) {
            if ("NOT_CONNECTED".equals(e.code())) throw e;
            return false;
        }
    }

    private void save(long businessId, String documentId) {
        jdbc.update("INSERT INTO signnow_trial (business_id, document_id) VALUES (?, ?) "
                + "ON CONFLICT (business_id) DO UPDATE SET document_id = excluded.document_id, signing_link = NULL, "
                + "report = NULL, pdf = NULL, updated_at = now()", businessId, documentId);
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
