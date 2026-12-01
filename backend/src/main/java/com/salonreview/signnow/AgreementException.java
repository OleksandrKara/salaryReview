package com.salonreview.signnow;

import org.springframework.http.HttpStatus;

/** A failure staff can act on. {@code code} lets the page show it in the viewer's language. */
public class AgreementException extends RuntimeException {

    private final HttpStatus status;
    private final String code;

    public AgreementException(HttpStatus status, String code, String message) {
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
