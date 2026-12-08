package com.salonreview.stripe;

import com.salonreview.config.SeoCredentialCipher;
import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/** The history import against a fake Stripe that pages: matching, ambiguity, refunds, running twice. */
@SpringBootTest
@Transactional
class StripeHistoryServiceTest {

    private static final String LIVE_KEY = "rk_" + "live_" + "FakeKeyForTestsOnly5678";

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private HttpServer server;
    private final List<String> charges = new ArrayList<>();
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private StripeHistoryService history;
    private long b;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String query = String.valueOf(exchange.getRequestURI().getQuery());
            requests.add(exchange.getRequestMethod() + " " + path + "?" + query);
            String body = "{\"data\":[],\"has_more\":false}";
            if (path.equals("/v1/charges")) {
                // One charge per page, so the import has to follow starting_after.
                int from = 0;
                if (query.contains("starting_after=")) {
                    String after = query.substring(query.indexOf("starting_after=") + 15).split("&")[0];
                    for (int i = 0; i < charges.size(); i++) {
                        if (charges.get(i).contains("\"id\":\"" + after + "\"")) from = i + 1;
                    }
                }
                body = "{\"data\":[" + (from < charges.size() ? charges.get(from) : "") + "],\"has_more\":"
                        + (from + 1 < charges.size()) + "}";
            } else if (path.equals("/v1/checkout/sessions")) {
                body = "{\"data\":[{\"id\":\"cs_1\",\"payment_intent\":\"pi_ch_email\",\"line_items\":{\"data\":"
                        + "[{\"description\":\"Brows course deposit\"}]}}],\"has_more\":false}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        SeoCredentialCipher cipher = new SeoCredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));
        StripeApi api = new StripeApi("http://127.0.0.1:" + server.getAddress().getPort());
        StripeConnectionService connections = new StripeConnectionService(jdbc, cipher, api);
        history = new StripeHistoryService(jdbc, connections, api);
        b = businesses.save(Business.builder().name("Stripe").shortCode("sh-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        connections.save(b, new StripeConnectionService.Update(StripeConnectionService.Mode.LIVE, null, LIVE_KEY));
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private long lead(String email, String phone) {
        return jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, phone_number, outcome) "
                + "VALUES (?, 'Academy', 'test', ?, ?, 'CREATED') RETURNING id", Long.class, b, email, phone);
    }

    private static String charge(String id, long amount, long refunded, String status, String email, String phone) {
        return "{\"id\":\"" + id + "\",\"amount\":" + amount + ",\"amount_refunded\":" + refunded + ",\"status\":\"" + status
                + "\",\"captured\":true,\"livemode\":true,\"currency\":\"usd\",\"created\":1700000000,\"payment_intent\":\"pi_" + id
                + "\",\"description\":\"Course\",\"billing_details\":{\"email\":" + quote(email) + ",\"phone\":" + quote(phone) + "}}";
    }

    private static String quote(String s) {
        return s == null ? "null" : "\"" + s + "\"";
    }

    private List<String> entries(long leadId) {
        return jdbc.queryForList("SELECT text FROM lead_events WHERE lead_id = ? AND type = 'PAYMENT' ORDER BY id", String.class, leadId);
    }

    @Test
    @DisplayName("pages through all charges, matches by email or phone, and reads only")
    void matchesByEmailAndPhone() {
        long byEmail = lead("Anna@Example.com", null);
        long byPhone = lead(null, "(415) 555-0101");
        charges.add(charge("ch_email", 100000, 0, "succeeded", "anna@example.com", null));
        charges.add(charge("ch_phone", 150050, 0, "succeeded", null, "+14155550101"));
        charges.add(charge("ch_failed", 5000, 0, "failed", "anna@example.com", null));
        charges.add(charge("ch_refunded", 5000, 5000, "succeeded", "anna@example.com", null));
        charges.add(charge("ch_stranger", 7000, 0, "succeeded", "nobody@example.com", null));

        var report = history.importHistory(b);

        assertThat(report.payments()).isEqualTo(3);
        assertThat(report.matched()).isEqualTo(2);
        assertThat(report.matchedCents()).isEqualTo(250050);
        assertThat(report.unmatched()).isEqualTo(1);
        assertThat(report.failed()).isEqualTo(1);
        assertThat(report.refunded()).isEqualTo(1);
        assertThat(entries(byEmail)).containsExactly("Stripe: payment $1,000, Brows course deposit, Nov 14, 2023");
        assertThat(entries(byPhone)).containsExactly("Stripe: payment $1,500.50, Course, Nov 14, 2023");
        assertThat(history.unmatched(b)).singleElement().satisfies(u -> assertThat(u.reason()).isEqualTo("NO_MATCH"));
        assertThat(requests).allMatch(r -> r.startsWith("GET "));
        assertThat(requests).anyMatch(r -> r.contains("starting_after=ch_refunded"));
    }

    @Test
    @DisplayName("a payment that fits two people is not attached to either")
    void ambiguousStaysUnmatched() {
        long one = lead("one@example.com", "4155550111");
        long two = lead("two@example.com", "4155550222");
        charges.add(charge("ch_mix", 100000, 0, "succeeded", "one@example.com", "4155550222"));

        var report = history.importHistory(b);

        assertThat(report.ambiguous()).isEqualTo(1);
        assertThat(entries(one)).isEmpty();
        assertThat(entries(two)).isEmpty();
        assertThat(history.unmatched(b)).singleElement()
                .satisfies(u -> assertThat(u.candidateLeadIds().split(",")).containsExactlyInAnyOrder("" + one, "" + two));
    }

    @Test
    @DisplayName("several rows of one person are one match")
    void oneCardPerPerson() {
        long first = lead("same@example.com", "4155550333");
        lead("same@example.com", null);
        charges.add(charge("ch_same", 100000, 0, "succeeded", "same@example.com", null));

        history.importHistory(b);

        assertThat(entries(first)).hasSize(1);
    }

    @Test
    @DisplayName("running again adds nothing; a later refund adds one refund entry; a lead added later gets its payment")
    void idempotent() {
        long lead = lead("anna@example.com", null);
        charges.add(charge("ch_a", 100000, 0, "succeeded", "anna@example.com", null));
        charges.add(charge("ch_b", 20000, 0, "succeeded", "late@example.com", null));
        history.importHistory(b);

        assertThat(history.importHistory(b).newEntries()).isZero();
        assertThat(entries(lead)).hasSize(1);

        charges.set(0, charge("ch_a", 100000, 100000, "succeeded", "anna@example.com", null));
        long late = lead("late@example.com", null);
        history.importHistory(b);
        history.importHistory(b);

        assertThat(entries(lead)).hasSize(2).last().asString().startsWith("Stripe: refund $1,000");
        assertThat(entries(late)).hasSize(1);
        assertThat(history.unmatched(b)).isEmpty();
    }
}
