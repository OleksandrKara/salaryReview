package com.salonreview.web;

import com.salonreview.stripe.StripeWebhookService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** Stripe event callbacks. Public (nginx sends {@code /api/public/} straight here): the signature is the check. */
@RestController
public class StripeWebhookController {

    private final StripeWebhookService webhooks;

    public StripeWebhookController(StripeWebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @PostMapping("/api/public/webhooks/stripe")
    public ResponseEntity<Void> receive(@RequestBody(required = false) byte[] body,
                                        @RequestHeader(value = "Stripe-Signature", required = false) String signature) {
        boolean accepted = body != null && webhooks.receive(body, signature);
        return ResponseEntity.status(accepted ? HttpStatus.OK : HttpStatus.UNAUTHORIZED).build();
    }
}
