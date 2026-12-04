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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The SignNow side of an agreement, shared by real agreements and the test one: the upload of the
 * agreement's own PDF, its filled and locked fields, the signing link, event subscriptions and
 * clean-up. Nothing here sends anything to anybody: the student only gets what staff copy and send.
 */
@Service
public class AgreementDocuments {

    private static final Logger log = LoggerFactory.getLogger(AgreementDocuments.class);
    static final List<String> EVENTS = List.of("document.open", "document.complete");

    private final SignNowConnectionRepository connections;
    private final SignNowConnectionService connectionService;
    private final SignNowClient client;
    private final TransactionTemplate tx;
    private final String publicBaseUrl;

    public AgreementDocuments(SignNowConnectionRepository connections, SignNowConnectionService connectionService,
                              SignNowClient client, PlatformTransactionManager transactionManager,
                              @Value("${app.public-base-url:}") String publicBaseUrl) {
        this.connections = connections;
        this.connectionService = connectionService;
        this.client = client;
        this.tx = new TransactionTemplate(transactionManager);
        this.publicBaseUrl = publicBaseUrl.replaceAll("/+$", "");
    }

    public boolean connected(Long businessId) {
        return connections.findById(businessId).map(c -> c.getRefreshTokenEncrypted() != null).orElse(false);
    }

    public void requireConnected(Long businessId) {
        if (!connected(businessId)) {
            throw new AgreementException(HttpStatus.CONFLICT, "NOT_CONNECTED", "SignNow is not connected");
        }
    }

    public SignNowConnectionService.Session session(Long businessId) {
        requireConnected(businessId);
        return connectionService.session(businessId);
    }

    /** Deletes the fixed template used before every agreement got its own PDF, so nobody sends the
     * old wording by hand. */
    void removeLegacyTemplate(SignNowConnectionService.Session s, Long businessId) {
        SignNowConnection c = connections.findById(businessId).orElse(null);
        if (c == null || c.getAgreementTemplateId() == null) return;
        try {
            client.delete(s.environment(), s.accessToken(), c.getAgreementTemplateId());
        } catch (SignNowException e) {
            log.warn("Old SignNow template could not be deleted: {}", e.getMessage());
            return;
        }
        tx.executeWithoutResult(status -> {
            SignNowConnection locked = connections.findForUpdate(businessId).orElseThrow();
            locked.setAgreementTemplateId(null);
            locked.setAgreementTemplateVersion(null);
            locked.setAgreementTemplateCreatedAt(null);
            connections.save(locked);
        });
    }

    /**
     * Uploads the agreement's PDF as a new document, places its fields, writes the values into locked
     * ones, checks with SignNow that every value is there and locked, and creates the signing link.
     * A half-made document is deleted again.
     *
     * @param onDocument called with the document id as soon as it exists, to record it
     */
    public Created createDocument(SignNowConnectionService.Session s, AgreementPdf.Rendered rendered,
                                  String documentName, Map<String, String> values, String signerName,
                                  Consumer<String> onDocument) {
        String documentId = client.uploadDocument(s.environment(), s.accessToken(), documentName + ".pdf",
                rendered.pdf());
        try {
            onDocument.accept(documentId);
            List<Map<String, Object>> fields = new ArrayList<>();
            for (AgreementPdf.Field field : rendered.fields()) {
                String value = field.fromCrm() ? values.get(field.name()) : null;
                if (field.fromCrm() && (value == null || value.isBlank())) {
                    throw new IllegalStateException("No value for agreement field " + field.name());
                }
                fields.add(field.toSignNow(value));
            }
            client.putFields(s.environment(), s.accessToken(), documentId, fields);
            verify(client.document(s.environment(), s.accessToken(), documentId), rendered.fields(), values);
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

    /** A link must never go out for a contract with a missing or editable value, or without the
     * required acknowledgement of the refund section. */
    private void verify(JsonNode document, List<AgreementPdf.Field> expected, Map<String, String> values) {
        List<String> wrong = new ArrayList<>();
        for (AgreementPdf.Field field : expected) {
            JsonNode found = field(document, field.name());
            if (found == null) {
                wrong.add(field.name() + " is missing");
                continue;
            }
            JsonNode attributes = found.path("json_attributes");
            if (field.fromCrm()) {
                if (!values.get(field.name()).equals(attributes.path("prefilled_text").asText())) {
                    wrong.add(field.name() + " is not filled");
                } else if (!truthy(attributes.path("lock_to_sign_prefill"))) {
                    wrong.add(field.name() + " is not locked");
                }
            } else if (field.checkbox()) {
                JsonNode required = attributes.has("required") ? attributes.path("required") : found.path("required");
                if (truthy(required) != field.required()) {
                    wrong.add(field.name() + (field.required() ? " is not required" : " must be optional"));
                }
            }
        }
        if (!wrong.isEmpty()) {
            throw new AgreementException(HttpStatus.BAD_GATEWAY, "SIGNNOW",
                    "SignNow did not fill the agreement correctly: " + String.join(", ", wrong));
        }
    }

    static JsonNode field(JsonNode document, String name) {
        for (JsonNode candidate : document.path("fields")) {
            if (name.equals(candidate.path("json_attributes").path("name").asText())) return candidate;
        }
        return null;
    }

    private static boolean truthy(JsonNode value) {
        return value.asBoolean(false) || "1".equals(value.asText()) || "true".equals(value.asText());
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
