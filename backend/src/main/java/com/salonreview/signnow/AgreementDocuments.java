package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.repo.SignNowConnectionRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The SignNow side of an agreement, shared by real agreements and the test one: the template, a
 * filled and locked copy with its signing link, event subscriptions and clean-up. Nothing here
 * sends anything to anybody: the student only gets what staff copy and send.
 */
@Service
public class AgreementDocuments {

    private static final Logger log = LoggerFactory.getLogger(AgreementDocuments.class);
    static final String TEMPLATE_NAME = "Enrollment Agreement (CRM)";
    static final List<String> EVENTS = List.of("document.open", "document.complete");

    private final SignNowConnectionRepository connections;
    private final SignNowConnectionService connectionService;
    private final SignNowClient client;
    private final AgreementPdf pdf;
    private final TransactionTemplate tx;
    private final String publicBaseUrl;

    public AgreementDocuments(SignNowConnectionRepository connections, SignNowConnectionService connectionService,
                              SignNowClient client, AgreementPdf pdf, PlatformTransactionManager transactionManager,
                              @Value("${app.public-base-url:}") String publicBaseUrl) {
        this.connections = connections;
        this.connectionService = connectionService;
        this.client = client;
        this.pdf = pdf;
        this.tx = new TransactionTemplate(transactionManager);
        this.publicBaseUrl = publicBaseUrl.replaceAll("/+$", "");
    }

    public boolean connected(Long businessId) {
        return connections.findById(businessId).map(c -> c.getRefreshTokenEncrypted() != null).orElse(false);
    }

    /** Whether the stored template was built from the current text and layout. */
    public boolean templateCurrent(SignNowConnection c) {
        return c.getAgreementTemplateId() != null && pdf.version().equals(c.getAgreementTemplateVersion());
    }

    public SignNowConnectionService.Session session(Long businessId) {
        if (!connected(businessId)) {
            throw new AgreementException(HttpStatus.CONFLICT, "NOT_CONNECTED", "SignNow is not connected");
        }
        return connectionService.session(businessId);
    }

    /** The template id, or the reason there is none to copy. */
    public String requireTemplate(Long businessId) {
        SignNowConnection c = connections.findById(businessId).orElse(null);
        if (c == null || c.getRefreshTokenEncrypted() == null) {
            throw new AgreementException(HttpStatus.CONFLICT, "NOT_CONNECTED", "SignNow is not connected");
        }
        if (c.getAgreementTemplateId() == null) {
            throw new AgreementException(HttpStatus.CONFLICT, "NO_TEMPLATE",
                    "The agreement template has not been created yet");
        }
        if (!templateCurrent(c)) {
            throw new AgreementException(HttpStatus.CONFLICT, "TEMPLATE_OUTDATED",
                    "The agreement text has changed: update the template in the SignNow settings");
        }
        return c.getAgreementTemplateId();
    }

    /** Uploads the current agreement PDF, places its fields, turns it into a template and stores the
     * template id. The previous template is removed; documents already made from it are unaffected. */
    public SignNowConnection createTemplate(Long businessId) {
        SignNowConnectionService.Session s = session(businessId);
        AgreementPdf.Rendered rendered = pdf.render();
        String source = client.uploadDocument(s.environment(), s.accessToken(), TEMPLATE_NAME + ".pdf", rendered.pdf());
        String templateId;
        try {
            client.putFields(s.environment(), s.accessToken(), source,
                    rendered.fields().stream().map(f -> f.toSignNow(null)).toList());
            templateId = client.createTemplate(s.environment(), s.accessToken(), source, TEMPLATE_NAME);
        } finally {
            deleteQuietly(s, source);
        }
        String[] previous = new String[1];
        SignNowConnection saved = tx.execute(status -> {
            SignNowConnection c = connections.findForUpdate(businessId).orElseThrow();
            previous[0] = c.getAgreementTemplateId();
            c.setAgreementTemplateId(templateId);
            c.setAgreementTemplateVersion(pdf.version());
            c.setAgreementTemplateCreatedAt(Instant.now());
            return connections.save(c);
        });
        if (previous[0] != null) deleteQuietly(s, previous[0]);
        return saved;
    }

