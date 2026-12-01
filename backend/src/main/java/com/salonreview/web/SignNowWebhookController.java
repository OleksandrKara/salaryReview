package com.salonreview.web;

import com.salonreview.signnow.AgreementService;
import com.salonreview.signnow.AgreementTrialService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** SignNow event callbacks. Public: the per-agreement token and HMAC signature are the check. */
@RestController
public class SignNowWebhookController {

    private final AgreementService agreements;

    private final AgreementTrialService trials;

    public SignNowWebhookController(AgreementService agreements, AgreementTrialService trials) {
        this.agreements = agreements;
        this.trials = trials;
    }

    @PostMapping("/api/public/webhooks/signnow/{token}")
    public ResponseEntity<Void> receive(@PathVariable String token, @RequestBody(required = false) byte[] body,
                                        @RequestHeader(value = "X-SignNow-Signature", required = false) String signature) {
        byte[] payload = body == null ? new byte[0] : body;
        boolean accepted = token.startsWith("trial-") ? trials.webhook(token, payload, signature)
                : agreements.webhook(token, payload, signature);
        return ResponseEntity.status(accepted ? HttpStatus.OK : HttpStatus.UNAUTHORIZED).build();
    }
}
