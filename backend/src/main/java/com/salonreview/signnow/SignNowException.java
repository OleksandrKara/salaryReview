package com.salonreview.signnow;

/** A failed SignNow call. The message is safe to show to the owner and to store: it never carries
 * credentials or tokens. {@code status} is 0 when SignNow could not be reached at all. */
public class SignNowException extends RuntimeException {

    private final int status;

    public SignNowException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
