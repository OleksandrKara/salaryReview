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
import org.springframework.web.server.ResponseStatusException;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The Stripe keys page: storage, masking, mode rules and the connection check against a fake Stripe. Real Postgres, rolled back. */
@SpringBootTest
@Transactional
class StripeConnectionServiceTest {

    // Built from parts so secret scanners do not take these made-up values for real keys.
    private static final String TEST_KEY = "rk_" + "test_" + "FakeKeyForTestsOnly1234";
    private static final String LIVE_KEY = "rk_" + "live_" + "FakeKeyForTestsOnly5678";

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private HttpServer server;
    private final Set<String> refused = java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    private final List<String> authHeaders = new CopyOnWriteArrayList<>();
    private int accountStatus = 200;
    private StripeConnectionService service;
    private long b;

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            authHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            String path = exchange.getRequestURI().getPath();
            int status = "/v1/account".equals(path) ? accountStatus : refused.contains(path) ? 403 : 200;
            byte[] body = ("/v1/account".equals(path)
                    ? "{\"id\":\"acct_1\",\"settings\":{\"dashboard\":{\"display_name\":\"Anna Kara Academy\"}}}"
                    : "{\"data\":[]}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        SeoCredentialCipher cipher = new SeoCredentialCipher(Base64.getEncoder().encodeToString(new byte[32]));
        service = new StripeConnectionService(jdbc, cipher, new StripeApi("http://127.0.0.1:" + server.getAddress().getPort()));
        b = businesses.save(Business.builder().name("Stripe").shortCode("st-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @Test
    @DisplayName("a key goes to the slot its prefix says; other text is refused without echoing it")
    void keysByPrefix() {
        assertThatThrownBy(() -> service.save(b, new StripeConnectionService.Update(null, LIVE_KEY, null)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("test key must start with rk_test_")
                .hasMessageNotContaining(LIVE_KEY);
        assertThatThrownBy(() -> service.save(b, new StripeConnectionService.Update(null, null, TEST_KEY)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("live key must start with rk_live_");
        assertThatThrownBy(() -> service.save(b, new StripeConnectionService.Update(null, "pk_" + "test_publishable", null)))
                .isInstanceOf(ResponseStatusException.class);
        assertThat(service.get(b).testKeyMasked()).isNull();
    }

    @Test
    @DisplayName("keys are stored encrypted, shown as the last 4 characters, and a blank field keeps the saved key")
    void storedEncryptedAndMasked() {
        var saved = service.save(b, new StripeConnectionService.Update(null, TEST_KEY, null));

        assertThat(saved.testKeyMasked()).isEqualTo("••••1234");
        assertThat(saved.toString()).doesNotContain(TEST_KEY);
        String stored = jdbc.queryForObject("SELECT test_key_encrypted FROM stripe_connection WHERE business_id = ?", String.class, b);
        assertThat(stored).isNotEqualTo(TEST_KEY).doesNotContain("rk_test");
        assertThat(service.activeKey(b)).contains(TEST_KEY);

        service.save(b, new StripeConnectionService.Update(null, null, LIVE_KEY));
        var again = service.get(b);
        assertThat(again.testKeyMasked()).isEqualTo("••••1234");
        assertThat(again.liveKeyMasked()).isEqualTo("••••5678");
        assertThat(service.activeKey(b)).contains(TEST_KEY); // still test mode
    }

    @Test
    @DisplayName("a mode can only be made active once its key is saved")
    void activeModeNeedsItsKey() {
        service.save(b, new StripeConnectionService.Update(null, TEST_KEY, null));
        assertThatThrownBy(() -> service.save(b, new StripeConnectionService.Update(StripeConnectionService.Mode.LIVE, null, null)))
                .isInstanceOf(ResponseStatusException.class).hasMessageContaining("live key");
        service.save(b, new StripeConnectionService.Update(StripeConnectionService.Mode.LIVE, null, LIVE_KEY));
        assertThat(service.activeKey(b)).contains(LIVE_KEY);
    }

    @Test
    @DisplayName("the check names the account and lists which permissions Stripe refused")
    void checkListsPermissions() {
        service.save(b, new StripeConnectionService.Update(null, TEST_KEY, null));
        refused.add("/v1/invoices");

        var result = service.check(b);

        assertThat(result.ok()).isTrue();
        assertThat(result.accountName()).isEqualTo("Anna Kara Academy");
        assertThat(result.permissions()).filteredOn(p -> !p.ok()).extracting(StripeConnectionService.Permission::name).containsExactly("Invoices");
        assertThat(result.message()).contains("Some permissions are missing");
        assertThat(authHeaders).allMatch(h -> h.equals("Bearer " + TEST_KEY));
        assertThat(service.get(b).accountName()).isEqualTo("Anna Kara Academy");
        assertThat(service.get(b).lastError()).isNull();
    }

    @Test
    @DisplayName("a rejected key and a missing key give a clear message and are recorded")
    void rejectedAndMissing() {
        assertThat(service.check(b).message()).contains("No key saved");
        service.save(b, new StripeConnectionService.Update(null, TEST_KEY, null));
        accountStatus = 401;

        var result = service.check(b);

        assertThat(result.ok()).isFalse();
        assertThat(result.message()).contains("rejected this key").doesNotContain(TEST_KEY);
        assertThat(service.get(b).lastError()).contains("rejected this key");
        assertThat(service.get(b).checkedMode()).isNull();
    }
}
