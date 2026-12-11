package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class TimecardShortNameTest {

    @Test
    void namesSavedBeforeAreShortenedWhenShown() {
        assertThat(TimecardDayService.shortStored("Shereen Younan")).isEqualTo("Shereen Y.");
        assertThat(TimecardDayService.shortStored("Shereen Y.")).isEqualTo("Shereen Y.");
        assertThat(TimecardDayService.shortStored("Cher")).isEqualTo("Cher");
        assertThat(TimecardDayService.shortStored("Mary Ann Smith")).isEqualTo("Mary Ann S.");
        assertThat(TimecardDayService.shortStored(null)).isNull();
    }

    @Test
    void givenNameAndFirstLetterOfTheFamilyName() {
        assertThat(TimecardDayService.shortName("Jane", "Doe")).isEqualTo("Jane D.");
        assertThat(TimecardDayService.shortName(" Jane ", " doe ")).isEqualTo("Jane D.");
        assertThat(TimecardDayService.shortName("Jane", null)).isEqualTo("Jane");
        assertThat(TimecardDayService.shortName(null, "Doe")).isEqualTo("D.");
        assertThat(TimecardDayService.shortName(null, null)).isEmpty();
        assertThat(TimecardDayService.shortName("Anna", "Élise")).isEqualTo("Anna É.");
    }
}
