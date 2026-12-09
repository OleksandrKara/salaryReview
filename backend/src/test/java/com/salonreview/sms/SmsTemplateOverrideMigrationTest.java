package com.salonreview.sms;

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

/** V252: emoji and long dashes in templates edited by hand are cleaned up; plain ones are left alone. */
@SpringBootTest
@Transactional
class SmsTemplateOverrideMigrationTest {

    @Autowired private BusinessRepository businesses;
    @Autowired private JdbcTemplate jdbc;

    @Test
    @DisplayName("the migration's SQL cleans edited templates and a second run changes nothing")
    void cleansEditedTemplates() throws Exception {
        long b = businesses.save(Business.builder().name("Sms").shortCode("sm-" + System.nanoTime()).timezone("UTC").active(true).build()).getId();
        String[] bodies = {
                "{{greeting}} It's {{sender}} from Anna Kara's PMU Studio 💛 I like to personally check in",
                "Yay, so happy to hear that! 🎉 Since you loved it",
                "Hi ❤️ there, quick one — how was it?",
                "Plain text with a plain, short dash - stays"};
        for (int i = 0; i < bodies.length; i++) {
            jdbc.update("INSERT INTO sms_template_override (business_id, template_key, body, updated_at, variant_index) VALUES (?, ?, ?, now(), ?)",
                    b, "t" + i, bodies[i], 0);
        }

        String sql = new String(new ClassPathResource("db/migration/V252__sms_templates_plain_text.sql").getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        jdbc.execute(sql);
        jdbc.execute(sql);

        List<String> out = jdbc.queryForList("SELECT body FROM sms_template_override WHERE business_id = ? ORDER BY template_key", String.class, b);
        assertThat(out).containsExactly(
                "{{greeting}} It's {{sender}} from Anna Kara's PMU Studio. I like to personally check in",
                "Yay, so happy to hear that! Since you loved it",
                "Hi. there, quick one, how was it?",
                "Plain text with a plain, short dash - stays");
    }
}