    /**
     * Copies the template, writes the values into locked fields, checks with SignNow that every value
     * is there and locked, and creates the signing link. A half-made document is deleted again.
     *
     * @param onDocument called with the document id as soon as it exists, to record it
     */
    public Created createDocument(SignNowConnectionService.Session s, String templateId, String documentName,
                                  Map<String, String> values, String signerName, Consumer<String> onDocument) {
        String documentId = client.copyTemplate(s.environment(), s.accessToken(), templateId, documentName);
        try {
            onDocument.accept(documentId);
            List<Map<String, Object>> fields = new ArrayList<>();
            for (AgreementPdf.Field field : pdf.render().fields()) {
                String value = field.fromCrm() ? values.get(field.name()) : null;
                if (field.fromCrm() && (value == null || value.isBlank())) {
                    throw new IllegalStateException("No value for agreement field " + field.name());
                }
                fields.add(field.toSignNow(value));
            }
            client.putFields(s.environment(), s.accessToken(), documentId, fields);
            verify(client.document(s.environment(), s.accessToken(), documentId), values);
            String[] name = signerName.trim().split("\\s+", 2);
            String link = client.signingLink(s.environment(), s.accessToken(), documentId, name[0],
                    name.length > 1 ? name[1] : null);
            return new Created(documentId, link);
        } catch (RuntimeException e) {
            deleteQuietly(s, documentId);
            throw e;
        }
    }

    public record Created(String documentId, String link) {
    }

    /** A link must never go out for a contract with a missing or editable value. */
    private void verify(JsonNode document, Map<String, String> values) {
        List<String> wrong = new ArrayList<>();
        for (AgreementPdf.Field field : pdf.render().fields()) {
            JsonNode found = null;
            for (JsonNode candidate : document.path("fields")) {
                if (field.name().equals(candidate.path("json_attributes").path("name").asText())) found = candidate;
            }
            if (found == null) {
                wrong.add(field.name() + " is missing");
            } else if (field.fromCrm()) {
                JsonNode attributes = found.path("json_attributes");
                JsonNode lock = attributes.path("lock_to_sign_prefill");
                if (!values.get(field.name()).equals(attributes.path("prefilled_text").asText())) {
                    wrong.add(field.name() + " is not filled");
                } else if (!(lock.asBoolean(false) || "1".equals(lock.asText()) || "true".equals(lock.asText()))) {
                    wrong.add(field.name() + " is not locked");
                }
            }
        }
        if (!wrong.isEmpty()) {
            throw new AgreementException(HttpStatus.BAD_GATEWAY, "SIGNNOW",
                    "SignNow did not fill the agreement correctly: " + String.join(", ", wrong));
        }
    }

    /** Subscribes to open and complete events. Optional: the five minute poll works without it.
     * Returns the subscription ids (comma separated), or {@code null}. */
    public String subscribe(SignNowConnectionService.Session s, String documentId, String webhookToken,
                            String secret) {
        if (!publicBaseUrl.startsWith("https://") || publicBaseUrl.contains("localhost")) return null;
        String callback = publicBaseUrl + "/api/public/webhooks/signnow/" + webhookToken;
        List<String> ids = new ArrayList<>();
        for (String event : EVENTS) {
            try {
                String id = client.subscribe(s.environment(), s.accessToken(), documentId, event, callback, secret);
                if (id != null) ids.add(id);
            } catch (SignNowException e) {
                log.info("SignNow {} subscription not created: {}", event, e.getMessage());
            }
        }
        return ids.isEmpty() ? null : String.join(",", ids);
    }

    public void unsubscribeQuietly(SignNowConnectionService.Session s, String subscriptionIds) {
        if (subscriptionIds == null) return;
        for (String id : subscriptionIds.split(",")) {
            try {
                client.unsubscribe(s.environment(), s.accessToken(), id);
            } catch (SignNowException e) {
                log.info("SignNow subscription not removed: {}", e.getMessage());
            }
        }
    }

    void deleteQuietly(SignNowConnectionService.Session s, String documentId) {
        try {
            client.delete(s.environment(), s.accessToken(), documentId);
        } catch (SignNowException e) {
            log.warn("SignNow document {} could not be deleted: {}", documentId, e.getMessage());
        }
    }
}
