package com.salonreview.signnow;

/** Which SignNow API a business talks to. Sandbox is the default until the owner switches. */
public enum SignNowEnvironment {
    SANDBOX("https://api-eval.signnow.com"),
    PRODUCTION("https://api.signnow.com");

    private final String baseUrl;

    SignNowEnvironment(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String baseUrl() {
        return baseUrl;
    }
}
