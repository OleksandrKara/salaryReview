package com.salonreview.sms;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** Every shipped template is plain GSM text, so none of them is billed as Unicode. */
class SmsTemplatesPlainTextTest {

    @Test
    @DisplayName("no template wording has an emoji, a curly quote or a long dash")
    void templatesArePlain() {
        for (String key : SmsMessageTemplateCatalog.all().keySet()) {
            var def = SmsMessageTemplateCatalog.get(key);
            for (int i = 0; i < def.defaultBodies().size(); i++) {
                String body = def.defaultBodies().get(i).replaceAll("\\{\\{[a-zA-Z]+}}", "x");
                assertThat(SmsText.needsUnicode(body)).as(key + " variant " + i + ": " + body).isFalse();
            }
        }
    }
}
