package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Set;

/**
 * Reads the two checkboxes of a document from {@code GET /v2/documents/{id}/fields} and
 * {@code GET /document/{id}}. SignNow does not document what a checkbox value looks like, so the
 * required one is the yardstick: on a signed document it is certainly ticked, and the optional one
 * is only judged when the required one reads as ticked.
 */
final class AgreementCheckboxes {

    private static final Set<String> NO = Set.of("", "0", "false", "off", "no", "unchecked", "null");

    /** {@code promoConsent} is {@code null} when it cannot be told; {@code raw} is what SignNow said. */
    record Reading(Boolean promoConsent, String raw) {
    }

    static Reading read(JsonNode document, JsonNode values) {
        ArrayNode raw = new ObjectMapper().createArrayNode();
        JsonNode refund = value(values, AgreementPdf.REFUND_ACK);
        JsonNode promo = value(values, AgreementPdf.PROMO_CONSENT);
        for (String name : new String[]{AgreementPdf.REFUND_ACK, AgreementPdf.PROMO_CONSENT}) {
            ObjectNode entry = raw.addObject().put("name", name);
            JsonNode found = value(values, name);
            if (found != null) entry.set("value", found.get("value"));
            JsonNode field = AgreementDocuments.field(document, name);
            if (field != null) entry.put("filled", field.hasNonNull("element_id"));
        }
        Boolean consent = ticked(refund) && promo != null ? ticked(promo) : null;
        return new Reading(consent, raw.toString());
    }

    private static JsonNode value(JsonNode values, String name) {
        for (JsonNode field : values.path("data")) {
            if (name.equals(field.path("name").asText())) return field;
        }
        return null;
    }

    private static boolean ticked(JsonNode field) {
        if (field == null || !field.hasNonNull("value")) return false;
        return !NO.contains(field.get("value").asText().trim().toLowerCase(Locale.ROOT));
    }

    private AgreementCheckboxes() {
    }
}
