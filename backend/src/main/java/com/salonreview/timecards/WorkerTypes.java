package com.salonreview.timecards;

/**
 * The kinds of people the portal pays. {@code 1099} is the contractor paid a commission and settled by Zelle.
 * {@code W2} is an employee paid by the hour. {@code W2_COMMISSION} is an employee paid a percentage of service revenue
 * (piece rate) plus separate pay for downtime, rests and overtime. Both W2 kinds keep time the same way, so every
 * "does this person keep a timecard" question goes through {@link #tracksTime}; only the pay maths tells them apart.
 */
public final class WorkerTypes {

    public static final String W2 = "W2";
    public static final String W2_COMMISSION = "W2_COMMISSION";
    public static final String CONTRACTOR = "1099";

    private WorkerTypes() {}

    /** True for a value the database accepts. */
    public static boolean isValid(String type) {
        return W2.equals(type) || W2_COMMISSION.equals(type) || CONTRACTOR.equals(type);
    }

    /** Employees who keep a timecard: the day drafts, approvals, break questions and waivers apply to them. */
    public static boolean tracksTime(String type) {
        return W2.equals(type) || W2_COMMISSION.equals(type);
    }

    /** Paid hours times a rate. The only kind the hourly payroll summary covers. */
    public static boolean paidByHour(String type) {
        return W2.equals(type);
    }
}
