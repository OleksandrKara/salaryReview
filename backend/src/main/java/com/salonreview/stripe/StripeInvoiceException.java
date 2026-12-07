package com.salonreview.stripe;

import org.springframework.http.HttpStatus;

/** A reason written for the person at the lead card; never contains a key. */
public class StripeInvoiceException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public StripeInvoiceException(HttpStatus status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public HttpStatus status() {
        return status;
    }

    public String code() {
        return code;
    }
}
