package com.salonreview.stripe;

import com.salonreview.domain.Business;
import com.salonreview.repo.BusinessRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** The V248 clean-up of old Russian timeline entries: runs its SQL on sample rows and checks the English result. */
@SpringBootTest
@Transactional
class TimelineEnglishMigrationTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    private void add(long b, long lead, String type, String text) {
        jdbc.update("INSERT INTO lead_events (lead_id, business_id, type, text, created_by) VALUES (?, ?, ?, ?, 'x')", lead, b, type, text);
    }

    @Test
    @DisplayName("agreement and Stripe entries become English; other entries and English ones stay as they are")
    void translatesOldEntries() throws Exception {
        long b = businesses.save(Business.builder().name("Tl").shortCode("tl-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        long lead = jdbc.queryForObject("INSERT INTO lead_intake (business_id, channel, source, email, outcome) VALUES (?, 'Academy', 'Other', 'a@b.co', 'MATCHED') RETURNING id", Long.class, b);
        add(b, lead, "CONTRACT", "Договор создан: Brows Basic Course, $2,470");
        add(b, lead, "CONTRACT", "Договор подписан: Brows Basic Course");
        add(b, lead, "CONTRACT", "Договор отозван: BB Glow");
        add(b, lead, "CONTRACT", "Напоминание в Telegram: договор не подписан уже 58 ч");
        add(b, lead, "PAYMENT", "Stripe: оплата $1,000, Brows deposit, Nov 13, 2026");
        add(b, lead, "PAYMENT", "Stripe: оплата $500, Course, Nov 1, 2026 (возвращено $100)");
        add(b, lead, "PAYMENT", "Stripe: возврат $400 из оплаты $1,000 от Nov 13, 2026");
        add(b, lead, "PAYMENT", "Stripe (test): счёт отправлен на a@b.co: депозит $1,000, Brows, оплатить до 2026-12-11");
        add(b, lead, "PAYMENT", "Stripe: счёт оплачен: остаток $1,470, Brows");
        add(b, lead, "PAYMENT", "напоминание в Telegram: счёт не оплачен уже 50 ч");
        add(b, lead, "NOTE", "Заметка менеджера остаётся");
        add(b, lead, "CONTRACT", "Agreement created: already English");

        String sql = new String(new ClassPathResource("db/migration/V248__timeline_texts_english.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        jdbc.execute(sql);
        jdbc.execute(sql); // a second run changes nothing

        List<String> texts = jdbc.queryForList("SELECT text FROM lead_events WHERE lead_id = ? ORDER BY id", String.class, lead);
        assertThat(texts).containsExactly(
                "Agreement created: Brows Basic Course, $2,470",
                "Agreement signed: Brows Basic Course",
                "Agreement revoked: BB Glow",
                "Telegram reminder: agreement unsigned for 58 h",
                "Stripe: payment $1,000, Brows deposit, Nov 13, 2026",
                "Stripe: payment $500, Course, Nov 1, 2026 (refunded $100)",
                "Stripe: refund $400 of the payment $1,000 from Nov 13, 2026",
                "Stripe (test): invoice sent to a@b.co: deposit $1,000, Brows, due 2026-12-11",
                "Stripe: invoice paid: balance $1,470, Brows",
                "Telegram reminder: invoice unpaid for 50 h",
                "Заметка менеджера остаётся",
                "Agreement created: already English");
    }
}
