package com.salonreview.signnow;

/**
 * Which mode the owner's SignNow app is in. SignNow serves development and live apps from the same URL
 * (there are no separate keys or hosts), so the two differ only in what the app may do on SignNow's side:
 * a development app signs documents that are not legally binding. Development is the default.
 */
public enum SignNowEnvironment {
    SANDBOX("https://api.signnow.com"),
    PRODUCTION("https://api.signnow.com");

    private final String baseUrl;

    SignNowEnvironment(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String baseUrl() {
        return baseUrl;
    }
}
