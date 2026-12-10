package com.salonreview.web;

import com.salonreview.attachment.AttachmentResponses;
import com.salonreview.attachment.AttachmentStore;
import com.salonreview.config.CurrentBusinessContext;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.time.Duration;

/**
 * Email files for the Messages inbox. Same access rule as the conversations (see SecurityConfig, activity/**) and only
 * the signed-in business's own files. MMS files stay on their public token URL, which Twilio has to be able to fetch.
 */
@RestController
public class AttachmentController {

    private final AttachmentStore attachments;
    private final CurrentBusinessContext business;

    public AttachmentController(AttachmentStore attachments, CurrentBusinessContext business) {
        this.attachments = attachments;
        this.business = business;
    }

    @GetMapping("/api/owner/automations/activity/attachments/{id}")
    public ResponseEntity<byte[]> get(@PathVariable long id, @RequestParam(defaultValue = "false") boolean download) {
        return attachments.open(business.id(), id)
                .map(f -> AttachmentResponses.of(f, download, CacheControl.maxAge(Duration.ofHours(1)).cachePrivate()))
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
}
