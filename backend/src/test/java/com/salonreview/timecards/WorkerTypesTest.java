package com.salonreview.timecards;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class WorkerTypesTest {

    @Test
    void bothW2KindsKeepATimecardButTheContractorDoesNot() {
        assertThat(WorkerTypes.tracksTime("W2")).isTrue();
        assertThat(WorkerTypes.tracksTime("W2_COMMISSION")).isTrue();
        assertThat(WorkerTypes.tracksTime("1099")).isFalse();
        assertThat(WorkerTypes.tracksTime(null)).isFalse();
        assertThat(WorkerTypes.tracksTime("")).isFalse();
    }

    @Test
    void onlyTheHourlyKindIsPaidByTheHour() {
        assertThat(WorkerTypes.paidByHour("W2")).isTrue();
        assertThat(WorkerTypes.paidByHour("W2_COMMISSION")).isFalse();
        assertThat(WorkerTypes.paidByHour("1099")).isFalse();
    }

    @Test
    void onlyTheThreeKnownKindsAreValid() {
        assertThat(WorkerTypes.isValid("W2")).isTrue();
        assertThat(WorkerTypes.isValid("W2_COMMISSION")).isTrue();
        assertThat(WorkerTypes.isValid("1099")).isTrue();
        assertThat(WorkerTypes.isValid("w2")).isFalse();
        assertThat(WorkerTypes.isValid("W2 COMMISSION")).isFalse();
        assertThat(WorkerTypes.isValid(null)).isFalse();
    }
}
