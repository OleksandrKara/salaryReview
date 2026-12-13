package com.salonreview.timecards;

import java.util.List;

/** JSON shapes for the timecard API. Money fields are null when the caller must not see dollars. */
public final class TimecardDtos {

    private TimecardDtos() {}

    public record BreakDto(String start, String end, String kind) {}

    public record CardDto(String start, String end, List<BreakDto> breaks) {}

    public record ApptDto(String start, String end, String status) {}

    public record BreakQuestionDto(String kind, int index, String assumedStart, String assumedEnd,
                                   String stretchStart, String stretchEnd) {
        public BreakQuestionDto(String kind, int index, String assumedStart, String assumedEnd) {
            this(kind, index, assumedStart, assumedEnd, null, null);
        }
    }

    /** One time block. {@code scheduledStart/End} are the pre-filled times for its appointment, null for others. */
    public record BlockDto(String key, String start, String end, String kind, String label, String client,
                           String scheduledStart, String scheduledEnd) {}

    public record SpanDto(String start, String end) {}

    /** Breaks that are visible in the pauses between blocks, so nobody is asked about them. */
    public record ObviousDto(SpanDto mealPause, int restsRequired, int restsCovered, List<SpanDto> restPauses,
                             boolean nothingToAsk, int restPaidMinutes) {}

    /** A block as sent by the client. Times are instants; labels are only used for blocks the person added. */
    public record BlockInput(String key, String start, String end, String label) {}

    public record BlocksRequest(String date, List<BlockInput> blocks, List<String> removed) {}

    public record AnswerDto(String kind, int index, String answer, String start, String end, String reason) {}

    public record FindingDto(String code, String severity, long minutes, String message) {}

    public record DayView(
            String date,
            Long providerId,
            String providerName,
            String source,
            String status,
            boolean changedInSquare,
            List<CardDto> timecards,
            List<ApptDto> appointments,
            long paidMinutes,
            long regularMinutes,
            long overtimeMinutes,
            long doubleTimeMinutes,
            boolean mealWaiver,
            boolean restConfirmed,
            boolean restNotProvided,
            boolean waiverOnFile,
            String note,
            List<FindingDto> findings,
            Integer rateCents,
            Integer payCents,
            Integer premiumCents,
            String voidReason,
            List<BreakQuestionDto> breakQuestions,
            boolean breaksAssumed,
            boolean needsAttention,
            List<String> attentionReasons,
            List<AnswerDto> workerAnswers,
            List<BlockDto> blocks,
            List<BlockDto> removedBlocks,
            ObviousDto obvious) {}

    public record SubmitRequest(
            String date,
            String start,
            String end,
            String mealStart,
            String mealEnd,
            Boolean mealWaiver,
            Boolean restsTaken,
            String note,
            List<AnswerDto> answers,
            List<BlockInput> blocks,
            List<String> removed) {

        public SubmitRequest(String date, String start, String end, String mealStart, String mealEnd,
                             Boolean mealWaiver, Boolean restsTaken, String note, List<AnswerDto> answers) {
            this(date, start, end, mealStart, mealEnd, mealWaiver, restsTaken, note, answers, null, null);
        }
    }

    public record WaiverStatus(boolean signed, String signedAt, String signedName, String textVersion, String text) {}
}
