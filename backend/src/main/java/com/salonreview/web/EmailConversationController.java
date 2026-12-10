package com.salonreview.web;

import java.util.Map;
import org.springframework.http.ResponseEntity;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.salonreview.attachment.AttachmentFile;
import com.salonreview.attachment.AttachmentPolicy;
import com.salonreview.attachment.AttachmentStore;
import com.salonreview.config.AppUserPrincipal;
import com.salonreview.config.CurrentBusinessContext;
import com.salonreview.email.EmailService;
import com.salonreview.email.EmailStore;
import com.salonreview.email.EmailTemplateService;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** The email half of a Messages conversation; same access rule as the SMS half (see SecurityConfig). */
@RestController
@RequestMapping("/api/owner/automations/activity/conversations/{key}/email")
public class EmailConversationController {

    private final EmailService emails;
    private final CurrentBusinessContext business;
    private final ObjectMapper json = new ObjectMapper();

    public EmailConversationController(EmailService emails, CurrentBusinessContext business) {
        this.emails = emails;
        this.business = business;
    }

    /** The reason has to reach the screen: Spring leaves it out of the error body by default. */
    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<Map<String, String>> refused(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(Map.of("message", e.getReason() == null ? "Request failed" : e.getReason()));
    }

    public record EmailDto(long id, String direction, String from, String to, String subject, String body, String status,
                           String error, Instant createdAt, String template, String quoted, boolean hasHtml,
                           List<AttachmentStore.Meta> attachments) {
        static EmailDto of(EmailStore.Email e) {
            return new EmailDto(e.id(), "IN".equals(e.direction()) ? "INBOUND" : "OUTBOUND", e.from(), e.to(), e.subject(),
                    e.body(), e.status(), e.error(), e.at(), e.templateKey(), e.quoted(), e.hasHtml(), e.attachments());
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

    @PostMapping("/preview")
    public EmailTemplateService.Rendered preview(@PathVariable String key, @RequestBody EmailService.PreviewRequest request) {
        return emails.preview(business.id(), key, request);
    }

    public record HtmlDto(String html) {
    }

    @GetMapping("/{id}/html")
    public HtmlDto html(@PathVariable String key, @PathVariable long id) {
        return new HtmlDto(emails.html(business.id(), key, id)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND)));
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public EmailService.SendResult send(@PathVariable String key, @RequestBody EmailService.SendRequest request,
                                        @AuthenticationPrincipal AppUserPrincipal me) {
        return emails.send(business.id(), key, request, me == null ? null : me.getUserId());
    }

    /** The same send with files: part {@code request} is the JSON, parts {@code files} the attachments. */
    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public EmailService.SendResult sendWithFiles(@PathVariable String key, @RequestParam("request") String request,
                                                 @RequestParam("files") List<MultipartFile> files,
                                                 @AuthenticationPrincipal AppUserPrincipal me) throws IOException {
        EmailService.SendRequest parsed;
        try {
            parsed = json.readValue(request, EmailService.SendRequest.class);
        } catch (JsonProcessingException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The request could not be read");
        }
        // Refuse by count and size before reading anything into memory.
        if (files.size() > AttachmentPolicy.MAX_FILES || files.stream().mapToLong(MultipartFile::getSize).sum() > AttachmentPolicy.MAX_TOTAL_BYTES) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "The files are too large: up to "
                    + AttachmentPolicy.MAX_FILES + " files, 15 MB together");
        }
        List<AttachmentFile> attached = new ArrayList<>();
        for (MultipartFile f : files) attached.add(new AttachmentFile(f.getOriginalFilename(), f.getContentType(), f.getBytes()));
        return emails.send(business.id(), key, parsed, attached, me == null ? null : me.getUserId());
    }
}
