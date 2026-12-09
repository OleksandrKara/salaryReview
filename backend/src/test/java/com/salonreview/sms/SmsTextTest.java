package com.salonreview.sms;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SmsTextTest {

    @Test
    @DisplayName("emoji go, a sentence end swallows them, a word gets a full stop, typographic characters become plain")
    void plainText() {
        assertThat(SmsText.plain("Yay! 🎉 Since you loved it")).isEqualTo("Yay! Since you loved it");
        assertThat(SmsText.plain("It's Lucy 💛 You were with Anna")).isEqualTo("It's Lucy. You were with Anna");
        assertThat(SmsText.plain("Anna’s “spot” — today…")).isEqualTo("Anna's \"spot\", today...");
        assertThat(SmsText.plain("Hi ❤️ there")).isEqualTo("Hi. there");
        assertThat(SmsText.plain(null)).isNull();
        assertThat(SmsText.plain("Plain text stays")).isEqualTo("Plain text stays");
    }

    @Test
    @DisplayName("Unicode text is billed in 70 character parts, plain text in 160")
    void segments() {
        String plain = "a".repeat(160);
        assertThat(SmsText.needsUnicode(plain)).isFalse();
        assertThat(SmsText.segments(plain)).isEqualTo(1);
        assertThat(SmsText.segments(plain + "a")).isEqualTo(2);
        String unicode = "a".repeat(69) + "💛";
        assertThat(SmsText.needsUnicode(unicode)).isTrue();
        assertThat(SmsText.segments(unicode)).isEqualTo(1);
        assertThat(SmsText.segments(unicode + "a")).isEqualTo(2);
        assertThat(SmsText.segments("a".repeat(150) + "💛")).isEqualTo(3);
    }
}
