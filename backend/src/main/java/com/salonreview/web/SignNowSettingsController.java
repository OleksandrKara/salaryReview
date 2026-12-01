package com.salonreview.web;

import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.domain.SignNowConnection;
import com.salonreview.signnow.SignNowConnectionService;
import com.salonreview.signnow.SignNowEnvironment;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Map;

import java.time.Instant;
import java.util.List;

/**
 * OWNER-only SignNow settings for the calling business (under the {@code /api/owner/**} matcher).
 * Responses carry only masked values; the frontend never sends a mask back, a blank field keeps
 * the stored value.
 */
@RestController
@RequestMapping("/api/owner/settings/signnow")
public class SignNowSettingsController {

    private final SignNowConnectionService service;
    private final CurrentBusinessContext currentBusinessContext;

    public SignNowSettingsController(SignNowConnectionService service, CurrentBusinessContext currentBusinessContext) {
        this.service = service;
        this.currentBusinessContext = currentBusinessContext;
    }

    @GetMapping
    public SignNowSettingsDto get() {
        return service.get(currentBusinessContext.id()).map(this::toDto)
                .orElse(new SignNowSettingsDto(SignNowEnvironment.SANDBOX, null, false, null, false, false,
                        null, null, null, null));
    }

    @PutMapping
    public SignNowSettingsDto update(@RequestBody SignNowSettingsUpdateRequest body) {
        return toDto(service.save(currentBusinessContext.id(), new SignNowConnectionService.Update(
                body.environment(), body.clientId(), body.clientSecret(), body.email(), body.password())));
    }

    @PostMapping("/test")
    public SignNowTestDto test() {
        SignNowConnectionService.CheckResult result = service.check(currentBusinessContext.id());
        return new SignNowTestDto(result.ok(), result.message(), result.accountEmail(),
                result.templateNames().size(), result.templateNames(), get());
    }

    private SignNowSettingsDto toDto(SignNowConnection c) {
        return new SignNowSettingsDto(c.getEnvironment(), SignNowConnectionService.mask(c.getClientId()),
                c.getClientId() != null, service.maskedClientSecret(c), c.getClientSecretEncrypted() != null,
                c.getRefreshTokenEncrypted() != null, c.getAccountEmail(), c.getConnectedAt(),
                c.getLastCheckedAt(), c.getLastError());
    }

    /** The server hides exception reasons from error bodies, so the form would only show a bare
     * "Bad Request". The reasons written in {@link SignNowConnectionService} (rejected Client ID,
     * wrong password) are meant for the owner, and no secret is ever part of them. */
    @ExceptionHandler(ResponseStatusException.class)
    public org.springframework.http.ResponseEntity<Map<String, Object>> handle(ResponseStatusException e) {
        return org.springframework.http.ResponseEntity.status(e.getStatusCode())
                .body(Map.of("status", e.getStatusCode().value(),
                        "message", e.getReason() == null ? "Request failed" : e.getReason()));
    }

    public record SignNowSettingsDto(SignNowEnvironment environment, String clientIdMasked, boolean clientIdSet,
                                     String clientSecretMasked, boolean clientSecretSet, boolean connected,
                                     String accountEmail, Instant connectedAt, Instant lastCheckedAt,
                                     String lastError) {
    }

    public record SignNowSettingsUpdateRequest(SignNowEnvironment environment, String clientId, String clientSecret,
                                               String email, String password) {
        @Override
        public String toString() {
            return "SignNowSettingsUpdateRequest[environment=" + environment + ", credentials hidden]";
        }
    }

    public record SignNowTestDto(boolean ok, String message, String accountEmail, int templateCount,
                                 List<String> templateNames, SignNowSettingsDto settings) {
    }
}
