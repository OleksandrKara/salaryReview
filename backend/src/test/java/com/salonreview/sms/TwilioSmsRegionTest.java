package com.salonreview.sms;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TwilioSmsRegionTest {

    @Test
    void usAndCanadaNumbersPass() {
        assertThat(TwilioSmsService.preSendRejection("+16195550100", "Hi", false)).isNull();
        assertThat(TwilioSmsService.preSendRejection("(619) 555-0100", "Hi", false)).isNull();
        assertThat(TwilioSmsService.preSendRejection("+14165550100", "Hi", false)).isNull();
    }

    @Test
    void numbersOutsideNorthAmericaAreRefusedBeforeTwilioIsCalled() {
        assertThat(TwilioSmsService.preSendRejection("+33782751771", "Hi", false)).isEqualTo("unsupported_region");
        assertThat(TwilioSmsService.preSendRejection("+447911123456", "Hi", false)).isEqualTo("unsupported_region");
        assertThat(TwilioSmsService.preSendRejection("+380501234567", "Hi", false)).isEqualTo("unsupported_region");
    }

    @Test
    void otherRejectionsKeepTheirReasons() {
        assertThat(TwilioSmsService.preSendRejection("+16195550100", "", false)).isEqualTo("empty");
        assertThat(TwilioSmsService.preSendRejection("123", "Hi", false)).isEqualTo("invalid_phone");
    }
}
