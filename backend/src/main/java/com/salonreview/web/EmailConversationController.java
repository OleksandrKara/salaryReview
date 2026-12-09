package com.salonreview.web;

import com.salonreview.config.AppUserPrincipal;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.email.EmailService;
import com.salonreview.email.EmailStore;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;

/** The email half of a Messages conversation; same access rule as the SMS half (see SecurityConfig). */
@RestController
@RequestMapping("/api/owner/automations/activity/conversations/{key}/email")
public class EmailConversationController {

    private final EmailService emails;
    private final CurrentBusinessContext business;

    public EmailConversationController(EmailService emails, CurrentBusinessContext business) {
        this.emails = emails;
        this.business = business;
    }

    public record EmailDto(long id, String direction, String from, String to, String subject, String body, String status,
                           String error, Instant createdAt) {
        static EmailDto of(EmailStore.Email e) {
            return new EmailDto(e.id(), "IN".equals(e.direction()) ? "INBOUND" : "OUTBOUND", e.from(), e.to(), e.subject(),
                    e.body(), e.status(), e.error(), e.at());
        }
    }

    public record EmailThreadDto(EmailService.Composer composer, List<EmailDto> messages) {
    }

    @GetMapping
    public EmailThreadDto thread(@PathVariable String key, @AuthenticationPrincipal AppUserPrincipal me) {
        long businessId = business.id();
        return new EmailThreadDto(emails.composer(businessId, key, me == null ? null : me.getUserId()),
                emails.thread(businessId, key).stream().map(EmailDto::of).toList());
    }

    @PostMapping
    public EmailService.SendResult send(@PathVariable String key, @RequestBody EmailService.SendRequest request,
                                        @AuthenticationPrincipal AppUserPrincipal me) {
        return emails.send(business.id(), key, request, me == null ? null : me.getUserId());
    }
}
