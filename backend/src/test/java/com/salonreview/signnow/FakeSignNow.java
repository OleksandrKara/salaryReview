package com.salonreview.signnow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** An in-memory SignNow behind the client's transport. No network. */
class FakeSignNow implements SignNowClient.Transport {

    final ObjectMapper json = new ObjectMapper();
    final Map<String, ObjectNode> documents = new LinkedHashMap<>();
    final Map<String, ArrayNode> histories = new LinkedHashMap<>();
    final List<SignNowClient.Request> sent = new ArrayList<>();
    final List<String> deleted = new ArrayList<>();
    final List<String> subscriptions = new ArrayList<>();
    /** Simulates SignNow ignoring the lock flag. */
    boolean dropLock;
    /** Simulates SignNow ignoring the required flag of the refund checkbox. */
    boolean dropRequired;
    /** Values SignNow reports for the checkboxes, per field name. */
    final Map<String, String> checkboxValues = new LinkedHashMap<>();
    boolean failValues;
    byte[] lastUpload;
    boolean failLink;
    boolean failDownload;
    private int ids;
    private int tokens;

    @Override
    public SignNowClient.Response send(SignNowClient.Request r) throws Exception {
        sent.add(r);
        String path = r.url().replaceFirst("https://[^/]+", "");
        String m = r.method();
        if (path.equals("/oauth2/token")) {
            tokens++;
            return ok("{\"access_token\":\"access-" + tokens + "\",\"refresh_token\":\"refresh-" + tokens + "\"}");
        }
        if (m.equals("POST") && path.equals("/document")) {
            lastUpload = r.binary();
            return ok("{\"id\":\"" + newDocument() + "\"}");
        }
        if (path.matches("/v2/documents/[^/]+/fields")) {
            if (failValues) return new SignNowClient.Response(500, "{}");
            ObjectNode answer = json.createObjectNode();
            ArrayNode data = answer.putArray("data");
            checkboxValues.forEach((name, value) -> data.addObject().put("name", name).put("type", "checkbox")
                    .put("value", value));
            return ok(answer.toString());
        }
        if (m.equals("POST") && path.equals("/link")) {
            if (failLink) return new SignNowClient.Response(500, "{\"message\":\"link down\"}");
            String id = json.readTree(r.body()).path("document_id").asText();
            return ok("{\"url\":\"https://signnow.test/u/" + id + "\",\"url_no_signup\":\"https://signnow.test/s/" + id + "\"}");
        }
        if (m.equals("POST") && path.equals("/v2/event-subscriptions")) {
            subscriptions.add(r.body());
            return new SignNowClient.Response(201, "{\"data\":{\"id\":\"sub-" + subscriptions.size() + "\"}}");
        }
        if (m.equals("DELETE") && path.startsWith("/v2/event-subscriptions/")) return new SignNowClient.Response(204, "");
        String[] parts = path.split("\\?")[0].split("/");
        if (parts.length >= 3 && parts[1].equals("document")) {
            ObjectNode doc = documents.get(parts[2]);
            if (doc == null) return new SignNowClient.Response(404, "{\"errors\":[{\"message\":\"not found\"}]}");
            if (parts.length == 3 && m.equals("GET")) return ok(doc.toString());
            if (parts.length == 3 && m.equals("DELETE")) {
                documents.remove(parts[2]);
                deleted.add(parts[2]);
                return ok("{\"status\":\"success\"}");
            }
            if (parts.length == 3 && m.equals("PUT")) {
                ArrayNode fields = doc.putArray("fields");
                for (JsonNode f : json.readTree(r.body()).path("fields")) {
                    ObjectNode attributes = ((ObjectNode) f).deepCopy();
                    if (dropLock) attributes.remove("lock_to_sign_prefill");
                    if (dropRequired && f.path("name").asText().equals("refund_ack")) attributes.put("required", false);
                    fields.addObject().put("role", f.path("role").asText()).set("json_attributes", attributes);
                }
                return ok("{\"id\":\"" + parts[2] + "\"}");
            }
            if (parts[3].equals("historyfull")) return ok(histories.get(parts[2]).toString());
            if (parts[3].equals("download")) {
                if (failDownload) return new SignNowClient.Response(500, "{}");
                return new SignNowClient.Response(200, "%PDF-signed " + parts[2],
                        ("%PDF-signed " + parts[2]).getBytes(StandardCharsets.UTF_8));
            }
        }
        return new SignNowClient.Response(404, "{}");
    }

    String newDocument() {
        String id = "doc" + (++ids);
        ObjectNode doc = json.createObjectNode().put("id", id);
        doc.putArray("fields");
        doc.putArray("signatures");
        doc.putArray("field_invites");
        documents.put(id, doc);
        histories.put(id, json.createArrayNode());
        return id;
    }

    void view(String id, String email) {
        histories.get(id).addObject().put("event", "document_viewed").put("email", email);
    }

    void sign(String id, long epochSeconds) {
        ((ArrayNode) documents.get(id).get("signatures")).addObject().put("created", String.valueOf(epochSeconds));
    }

    void decline(String id) {
        ((ArrayNode) documents.get(id).get("field_invites")).addObject().put("status", "declined");
    }

    long count(String method, String pathPart) {
        return sent.stream().filter(r -> r.method().equals(method) && r.url().contains(pathPart)).count();
    }

    private static SignNowClient.Response ok(String body) {
        return new SignNowClient.Response(200, body);
    }
}
