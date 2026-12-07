package com.salonreview.stripe;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Enough of Stripe's invoicing to follow an invoice from draft to paid or void. */
class FakeStripe implements AutoCloseable {

    static class Invoice {
        String id;
        String status = "draft";
        long total;
        long paidAt;
        int sends;
        final Map<String, String> form;

        Invoice(String id, Map<String, String> form) {
            this.id = id;
            this.form = form;
        }

        String json() {
            return "{\"id\":\"" + id + "\",\"status\":\"" + status + "\",\"total\":" + total
                    + ",\"hosted_invoice_url\":\"https://invoice.stripe.test/" + id + "\",\"status_transitions\":{\"paid_at\":"
                    + (paidAt == 0 ? "null" : paidAt) + "}}";
        }
    }

    final Map<String, Invoice> invoices = new LinkedHashMap<>();
    final List<Map<String, String>> items = new ArrayList<>();
    final List<String> writes = new ArrayList<>();
    final List<String> products = new ArrayList<>();
    int customers;
    /** A path that answers 400 with this message. */
    String failPath;
    String failMessage = "no";
    private final HttpServer server;

    FakeStripe() {
        try {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        server.createContext("/", exchange -> {
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            Map<String, String> form = parse(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int status = 200;
            String body;
            synchronized (this) {
                if (!"GET".equals(method)) writes.add(method + " " + path);
                if (path.equals(failPath)) {
                    status = 400;
                    body = "{\"error\":{\"message\":\"" + failMessage + "\"}}";
                } else {
                    body = answer(method, path, form);
                    if (body == null) {
                        status = 404;
                        body = "{\"error\":{\"message\":\"not found\"}}";
                    }
                }
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
    }

    private String answer(String method, String path, Map<String, String> form) {
        if (path.equals("/v1/customers")) {
            if ("GET".equals(method)) return "{\"data\":[]}";
            return "{\"id\":\"cus_" + ++customers + "\"}";
        }
        if (path.startsWith("/v1/products/")) {
            return products.contains(path.substring(13)) ? "{\"id\":\"" + path.substring(13) + "\"}" : null;
        }
        if (path.equals("/v1/products")) {
            products.add(form.get("id"));
            return "{\"id\":\"" + form.get("id") + "\"}";
        }
        if (path.equals("/v1/invoices")) {
            Invoice invoice = new Invoice("in_" + (invoices.size() + 1), form);
            invoices.put(invoice.id, invoice);
            return invoice.json();
        }
        if (path.equals("/v1/invoiceitems")) {
            items.add(form);
            invoices.get(form.get("invoice")).total += Long.parseLong(
                    form.getOrDefault("amount", form.get("price_data[unit_amount]")));
            return "{\"id\":\"ii_" + items.size() + "\"}";
        }
        String[] parts = path.split("/");
        if (parts.length >= 4 && parts[2].equals("invoices")) {
            Invoice invoice = invoices.get(parts[3]);
            if (invoice == null) return null;
            if ("DELETE".equals(method)) {
                invoices.remove(parts[3]);
                return "{\"deleted\":true}";
            }
            if (parts.length == 5) {
                switch (parts[4]) {
                    case "finalize" -> invoice.status = "open";
                    case "void" -> {
                        if (!"open".equals(invoice.status)) return null;
                        invoice.status = "void";
                    }
                    case "send" -> invoice.sends++;
                    default -> {
                        return null;
                    }
                }
            }
            return invoice.json();
        }
        return null;
    }

    private static Map<String, String> parse(String body) {
        Map<String, String> out = new LinkedHashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    String url() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
