package com.salonreview.web;

import com.salonreview.signnow.AgreementService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** SignNow event callbacks. Public: the per-agreement token and HMAC signature are the check. */
@RestController
public class SignNowWebhookController {

    private final AgreementService agreements;

    public SignNowWebhookController(AgreementService agreements) {
        this.agreements = agreements;
    }

    @PostMapping("/api/public/webhooks/signnow/{token}")
    public ResponseEntity<Void> receive(@PathVariable String token, @RequestBody(required = false) byte[] body,
                                        @RequestHeader(value = "X-SignNow-Signature", required = false) String signature) {
        boolean accepted = agreements.webhook(token, body == null ? new byte[0] : body, signature);
        return ResponseEntity.status(accepted ? HttpStatus.OK : HttpStatus.UNAUTHORIZED).build();
    }
}
