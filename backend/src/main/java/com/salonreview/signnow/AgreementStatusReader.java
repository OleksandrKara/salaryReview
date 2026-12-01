package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.Locale;

/** Reads where a document stands from {@code GET /document/{id}} and its history. */
final class AgreementStatusReader {

    record State(String status, Instant signedAt) {
    }

    /**
     * @param ownerEmail the connected SignNow account: its own views (us looking at the document)
     *                   do not count as the student opening it
     */
    static State read(JsonNode document, JsonNode history, String ownerEmail) {
        for (JsonNode invite : document.path("field_invites")) {
            String status = invite.path("status").asText("").toLowerCase(Locale.ROOT);
            if ("declined".equals(status) || invite.path("is_full_declined").asBoolean(false)
                    || invite.path("declined").size() > 0) {
                return new State("DECLINED", null);
            }
        }
        JsonNode signatures = document.path("signatures");
        if (signatures.size() > 0) {
            long seconds = signatures.get(0).path("created").asLong(0);
            return new State("SIGNED", seconds > 0 ? Instant.ofEpochSecond(seconds) : null);
        }
        for (JsonNode invite : document.path("field_invites")) {
            if ("expired".equalsIgnoreCase(invite.path("status").asText())) return new State("EXPIRED", null);
        }
        for (JsonNode event : history) {
            String name = event.path("event").asText("").toLowerCase(Locale.ROOT);
            String email = event.path("email").asText("");
            boolean opened = name.contains("viewed") || name.contains("opened") || name.startsWith("open_")
                    || name.startsWith("view_");
            if (opened && (ownerEmail == null || !ownerEmail.equalsIgnoreCase(email))) {
                return new State("VIEWED", null);
            }
        }
        return new State("SENT", null);
    }

    private AgreementStatusReader() {
    }
}
