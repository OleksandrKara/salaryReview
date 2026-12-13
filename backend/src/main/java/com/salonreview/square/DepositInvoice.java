package com.salonreview.square;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDate;

/** One Square invoice reduced to what the deposit screens and reminders need. */
public record DepositInvoice(String id, int version, String orderId, String number, String status, String createdAt,
                             String publicUrl, LocalDate dueDate, long amountCents, long paidCents, String customerId,
                             String recipientEmail, String recipientName) {

    public static DepositInvoice from(JsonNode n) {
        JsonNode pr = n.path("payment_requests").path(0);
        String due = pr.path("due_date").asText(null);
        JsonNode who = n.path("primary_recipient");
        String name = ((who.path("given_name").asText("") + " " + who.path("family_name").asText("")).trim());
        return new DepositInvoice(n.path("id").asText(null), n.path("version").asInt(0), n.path("order_id").asText(null),
                n.path("invoice_number").asText(null), n.path("status").asText(null), n.path("created_at").asText(null),
                n.path("public_url").asText(null), due == null ? null : LocalDate.parse(due),
                amount(pr.path("computed_amount_money")), amount(pr.path("total_completed_amount_money")),
                who.path("customer_id").asText(null), who.path("email_address").asText(null), name.isEmpty() ? null : name);
    }

    private static long amount(JsonNode money) {
        return money.path("amount").asLong(0);
    }

    /** Waiting for the client: sent and not paid, not cancelled. */
    public boolean unpaid() {
        return "UNPAID".equals(status) || "PARTIALLY_PAID".equals(status) || "SCHEDULED".equals(status);
    }
}
